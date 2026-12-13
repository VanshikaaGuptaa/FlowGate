package rateLimiter.queue;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Resolves an API key to its limit.
 *
 * <p>Current layout (written by the management service):
 * <pre>
 *   api_key:&lt;key&gt;    routeId, name, queueCap (optional per-key override)
 *   route:&lt;routeId&gt;  targetUrl, capacity, refillRate, maxQueuedPerKey, maxRetryAgeSeconds
 * </pre>
 * All keys of a route share the route's queue, token bucket and circuit (limitId = routeId).
 *
 * <p>Older layout, still understood: no {@code routeId} on the key; capacity, refillRate and
 * targetUrl sit on the key's own hash, and {@code limitId} is the optional {@code limitId} field
 * or the key itself.
 */
@Component
public class KeyConfigRepository {

    private final RedisTemplate<String, Object> redis;
    private final long defaultMaxQueued;

    public KeyConfigRepository(RedisTemplate<String, Object> redis,
            @Value("${flowgate.default-max-queued-per-key:1000}") long defaultMaxQueued) {
        this.redis = redis;
        this.defaultMaxQueued = defaultMaxQueued;
    }

    /** @return the config, or null if the key does not exist (deleted or never created) */
    public KeyConfig find(String apiKey) {
        Map<Object, Object> key = redis.opsForHash().entries("api_key:" + apiKey);
        if (key.isEmpty()) {
            return null;
        }
        String routeId = str(key, "routeId");
        if (routeId == null || routeId.isBlank()) {
            return legacy(apiKey, key);
        }
        routeId = routeId.trim();
        Map<Object, Object> route = redis.opsForHash().entries("route:" + routeId);
        Long keyCap = lng(key, "queueCap");
        Long routeCap = lng(route, "maxQueuedPerKey");
        Long keyAge = lng(key, "maxRetryAgeSeconds");
        return new KeyConfig(
                apiKey,
                routeId,
                dbl(route, "capacity"),
                dbl(route, "refillRate"),
                str(route, "targetUrl"),
                keyAge != null ? keyAge : lng(route, "maxRetryAgeSeconds"),
                pick(keyCap, routeCap));
    }

    private KeyConfig legacy(String apiKey, Map<Object, Object> h) {
        String limitId = str(h, "limitId");
        return new KeyConfig(
                apiKey,
                limitId == null || limitId.isBlank() ? apiKey : limitId.trim(),
                dbl(h, "capacity"),
                dbl(h, "refillRate"),
                str(h, "targetUrl"),
                lng(h, "maxRetryAgeSeconds"),
                pick(lng(h, "queueCap"), null));
    }

    private long pick(Long override, Long routeValue) {
        if (override != null && override > 0) return override;
        if (routeValue != null && routeValue > 0) return routeValue;
        return defaultMaxQueued;
    }

    private static String str(Map<Object, Object> h, String f) {
        Object v = h.get(f);
        return v == null ? null : v.toString();
    }

    private static Double dbl(Map<Object, Object> h, String f) {
        try {
            String s = str(h, f);
            return s == null ? null : Double.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long lng(Map<Object, Object> h, String f) {
        try {
            String s = str(h, f);
            return s == null ? null : (long) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
