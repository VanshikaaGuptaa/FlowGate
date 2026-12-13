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
import rateLimiter.queue.QueueMetrics;
import rateLimiter.report.RequestLog;
import rateLimiter.service.RateLimiterService;
import rateLimiter.service.ThrottlePublisher;

@RestController
@RequestMapping("/proxy")
public class ProxyController {

    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);

    private final RedisTemplate<String, Object> redis;
    private final KeyConfigRepository keyConfigs;
    private final QueueMetrics metrics;
    private final RateLimiterService rateLimiter;
    private final ThrottlePublisher throttlePublisher;
    private final RequestLog requestLog;
    private final int globalRps;
    private final String defaultTargetUrl;
    private final ObjectMapper objectMapper = new ObjectMapper().disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);

    public ProxyController(RedisTemplate<String, Object> redis, KeyConfigRepository keyConfigs, QueueMetrics metrics,
            RateLimiterService rateLimiter,
            ThrottlePublisher throttlePublisher, RequestLog requestLog,
            @Value("${flowgate.global-rps:500}") int globalRps,
            @Value("${flowgate.default-target-url:http://localhost:9000}") String defaultTargetUrl) {
        this.redis = redis;
        this.keyConfigs = keyConfigs;
        this.metrics = metrics;
        this.rateLimiter = rateLimiter;
        this.throttlePublisher = throttlePublisher;
        this.requestLog = requestLog;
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

        if (!config.usable()) {
            log.error("limitId={} attempt=0 key has no usable route / rate configuration", config.limitId());
            return ResponseEntity.status(503).header("Retry-After", "5")
                    .body(Map.of("error", "route_unavailable",
                            "message", "This API key's route is missing or misconfigured."));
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

        // 4. Per-key cap, metrics, enqueue. A key may only have `maxQueued` requests waiting, so one
        //    noisy key cannot fill the route's shared FIFO queue. The place is given back when the
        //    request is finally acked by a worker (or here, if it never made it into the queue).
        String limitId = config.limitId();
        if (!metrics.tryReserve(apiKey, limitId, config.maxQueued())) {
            long retryAfter = config.refillRate() > 0
                    ? Math.min(60, Math.max(1, (long) Math.ceil(1 / config.refillRate()))) : 60;
            log.warn("limitId={} attempt=0 key already has {} requests queued; rejecting", limitId,
                    config.maxQueued());
            return ResponseEntity.status(429).header("Retry-After", String.valueOf(retryAfter))
                    .body(Map.of("error", "queue_full",
                            "message", "This API key already has " + config.maxQueued()
                                    + " requests waiting. Retry later."));
        }
        metrics.incoming(apiKey, limitId);

        ThrottleRequest queued = new ThrottleRequest(apiKey, limitId, method, targetUrl, path, bodyBytes,
                System.currentTimeMillis());
        queued.setRequestId(java.util.UUID.randomUUID().toString());
        // Written before publishing so a fast worker can never be overtaken by this write.
        requestLog.accepted(queued);
        try {
            throttlePublisher.publish(queued);
        } catch (PublishFailedException e) {
            log.error("limitId={} attempt=0 could not queue request: {}", limitId, e.getMessage());
            requestLog.discard(queued);
            metrics.release(apiKey, limitId);
            return ResponseEntity.status(503).header("Retry-After", "1")
                    .body(Map.of("error", "queue_unavailable", "message", "could not queue request, retry"));
        }

        return ResponseEntity.status(202)
                .body(Map.of("status", "QUEUED", "requestId", queued.getRequestId(),
                        "message", "Request accepted and queued"));
    }

    private static ResponseEntity<Map<String, String>> error(int status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("error", code, "message", message));
    }
}
