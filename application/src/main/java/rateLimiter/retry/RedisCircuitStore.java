package rateLimiter.retry;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

/** Hash {@code circuit:<limitId>}: state, consecutiveFailures, pausedUntil, lastError, lastFailureAt. */
@Component
public class RedisCircuitStore implements CircuitStore {

    private static final Duration TTL = Duration.ofDays(1);

    private final RedisTemplate<String, Object> redis;

    public RedisCircuitStore(RedisTemplate<String, Object> redis) {
        this.redis = redis;
    }

    static String key(String limitId) {
        return "circuit:" + limitId;
    }

    @Override
    public CircuitState load(String limitId) {
        Map<Object, Object> h = redis.opsForHash().entries(key(limitId));
        if (h.isEmpty()) return CircuitState.CLOSED;
        return new CircuitState(
                "OPEN".equals(str(h, "state")),
                (int) lng(h, "consecutiveFailures"),
                lng(h, "pausedUntil"),
                str(h, "lastError"),
                lng(h, "lastFailureAt"));
    }

    @Override
    public void save(String limitId, CircuitState s) {
        Map<String, String> h = new HashMap<>();
        h.put("state", s.open() ? "OPEN" : "CLOSED");
        h.put("consecutiveFailures", String.valueOf(s.consecutiveFailures()));
        h.put("pausedUntil", String.valueOf(s.pausedUntil()));
        h.put("lastError", s.lastError() == null ? "" : s.lastError());
        h.put("lastFailureAt", String.valueOf(s.lastFailureAt()));
        redis.opsForHash().putAll(key(limitId), h);
        redis.expire(key(limitId), TTL);
    }

    @Override
    public void delete(String limitId) {
        redis.delete(key(limitId));
    }

    private static String str(Map<Object, Object> h, String f) {
        Object v = h.get(f);
        return v == null ? "" : v.toString();
    }

    private static long lng(Map<Object, Object> h, String f) {
        try {
            return Long.parseLong(str(h, f));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
