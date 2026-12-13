package rateLimiter.it;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.RedisTemplate;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import rateLimiter.Application;

/** Test helpers: start a real gateway against the containers, create keys, fake upstreams. */
final class GatewayHarness {

    private GatewayHarness() {
    }

    /** A running gateway instance (Spring context + HTTP port). */
    static final class Gateway implements AutoCloseable {
        final ConfigurableApplicationContext ctx;
        final int port;
        private final HttpClient http = HttpClient.newHttpClient();

        Gateway(ConfigurableApplicationContext ctx) {
            this.ctx = ctx;
            this.port = Integer.parseInt(ctx.getEnvironment().getProperty("local.server.port"));
        }

        @SuppressWarnings("unchecked")
        RedisTemplate<String, Object> redis() {
            return ctx.getBean("redisTemplate", RedisTemplate.class);
        }

        RabbitAdmin admin() {
            return ctx.getBean(RabbitAdmin.class);
        }

        RabbitTemplate rabbit() {
            return ctx.getBean(RabbitTemplate.class);
        }

        void createKey(String apiKey, String targetUrl, double capacity, double refillRate, String... extra) {
            Map<String, String> h = new HashMap<>();
            h.put("capacity", String.valueOf(capacity));
            h.put("refillRate", String.valueOf(refillRate));
            h.put("targetUrl", targetUrl);
            for (int i = 0; i + 1 < extra.length; i += 2) {
                h.put(extra[i], extra[i + 1]);
            }
            redis().opsForHash().putAll("api_key:" + apiKey, h);
        }

        /** Route hash as the management service writes it: route:<id>. */
        void createRoute(String routeId, String targetUrl, double capacity, double refillRate, String... extra) {
            Map<String, String> h = new HashMap<>();
            h.put("capacity", String.valueOf(capacity));
            h.put("refillRate", String.valueOf(refillRate));
            h.put("targetUrl", targetUrl);
            for (int i = 0; i + 1 < extra.length; i += 2) {
                h.put(extra[i], extra[i + 1]);
            }
            redis().opsForHash().putAll("route:" + routeId, h);
        }

        /** A key that belongs to a route: it carries only routeId (+ optional overrides). */
        void createKeyOnRoute(String apiKey, String routeId, String... extra) {
            Map<String, String> h = new HashMap<>();
            h.put("routeId", routeId);
            for (int i = 0; i + 1 < extra.length; i += 2) {
                h.put(extra[i], extra[i + 1]);
            }
            redis().opsForHash().putAll("api_key:" + apiKey, h);
        }

        /** POST /proxy; returns the HTTP status. */
        int send(String apiKey, String path) throws IOException, InterruptedException {
            return sendRaw(apiKey, path).statusCode();
        }

        /** GET /proxy/requests/{id} as the given API key. */
        HttpResponse<String> requestStatus(String apiKey, String requestId) throws IOException, InterruptedException {
            HttpRequest.Builder b = HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/proxy/requests/" + requestId)).GET();
            if (apiKey != null) {
                b.header("X-API-Key", apiKey);
            }
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> sendRaw(String apiKey, String path) throws IOException, InterruptedException {
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/proxy"))
                    .header("X-API-Key", apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"path\":\"" + path + "\",\"method\":\"POST\",\"data\":{\"p\":\"" + path + "\"}}"))
                    .build();
            return http.send(req, HttpResponse.BodyHandlers.ofString());
        }

        /** Takes DLQ messages for this API key (other keys' messages are dropped from the test's view). */
        List<Message> dlqFor(String apiKey, long timeoutMs) {
            List<Message> mine = new ArrayList<>();
            long end = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < end && mine.isEmpty()) {
                Message m = rabbit().receive("flowgate.dlq", 500);
                if (m != null && apiKey.equals(m.getMessageProperties().getHeader("x-api-key"))) {
                    mine.add(m);
                }
            }
            return mine;
        }

        @Override
        public void close() {
            ctx.close();
        }
    }

    static Gateway startGateway(String redisHost, int redisPort, String rabbitHost, int rabbitPort,
            Map<String, String> overrides) {
        Map<String, Object> p = new HashMap<>();
        p.put("server.port", "0");
        p.put("spring.data.redis.host", redisHost);
        p.put("spring.data.redis.port", String.valueOf(redisPort));
        p.put("spring.rabbitmq.host", rabbitHost);
        p.put("spring.rabbitmq.port", String.valueOf(rabbitPort));
        // fast timings so tests do not take minutes
        p.put("flowgate.queue.discovery-interval-ms", "500");
        p.put("flowgate.retry.base-backoff-ms", "50");
        p.put("flowgate.retry.max-backoff-ms", "400");
        p.put("flowgate.global-rps", "10000");
        p.put("flowgate.forward.connect-timeout-ms", "1000");
        p.put("flowgate.forward.response-timeout-ms", "5000");
        p.put("logging.level.rateLimiter", "INFO");
        p.putAll(overrides);
        // command-line args have the highest precedence (builder.properties() would lose to application.yml)
        String[] args = p.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(Application.class).run(args);
        return new Gateway(ctx);
    }

    /** One request seen by a fake upstream. */
    record Hit(String path, long atMs, int status) {
    }

    /** Fake upstream: records every request and answers with whatever {@code responder} says. */
    static final class Upstream implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final List<Hit> hits = Collections.synchronizedList(new ArrayList<>());

        Upstream(Function<RecordedRequest, MockResponse> responder) throws IOException {
            server.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    MockResponse r = responder.apply(request);
                    hits.add(new Hit(request.getPath(), System.currentTimeMillis(), r.getStatus().contains(" ")
                            ? Integer.parseInt(r.getStatus().split(" ")[1]) : 0));
                    return r;
                }
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getPort();
        }

        long count(String path) {
            synchronized (hits) {
                return hits.stream().filter(h -> h.path().equals(path)).count();
            }
        }

        long countOk() {
            synchronized (hits) {
                return hits.stream().filter(h -> h.status() == 200).count();
            }
        }

        List<Hit> snapshot() {
            synchronized (hits) {
                return new ArrayList<>(hits);
            }
        }

        @Override
        public void close() throws IOException {
            server.shutdown();
        }
    }

    static MockResponse status(int code) {
        return new MockResponse().setResponseCode(code).setBody("{}");
    }
}
