package rateLimiter.service;

import java.util.Collections;
import java.util.List;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class RateLimiterService {

    /**
     * Result of one token-bucket attempt.
     *
     * @param allowed       a token was taken
     * @param tokensLeft    whole tokens left after this call
     * @param waitMs        when not allowed: milliseconds until the next token exists (0 when allowed)
     */
    public record Decision(boolean allowed, long tokensLeft, long waitMs) {
    }

    private final RedisTemplate<String, Object> redisTemplate;
    private final DefaultRedisScript<List> rateLimiterScript;
    private final DefaultRedisScript<Long> globalCounterScript;

    public RateLimiterService(RedisTemplate<String, Object> redisTemplate,
            DefaultRedisScript<List> rateLimiterScript,
            DefaultRedisScript<Long> globalCounterScript) {
        this.redisTemplate = redisTemplate;
        this.rateLimiterScript = rateLimiterScript;
        this.globalCounterScript = globalCounterScript;
    }

    /** Take a token from the bucket {@code rate_limit:<limitId>} if there is one. */
    public Decision tryAcquire(String limitId, double capacity, double refillRate) {
        List<?> result = redisTemplate.execute(
                rateLimiterScript,
                Collections.singletonList("rate_limit:" + limitId),
                String.valueOf(capacity),
                String.valueOf(refillRate),
                String.valueOf(System.currentTimeMillis()));
        if (result == null || result.isEmpty()) {
            throw new IllegalStateException("rate limiter script returned nothing");
        }
        boolean allowed = num(result, 0) == 1L;
        return new Decision(allowed, num(result, 1), allowed ? 0 : num(result, 2));
    }

    public boolean isAllowed(String limitId, double capacity, double refillRate) {
        return tryAcquire(limitId, capacity, refillRate).allowed();
    }

    private static long num(List<?> list, int i) {
        return list.size() > i && list.get(i) instanceof Number n ? n.longValue() : 0L;
    }

    /** Atomic per-second global counter (INCR + EXPIRE in one Lua call). */
    public boolean isGlobalAllowed(int maxRequestsPerSecond) {
        String key = "global:rps:" + (System.currentTimeMillis() / 1000);
        Long count = redisTemplate.execute(globalCounterScript, Collections.singletonList(key), "2");
        return count != null && count <= maxRequestsPerSecond;
    }
}
