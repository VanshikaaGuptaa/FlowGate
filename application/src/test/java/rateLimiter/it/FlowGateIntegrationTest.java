package rateLimiter.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import rateLimiter.it.GatewayHarness.Gateway;
import rateLimiter.it.GatewayHarness.Hit;
import rateLimiter.it.GatewayHarness.Upstream;

/**
 * End-to-end tests against real Redis and RabbitMQ (Testcontainers) and fake upstreams.
 * Skipped automatically when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
class FlowGateIntegrationTest {

    @Container
    static final RabbitMQContainer RABBIT  /* keep in sync with docker-compose.yml */ = new RabbitMQContainer("rabbitmq:3.13.7-management-alpine");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static Gateway gateway(Map<String, String> overrides) {
        return GatewayHarness.startGateway(REDIS.getHost(), REDIS.getMappedPort(6379), RABBIT.getHost(),
                RABBIT.getAmqpPort(), overrides);
    }

    private static String newKey() {
        return "it-" + UUID.randomUUID();
    }

    // 1. Isolation ----------------------------------------------------------------------------

    @Test
    void slowKeyDoesNotBlockFastKey() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream upA = new Upstream(r -> GatewayHarness.status(200));
                Upstream upB = new Upstream(r -> GatewayHarness.status(200))) {
            String keyA = newKey();
            String keyB = newKey();
            gw.createKey(keyA, upA.url(), 1, 0.2);   // one request every 5 s
            gw.createKey(keyB, upB.url(), 10, 10);   // ten per second

            long start = System.currentTimeMillis();
            for (int i = 0; i < 20; i++) {
                assertThat(gw.send(keyA, "/a" + i)).isEqualTo(202);
            }
            for (int i = 0; i < 20; i++) {
                assertThat(gw.send(keyB, "/b" + i)).isEqualTo(202);
            }

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(upB.countOk()).isEqualTo(20));
            long took = System.currentTimeMillis() - start;
            assertThat(took).as("all of B delivered quickly").isLessThan(5000);
            assertThat(upA.countOk()).as("A is still backed up").isLessThan(20).isGreaterThanOrEqualTo(1);
        }
    }

    // 2. Recovery -----------------------------------------------------------------------------

    @Test
    void recoversAfterTransientFailuresAndKeepsOrder() throws Exception {
        AtomicInteger m1Calls = new AtomicInteger();
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> {
                    if (r.getPath().equals("/m1") && m1Calls.incrementAndGet() <= 3) {
                        return GatewayHarness.status(503);
                    }
                    return GatewayHarness.status(200);
                })) {
            String key = newKey();
            gw.createKey(key, up.url(), 100, 100);
            for (String p : List.of("/m1", "/m2", "/m3")) {
                assertThat(gw.send(key, p)).isEqualTo(202);
            }

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(up.countOk()).isEqualTo(3));
            List<String> sequence = up.snapshot().stream().map(Hit::path).collect(Collectors.toList());
            assertThat(sequence).containsExactly("/m1", "/m1", "/m1", "/m1", "/m2", "/m3");
            assertThat(up.snapshot().stream().filter(h -> h.path().equals("/m1") && h.status() == 200).count())
                    .as("delivered exactly once").isEqualTo(1);
            await().atMost(Duration.ofSeconds(3)).untilAsserted(
                    () -> assertThat(gw.redis().opsForValue().get("queue_depth:" + key)).isEqualTo("0"));
        }
    }

    // 3. Retry-After --------------------------------------------------------------------------

    @Test
    void retryAfterIsHonoured() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> calls.incrementAndGet() == 1
                        ? GatewayHarness.status(429).setHeader("Retry-After", "2")
                        : GatewayHarness.status(200))) {
            String key = newKey();
            gw.createKey(key, up.url(), 100, 100);
            assertThat(gw.send(key, "/pay")).isEqualTo(202);

            await().atMost(Duration.ofSeconds(3)).until(() -> up.snapshot().size() == 1);
            long first = up.snapshot().get(0).atMs();
            Thread.sleep(1700);
            assertThat(up.snapshot()).as("no attempt before Retry-After has passed").hasSize(1);

            await().atMost(Duration.ofSeconds(6)).until(() -> up.snapshot().size() == 2);
            long gap = up.snapshot().get(1).atMs() - first;
            assertThat(gap).isGreaterThanOrEqualTo(2000).isLessThan(4500);
            assertThat(up.countOk()).isEqualTo(1);
        }
    }

    // 4. Giving up -> DLQ ---------------------------------------------------------------------

    @Test
    void permanentlyFailingRequestGoesToDeadLetterQueueAndQueueMovesOn() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> r.getPath().equals("/broken")
                        ? GatewayHarness.status(500) : GatewayHarness.status(200))) {
            String key = newKey();
            gw.createKey(key, up.url(), 100, 100, "maxRetryAgeSeconds", "3");
            assertThat(gw.send(key, "/broken")).isEqualTo(202);
            assertThat(gw.send(key, "/fine")).isEqualTo(202);

            List<Message> dead = gw.dlqFor(key, 20_000);
            assertThat(dead).hasSize(1);
            var h = dead.get(0).getMessageProperties().getHeaders();
            assertThat(h.get("x-api-key")).isEqualTo(key);
            assertThat(h.get("x-limit-id")).isEqualTo(key);
            assertThat(h.get("x-reason")).isEqualTo("MAX_AGE_EXCEEDED");
            assertThat(Integer.parseInt(h.get("x-attempts").toString())).isGreaterThanOrEqualTo(2);
            assertThat(h.get("x-last-status")).hasToString("500");
            assertThat(h.get("x-last-error").toString()).contains("500");
            assertThat(Long.parseLong(h.get("x-enqueued-at").toString()))
                    .isLessThanOrEqualTo(Long.parseLong(h.get("x-failed-at").toString()));
            assertThat(new String(dead.get(0).getBody())).contains("/broken");

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(up.count("/fine")).isEqualTo(1));
            assertThat(gw.redis().opsForValue().get("metrics:failed:" + key)).isEqualTo("1");
            await().atMost(Duration.ofSeconds(3)).untilAsserted(
                    () -> assertThat(gw.redis().opsForValue().get("queue_depth:" + key)).isEqualTo("0"));
        }
    }

    // 5. Permanent rejection ------------------------------------------------------------------

    @Test
    void clientErrorIsNotRetriedButDeadLetteredWithStatusAndBody() throws Exception {
        String longBody = "x".repeat(5000);
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> r.getPath().equals("/declined")
                        ? new okhttp3.mockwebserver.MockResponse().setResponseCode(402)
                                .setBody("{\"error\":\"card_declined\"}" + longBody)
                        : GatewayHarness.status(200))) {
            String key = newKey();
            gw.createKey(key, up.url(), 100, 100);
            assertThat(gw.send(key, "/declined")).isEqualTo(202);
            assertThat(gw.send(key, "/next")).isEqualTo(202);

            List<Message> dead = gw.dlqFor(key, 10_000);
            assertThat(dead).hasSize(1);
            var h = dead.get(0).getMessageProperties().getHeaders();
            assertThat(h.get("x-reason")).isEqualTo("UPSTREAM_REJECTED");
            assertThat(h.get("x-last-status")).hasToString("402");
            assertThat(h.get("x-api-key")).isEqualTo(key);
            String body = h.get("x-last-body").toString();
            assertThat(body).startsWith("{\"error\":\"card_declined\"}");
            assertThat(body.length()).as("first 2 KB only").isEqualTo(2048);

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(up.count("/next")).isEqualTo(1));
            Thread.sleep(1000);
            assertThat(up.count("/declined")).as("never retried").isEqualTo(1);
            await().atMost(Duration.ofSeconds(3)).untilAsserted(
                    () -> assertThat(gw.redis().opsForValue().get("queue_depth:" + key)).isEqualTo("0"));
            assertThat(gw.admin().getQueueInfo("flowgate.q." + key).getMessageCount()).isZero();
            assertThat(gw.redis().opsForValue().get("metrics:failed:" + key)).isEqualTo("1");
            // the upstream answered, so the circuit must not have counted it as a failure
            assertThat(gw.redis().opsForHash().get("circuit:" + key, "consecutiveFailures")).isIn(null, "0");
        }
    }

    @Test
    void redirectIsNotFollowedAndIsDeadLettered() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> new okhttp3.mockwebserver.MockResponse().setResponseCode(302)
                        .setHeader("Location", "/elsewhere").setBody("moved"))) {
            String key = newKey();
            gw.createKey(key, up.url(), 100, 100);
            assertThat(gw.send(key, "/old")).isEqualTo(202);

            List<Message> dead = gw.dlqFor(key, 10_000);
            assertThat(dead).hasSize(1);
            var h = dead.get(0).getMessageProperties().getHeaders();
            assertThat(h.get("x-reason")).isEqualTo("UPSTREAM_REJECTED");
            assertThat(h.get("x-last-status")).hasToString("302");
            assertThat(h.get("x-last-body")).isEqualTo("moved");
            assertThat(up.snapshot()).hasSize(1);
        }
    }

    // 6. Restart ------------------------------------------------------------------------------

    @Test
    void gatewayRestartLosesNothing() throws Exception {
        int total = 12;
        AtomicInteger r5calls = new AtomicInteger();
        try (Upstream up = new Upstream(r -> {
            if (r.getPath().equals("/r5") && r5calls.incrementAndGet() <= 2) {
                return GatewayHarness.status(503); // a message that is mid-retry at restart time
            }
            return GatewayHarness.status(200);
        })) {
            String key = newKey();
            try (Gateway first = gateway(Map.of())) {
                first.createKey(key, up.url(), 1, 2); // 2 per second: 12 messages take ~6 s
                for (int i = 1; i <= total; i++) {
                    assertThat(first.send(key, "/r" + i)).isEqualTo(202);
                }
                await().atMost(Duration.ofSeconds(10)).until(() -> up.countOk() >= 3);
                assertThat(up.countOk()).as("restart happens mid-flight").isLessThan(total);
            } // gateway stops here

            try (Gateway second = gateway(Map.of())) {
                await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                    List<String> delivered = up.snapshot().stream().filter(h -> h.status() == 200)
                            .map(Hit::path).distinct().collect(Collectors.toList());
                    assertThat(delivered).hasSize(total);
                });
                // order of first successful delivery is the order sent
                List<String> firstOk = new ArrayList<>();
                for (Hit h : up.snapshot()) {
                    if (h.status() == 200 && !firstOk.contains(h.path())) firstOk.add(h.path());
                }
                List<String> expected = new ArrayList<>();
                for (int i = 1; i <= total; i++) expected.add("/r" + i);
                assertThat(firstOk).containsExactlyElementsOf(expected);
                await().atMost(Duration.ofSeconds(5)).untilAsserted(
                        () -> assertThat(second.admin().getQueueInfo("flowgate.q." + key).getMessageCount())
                                .isZero());
            }
        }
    }

    // 7. Deleted key / cleanup ----------------------------------------------------------------

    @Test
    void messagesOfADeletedKeyAreDeadLetteredAndTheQueueIsCleanedUp() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> GatewayHarness.status(200))) {
            String key = newKey();
            gw.createKey(key, up.url(), 1, 0.001); // 1 token, then ~17 minutes per token
            assertThat(gw.send(key, "/one")).isEqualTo(202);
            assertThat(gw.send(key, "/two")).isEqualTo(202);
            await().atMost(Duration.ofSeconds(5)).until(() -> up.countOk() == 1);

            // /two is now waiting for a token: the in-flight marker must exist and expire by itself
            await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                Long ttl = gw.redis().getExpire("inflight:" + key);
                assertThat(ttl).isNotNull().isGreaterThan(0).isLessThanOrEqualTo(120);
            });

            gw.redis().delete("api_key:" + key); // key deleted in the management service

            List<Message> dead = gw.dlqFor(key, 20_000);
            assertThat(dead).hasSize(1);
            assertThat(dead.get(0).getMessageProperties().getHeaders()).containsEntry("x-reason", "API_KEY_DELETED");
            assertThat(up.countOk()).as("/two was never sent").isEqualTo(1);

            // queue empty + key gone -> consumer and queue are removed
            await().atMost(Duration.ofSeconds(15))
                    .untilAsserted(() -> assertThat(gw.admin().getQueueInfo("flowgate.q." + key)).isNull());
        }
    }

    // 8. Routes: several keys, one limit ---------------------------------------------------------

    @Test
    void keysOfOneRouteShareOneFifoQueueAndOneRate() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> GatewayHarness.status(200))) {
            String route = newKey();
            String keyA = newKey();
            String keyB = newKey();
            gw.createRoute(route, up.url(), 1, 5);     // ONE shared bucket: 5 requests per second
            gw.createKeyOnRoute(keyA, route);
            gw.createKeyOnRoute(keyB, route);

            List<String> sent = new ArrayList<>();
            for (int i = 0; i < 10; i++) {              // interleave the two keys
                assertThat(gw.send(keyA, "/a" + i)).isEqualTo(202);
                sent.add("/a" + i);
                assertThat(gw.send(keyB, "/b" + i)).isEqualTo(202);
                sent.add("/b" + i);
            }

            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(up.countOk()).isEqualTo(20));
            List<Hit> hits = up.snapshot();
            assertThat(hits.stream().map(Hit::path).collect(Collectors.toList()))
                    .as("one FIFO queue across both keys").containsExactlyElementsOf(sent);
            long spread = hits.get(hits.size() - 1).atMs() - hits.get(0).atMs();
            assertThat(spread).as("20 requests through ONE 5 rps bucket take ~3.8 s, not ~1.9 s")
                    .isGreaterThanOrEqualTo(3000);
            // all of it ran through a single queue, named after the route
            assertThat(gw.admin().getQueueInfo("flowgate.q." + route)).isNotNull();
            assertThat(gw.admin().getQueueInfo("flowgate.q." + keyA)).isNull();
        }
    }

    @Test
    void perKeyCapRejectsOnlyTheKeyThatIsOverIt() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> GatewayHarness.status(503))) { // nothing finishes: depth stays
            String route = newKey();
            String noisy = newKey();
            String quiet = newKey();
            gw.createRoute(route, up.url(), 100, 100, "maxQueuedPerKey", "3");
            gw.createKeyOnRoute(noisy, route);
            gw.createKeyOnRoute(quiet, route);

            List<Integer> statuses = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                statuses.add(gw.send(noisy, "/n" + i));
            }
            assertThat(statuses).containsExactly(202, 202, 202, 429, 429, 429);
            var rejected = gw.sendRaw(noisy, "/n-more");
            assertThat(rejected.statusCode()).isEqualTo(429);
            assertThat(rejected.headers().firstValue("Retry-After")).isPresent();
            assertThat(rejected.body()).contains("queue_full");

            assertThat(gw.send(quiet, "/q0")).as("the other key on the route is unaffected").isEqualTo(202);
            assertThat(gw.redis().opsForValue().get("queue_depth:" + noisy)).isEqualTo("3");
            assertThat(gw.redis().opsForValue().get("route_depth:" + route)).isEqualTo("4");

            // a per-key override wins over the route default
            String vip = newKey();
            gw.createKeyOnRoute(vip, route, "queueCap", "5");
            int accepted = 0;
            for (int i = 0; i < 8; i++) {
                if (gw.send(vip, "/v" + i) == 202) accepted++;
            }
            assertThat(accepted).isEqualTo(5);
        }
    }

    @Test
    void deletingOneKeyDeadLettersOnlyItsMessagesAndTheRouteKeepsFlowing() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> GatewayHarness.status(200))) {
            String route = newKey();
            String keyA = newKey();
            String keyB = newKey();
            gw.createRoute(route, up.url(), 1, 1);
            gw.createKeyOnRoute(keyA, route);
            gw.createKeyOnRoute(keyB, route);

            assertThat(gw.send(keyA, "/a1")).isEqualTo(202);
            await().atMost(Duration.ofSeconds(5)).until(() -> up.countOk() == 1); // a1 took the only token
            assertThat(gw.send(keyB, "/b1")).isEqualTo(202);
            assertThat(gw.send(keyA, "/a2")).isEqualTo(202);
            assertThat(gw.send(keyB, "/b2")).isEqualTo(202);

            gw.redis().delete("api_key:" + keyA); // key A removed in the management service

            List<Message> dead = gw.dlqFor(keyA, 15_000);
            assertThat(dead).hasSize(1);
            assertThat(dead.get(0).getMessageProperties().getHeaders())
                    .containsEntry("x-reason", "API_KEY_DELETED").containsEntry("x-limit-id", route);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(up.countOk()).isEqualTo(3));
            assertThat(up.snapshot().stream().map(Hit::path)).containsExactly("/a1", "/b1", "/b2");
        }
    }

    @Test
    void changingTheRouteRateAppliesToRequestsAlreadyQueued() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> GatewayHarness.status(200))) {
            String route = newKey();
            String key = newKey();
            gw.createRoute(route, up.url(), 1, 0.05);  // one request every 20 s
            gw.createKeyOnRoute(key, route);
            for (int i = 0; i < 3; i++) {
                assertThat(gw.send(key, "/p" + i)).isEqualTo(202);
            }
            await().atMost(Duration.ofSeconds(5)).until(() -> up.countOk() == 1);

            gw.redis().opsForHash().put("route:" + route, "refillRate", "50.0");
            gw.redis().opsForHash().put("route:" + route, "capacity", "50.0");

            // at the old rate this would take ~40 s; the waiting worker re-reads the route within ~5 s
            await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> assertThat(up.countOk()).isEqualTo(3));
        }
    }

    @Test
    void routeTargetIsUsedForQueuedRequestsAndUnusableRouteIsRefused() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> GatewayHarness.status(200))) {
            String route = newKey();
            String key = newKey();
            gw.createKeyOnRoute(key, route);                  // route hash does not exist (yet)
            var refused = gw.sendRaw(key, "/x");
            assertThat(refused.statusCode()).isEqualTo(503);
            assertThat(refused.body()).contains("route_unavailable");

            gw.createRoute(route, up.url(), 10, 10);
            assertThat(gw.send(key, "/ok")).isEqualTo(202);
            await().atMost(Duration.ofSeconds(5)).until(() -> up.countOk() == 1);
        }
    }

    @Test
    void staleDepthCounterIsHealedWhenTheQueueIsEmpty() throws Exception {
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> GatewayHarness.status(200))) {
            String route = newKey();
            String key = newKey();
            gw.createRoute(route, up.url(), 10, 10, "maxQueuedPerKey", "2");
            gw.createKeyOnRoute(key, route);
            assertThat(gw.send(key, "/first")).isEqualTo(202);
            await().atMost(Duration.ofSeconds(5)).until(() -> up.countOk() == 1);

            // simulate a crash that left the counters stuck at the cap
            gw.redis().opsForValue().set("queue_depth:" + key, "2");
            gw.redis().opsForValue().set("route_depth:" + route, "2");
            assertThat(gw.send(key, "/blocked")).isEqualTo(429);

            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                assertThat(gw.redis().opsForValue().get("queue_depth:" + key)).isEqualTo("0");
                assertThat(gw.redis().opsForValue().get("route_depth:" + route)).isEqualTo("0");
            });
            assertThat(gw.send(key, "/after")).isEqualTo(202);
        }
    }

    // 5. Reports: what happened to each request ------------------------------------------------

    private static String requestIdOf(String body) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"requestId\":\"([^\"]+)\"").matcher(body);
        assertThat(m.find()).as("202 body has a requestId: " + body).isTrue();
        return m.group(1);
    }

    @Test
    void reportRecordsDeliveredRetriedAndFailedRequests() throws Exception {
        AtomicInteger flaky = new AtomicInteger();
        try (Gateway gw = gateway(Map.of());
                Upstream up = new Upstream(r -> {
                    if (r.getPath().equals("/flaky") && flaky.incrementAndGet() <= 2) {
                        return GatewayHarness.status(503);
                    }
                    if (r.getPath().equals("/declined")) {
                        return new okhttp3.mockwebserver.MockResponse().setResponseCode(402).setBody("card_declined");
                    }
                    return GatewayHarness.status(200);
                })) {
            String key = newKey();
            gw.createKey(key, up.url(), 100, 100);
            String ok = requestIdOf(gw.sendRaw(key, "/fine").body());
            String retried = requestIdOf(gw.sendRaw(key, "/flaky").body());
            String failed = requestIdOf(gw.sendRaw(key, "/declined").body());

            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                assertThat(gw.redis().opsForHash().get("req:" + ok, "status")).isEqualTo("DELIVERED");
                assertThat(gw.redis().opsForHash().get("req:" + retried, "status")).isEqualTo("DELIVERED");
                assertThat(gw.redis().opsForHash().get("req:" + failed, "status")).isEqualTo("FAILED");
            });
            var h = gw.redis().opsForHash();
            assertThat(h.get("req:" + ok, "attempts")).isEqualTo("1");
            assertThat(h.get("req:" + ok, "lastStatus")).isEqualTo("200");
            assertThat(h.get("req:" + ok, "routeId")).isEqualTo(key);
            assertThat(h.get("req:" + ok, "apiKey")).isEqualTo(key);
            assertThat(h.get("req:" + retried, "attempts")).as("2 failures + 1 success").isEqualTo("3");
            assertThat(h.get("req:" + failed, "reason")).isEqualTo("UPSTREAM_REJECTED");
            assertThat(h.get("req:" + failed, "lastStatus")).isEqualTo("402");
            assertThat(h.get("req:" + failed, "lastBody")).isEqualTo("card_declined");
            assertThat(h.get("req:" + failed, "attempts")).isEqualTo("1");

            // the route's index lists all three, and every record expires
            assertThat(gw.redis().opsForZSet().range("req_index:" + key, 0, -1)).containsExactlyInAnyOrder(ok,
                    retried, failed);
            assertThat(gw.redis().getExpire("req:" + ok)).isPositive();

            // the caller can read the story of its own request, with one event per step
            var resp = gw.requestStatus(key, retried);
            assertThat(resp.statusCode()).isEqualTo(200);
            assertThat(resp.body()).contains("\"status\":\"DELIVERED\"", "\"attempts\":3")
                    .contains("ACCEPTED", "ATTEMPT_FAILED", "DELIVERED").contains("\"retryInMs\"");
            assertThat(gw.requestStatus(key, failed).body()).contains("FAILED:UPSTREAM_REJECTED", "\"lastStatus\":402");
        }
    }

    @Test
    void requestStatusIsPrivateToTheKeyThatSentIt() throws Exception {
        try (Gateway gw = gateway(Map.of()); Upstream up = new Upstream(r -> GatewayHarness.status(200))) {
            String a = newKey();
            String b = newKey();
            gw.createKey(a, up.url(), 100, 100);
            gw.createKey(b, up.url(), 100, 100);
            String id = requestIdOf(gw.sendRaw(a, "/x").body());
            await().atMost(Duration.ofSeconds(5)).untilAsserted(
                    () -> assertThat(gw.redis().opsForHash().get("req:" + id, "status")).isEqualTo("DELIVERED"));

            assertThat(gw.requestStatus(a, id).statusCode()).isEqualTo(200);
            assertThat(gw.requestStatus(b, id).statusCode()).as("other key").isEqualTo(404);
            assertThat(gw.requestStatus(null, id).statusCode()).as("no key").isEqualTo(401);
            assertThat(gw.requestStatus("nope", id).statusCode()).as("unknown key").isEqualTo(401);
            assertThat(gw.requestStatus(a, "does-not-exist").statusCode()).isEqualTo(404);
        }
    }
}
