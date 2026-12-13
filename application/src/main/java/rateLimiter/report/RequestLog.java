package rateLimiter.report;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import rateLimiter.dto.ThrottleRequest;

/**
 * Keeps a short history of what happened to every accepted request, for the reports.
 *
 * <pre>
 *   req:&lt;id&gt;           hash: status, attempts, timestamps, last status/error, failure reason
 *   req_events:&lt;id&gt;    list (newest last, capped): one JSON line per attempt / final outcome
 *   req_index:&lt;routeId&gt; zset of request ids scored by creation time (trimmed by age and count)
 * </pre>
 * Status goes QUEUED -> RETRYING (after a failed attempt) -> DELIVERED or FAILED. Everything expires
 * after {@code flowgate.report.retention-days}. Writing the log must never get in the way of
 * delivering a request, so every method swallows (and logs) Redis errors.
 */
@Component
public class RequestLog {

    private static final Logger log = LoggerFactory.getLogger(RequestLog.class);
    private static final int MAX_EVENTS = 50;
    private static final int MAX_TEXT = 500;

    public static final String QUEUED = "QUEUED";
    public static final String RETRYING = "RETRYING";
    public static final String DELIVERED = "DELIVERED";
    public static final String FAILED = "FAILED";

    private final RedisTemplate<String, Object> redis;
    private final Clock clock;
    private final Duration retention;
    private final long maxPerRoute;

    public RequestLog(RedisTemplate<String, Object> redis, Clock clock,
            @Value("${flowgate.report.retention-days:7}") long retentionDays,
            @Value("${flowgate.report.max-per-route:5000}") long maxPerRoute) {
        this.redis = redis;
        this.clock = clock;
        this.retention = Duration.ofDays(Math.max(1, retentionDays));
        this.maxPerRoute = Math.max(100, maxPerRoute);
    }

    public static String requestKey(String id) {
        return "req:" + id;
    }

    public static String eventsKey(String id) {
        return "req_events:" + id;
    }

    public static String indexKey(String routeId) {
        return "req_index:" + routeId;
    }

    /** A request was accepted and is about to be queued. */
    public void accepted(ThrottleRequest r) {
        run("accepted", r, () -> {
            long now = clock.millis();
            long created = r.getEnqueuedAt() != null ? r.getEnqueuedAt() : now;
            String key = requestKey(r.getRequestId());
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("requestId", r.getRequestId());
            h.put("routeId", r.getLimitId());
            h.put("apiKey", r.getApiKey());
            h.put("method", String.valueOf(r.getMethod()));
            h.put("path", cut(r.getPath(), 300));
            h.put("status", QUEUED);
            h.put("attempts", "0");
            h.put("createdAt", String.valueOf(created));
            h.put("updatedAt", String.valueOf(now));
            redis.opsForHash().putAll(key, h);
            redis.expire(key, retention);
            String index = indexKey(r.getLimitId());
            redis.opsForZSet().add(index, r.getRequestId(), created);
            redis.opsForZSet().removeRangeByScore(index, 0, now - retention.toMillis());
            redis.opsForZSet().removeRange(index, 0, -(maxPerRoute + 1));
            redis.expire(index, retention.plusDays(1));
            event(r.getRequestId(), "ACCEPTED", null, null, null, null, now);
        });
    }

    /** The request was never queued after all (publish failed): forget it. */
    public void discard(ThrottleRequest r) {
        run("discard", r, () -> {
            redis.delete(List.of(requestKey(r.getRequestId()), eventsKey(r.getRequestId())));
            redis.opsForZSet().remove(indexKey(r.getLimitId()), r.getRequestId());
        });
    }

    /** An attempt failed in a way that will be retried after {@code nextDelayMs}. */
    public void attemptFailed(ThrottleRequest r, int attemptNo, Integer status, String error, long nextDelayMs) {
        run("attemptFailed", r, () -> {
            long now = clock.millis();
            String key = requestKey(r.getRequestId());
            redis.opsForHash().increment(key, "attempts", 1);
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("status", RETRYING);
            h.put("updatedAt", String.valueOf(now));
            h.put("lastStatus", status == null ? "" : String.valueOf(status));
            h.put("lastError", cut(error, MAX_TEXT));
            h.put("nextRetryAt", String.valueOf(now + nextDelayMs));
            redis.opsForHash().putAll(key, h);
            event(r.getRequestId(), "ATTEMPT_FAILED", attemptNo, status, error, nextDelayMs, now);
        });
    }

    /** The upstream accepted the request. */
    public void delivered(ThrottleRequest r, int attemptNo, int status) {
        run("delivered", r, () -> {
            long now = clock.millis();
            String key = requestKey(r.getRequestId());
            redis.opsForHash().increment(key, "attempts", 1);
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("status", DELIVERED);
            h.put("updatedAt", String.valueOf(now));
            h.put("finishedAt", String.valueOf(now));
            h.put("lastStatus", String.valueOf(status));
            h.put("lastError", "");
            redis.opsForHash().putAll(key, h);
            redis.opsForHash().delete(key, "nextRetryAt");
            event(r.getRequestId(), "DELIVERED", attemptNo, status, null, null, now);
        });
    }

    /**
     * The request will not be delivered. {@code attempted} says whether the failing step was an
     * upstream attempt (counted) or a decision made without calling the upstream.
     */
    public void failed(ThrottleRequest r, String reason, Integer status, String error, String body,
            boolean attempted) {
        run("failed", r, () -> {
            long now = clock.millis();
            String key = requestKey(r.getRequestId());
            if (attempted) {
                redis.opsForHash().increment(key, "attempts", 1);
            }
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("status", FAILED);
            h.put("reason", reason);
            h.put("updatedAt", String.valueOf(now));
            h.put("finishedAt", String.valueOf(now));
            h.put("lastStatus", status == null ? "" : String.valueOf(status));
            h.put("lastError", cut(error, MAX_TEXT));
            h.put("lastBody", cut(body, MAX_TEXT));
            redis.opsForHash().putAll(key, h);
            redis.opsForHash().delete(key, "nextRetryAt");
            event(r.getRequestId(), "FAILED:" + reason, attempted ? r.getAttempts() : null, status, error, null,
                    now);
        });
    }

    /** One request's fields, or null if unknown or expired. */
    public Map<Object, Object> find(String requestId) {
        Map<Object, Object> m = redis.opsForHash().entries(requestKey(requestId));
        return m == null || m.isEmpty() ? null : m;
    }

    public List<Object> events(String requestId) {
        List<Object> l = redis.opsForList().range(eventsKey(requestId), 0, -1);
        return l == null ? List.of() : l;
    }

    // ---- internals ----

    private void event(String id, String type, Integer attempt, Integer status, String error, Long nextDelayMs,
            long now) {
        StringBuilder sb = new StringBuilder("{\"at\":").append(now).append(",\"type\":\"").append(json(type))
                .append('"');
        if (attempt != null) {
            sb.append(",\"attempt\":").append(attempt);
        }
        if (status != null) {
            sb.append(",\"status\":").append(status);
        }
        if (error != null && !error.isBlank()) {
            sb.append(",\"error\":\"").append(json(cut(error, MAX_TEXT))).append('"');
        }
        if (nextDelayMs != null) {
            sb.append(",\"retryInMs\":").append(nextDelayMs);
        }
        sb.append('}');
        String key = eventsKey(id);
        redis.opsForList().rightPush(key, sb.toString());
        redis.opsForList().trim(key, -MAX_EVENTS, -1);
        redis.expire(key, retention);
    }

    private void run(String what, ThrottleRequest r, Runnable action) {
        if (r == null || r.getRequestId() == null || r.getLimitId() == null) {
            return;
        }
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("limitId={} attempt={} request log ({}) failed: {}", r.getLimitId(), r.getAttempts(), what,
                    e.toString());
        }
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String json(String s) {
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
