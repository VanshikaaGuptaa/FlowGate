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
}
