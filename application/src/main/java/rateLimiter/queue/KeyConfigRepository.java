package rateLimiter.queue;

import java.util.Map;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Reads {@code api_key:<key>}. The optional {@code limitId} field says which queue and token
 * bucket the key belongs to; when absent the key is its own limit.
 */
@Component
public class KeyConfigRepository {

    private final RedisTemplate<String, Object> redis;

    public KeyConfigRepository(RedisTemplate<String, Object> redis) {
        this.redis = redis;
    }

    /** @return the config, or null if the key does not exist (deleted or never created) */
    public KeyConfig find(String apiKey) {
        Map<Object, Object> h = redis.opsForHash().entries("api_key:" + apiKey);
        return h.isEmpty() ? null : parse(apiKey, h);
    }

    static KeyConfig parse(String apiKey, Map<Object, Object> h) {
        String limitId = str(h, "limitId");
        return new KeyConfig(
                apiKey,
                limitId == null || limitId.isBlank() ? apiKey : limitId.trim(),
                dbl(h, "capacity"),
                dbl(h, "refillRate"),
                str(h, "targetUrl"),
                lng(h, "maxRetryAgeSeconds"));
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
