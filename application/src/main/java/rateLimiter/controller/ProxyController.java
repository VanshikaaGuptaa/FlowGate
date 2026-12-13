package rateLimiter.controller;

import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import rateLimiter.dto.ProxyRequest;
import rateLimiter.dto.ThrottleRequest;
import rateLimiter.queue.KeyConfig;
import rateLimiter.queue.KeyConfigRepository;
import rateLimiter.queue.PublishFailedException;
import rateLimiter.service.RateLimiterService;
import rateLimiter.service.ThrottlePublisher;

@RestController
@RequestMapping("/proxy")
public class ProxyController {

    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);

    private final RedisTemplate<String, Object> redis;
    private final KeyConfigRepository keyConfigs;
    private final RateLimiterService rateLimiter;
    private final ThrottlePublisher throttlePublisher;
    private final int globalRps;
    private final String defaultTargetUrl;
    private final ObjectMapper objectMapper = new ObjectMapper().disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);

    public ProxyController(RedisTemplate<String, Object> redis, KeyConfigRepository keyConfigs,
            RateLimiterService rateLimiter,
            ThrottlePublisher throttlePublisher,
            @Value("${flowgate.global-rps:500}") int globalRps,
            @Value("${flowgate.default-target-url:http://localhost:9000}") String defaultTargetUrl) {
        this.redis = redis;
        this.keyConfigs = keyConfigs;
        this.rateLimiter = rateLimiter;
        this.throttlePublisher = throttlePublisher;
        this.globalRps = globalRps;
        this.defaultTargetUrl = defaultTargetUrl;
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> proxy(
            @RequestHeader(value = "X-API-Key", required = false) String apiKey,
            @RequestBody ProxyRequest req) {

        // 1. Authenticate first so anonymous traffic cannot burn the global budget.
        if (apiKey == null || apiKey.isBlank()) {
            return error(401, "missing_api_key", "Missing X-API-Key header.");
        }
        KeyConfig config = keyConfigs.find(apiKey);
        if (config == null) {
            return error(401, "invalid_api_key", "Unknown API key.");
        }

        // 2. Atomic global limit.
        if (!rateLimiter.isGlobalAllowed(globalRps)) {
            return ResponseEntity.status(503).header("Retry-After", "1")
                    .body(Map.of("error", "gateway_busy", "message", "System overloaded. Try later."));
        }

        // 3. Validate the request.
        String path = req.getPath();
        if (path == null || path.isBlank()) {
            return error(400, "missing_path", "Missing 'path' field in request body.");
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String targetUrl = config.targetUrl();
        targetUrl = (targetUrl == null || targetUrl.isBlank()) ? defaultTargetUrl : targetUrl.trim();
        String method = (req.getMethod() != null && !req.getMethod().isBlank())
                ? req.getMethod().toUpperCase() : "POST";

        byte[] bodyBytes = new byte[0];
        try {
            if (req.getData() != null) {
                bodyBytes = objectMapper.writeValueAsBytes(req.getData());
            }
        } catch (Exception e) {
            return error(400, "invalid_data", "The 'data' field could not be serialised.");
        }

        // 4. Metrics + enqueue. queue_depth goes up now and comes down only when the message is
        //    finally acked by a worker (or here, if it never made it into the queue).
        String limitId = config.limitId();
        try {
            String incomingKey = "metrics:incoming:" + apiKey + ":" + (System.currentTimeMillis() / 1000);
            redis.opsForValue().increment(incomingKey);
            redis.expire(incomingKey, Duration.ofSeconds(15));
            redis.opsForValue().increment("queue_depth:" + apiKey);
        } catch (Exception e) {
            log.warn("limitId={} attempt=0 failed to record metrics in Redis: {}", limitId, e.getMessage());
        }

        try {
            throttlePublisher.publish(new ThrottleRequest(apiKey, limitId, method, targetUrl, path, bodyBytes,
                    System.currentTimeMillis()));
        } catch (PublishFailedException e) {
            log.error("limitId={} attempt=0 could not queue request: {}", limitId, e.getMessage());
            try {
                redis.opsForValue().decrement("queue_depth:" + apiKey);
            } catch (Exception ignored) {
                // metrics only
            }
            return ResponseEntity.status(503).header("Retry-After", "1")
                    .body(Map.of("error", "queue_unavailable", "message", "could not queue request, retry"));
        }

        return ResponseEntity.status(202)
                .body(Map.of("status", "QUEUED", "message", "Request accepted and queued"));
    }

    private static ResponseEntity<Map<String, String>> error(int status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("error", code, "message", message));
    }
}
