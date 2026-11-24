package rateLimiter.service;

import java.util.Collections;
import java.util.List;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class RateLimiterService {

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

    public boolean isAllowed(String apiKey, double capacity, double refillRate) {
        List<?> result = redisTemplate.execute(
                rateLimiterScript,
                Collections.singletonList("rate_limit:" + apiKey),
                String.valueOf(capacity),
                String.valueOf(refillRate),
                String.valueOf(System.currentTimeMillis()));
        return result != null && !result.isEmpty()
                && result.get(0) instanceof Number n && n.longValue() == 1L;
    }

    /** Atomic per-second global counter (INCR + EXPIRE in one Lua call). */
    public boolean isGlobalAllowed(int maxRequestsPerSecond) {
        String key = "global:rps:" + (System.currentTimeMillis() / 1000);
        Long count = redisTemplate.execute(globalCounterScript, Collections.singletonList(key), "2");
        return count != null && count <= maxRequestsPerSecond;
    }
}
