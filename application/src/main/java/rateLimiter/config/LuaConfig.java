package rateLimiter.config;

import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.script.DefaultRedisScript;

@Configuration
public class LuaConfig {

    @Bean
    public DefaultRedisScript<List> rateLimiterScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setResultType(List.class);
        script.setScriptText("""
                local key = KEYS[1]
                local capacity = tonumber(ARGV[1])
                local refillRate = tonumber(ARGV[2])
                local now = tonumber(ARGV[3])

                local data = redis.call("HMGET", key, "tokens", "lastRefillTime")
                local tokens = tonumber(data[1])
                local lastRefillTime = tonumber(data[2])

                if tokens == nil then
                    tokens = capacity
                    lastRefillTime = now
                end

                local elapsed = (now - lastRefillTime) / 1000
                tokens = math.min(capacity, tokens + elapsed * refillRate)

                local allowed = 0
                local waitMs = 0
                if tokens >= 1 then
                    tokens = tokens - 1
                    allowed = 1
                elseif refillRate > 0 then
                    -- milliseconds until one whole token is available
                    waitMs = math.ceil((1 - tokens) / refillRate * 1000)
                else
                    waitMs = 3600000
                end

                redis.call("HMSET", key, "tokens", tostring(tokens), "lastRefillTime", now)
                redis.call("EXPIRE", key, 3600)

                return { allowed, math.floor(tokens), waitMs }
                """);
        return script;
    }

    /**
     * Atomic fixed-window counter: INCR + EXPIRE in one step so a crash between the two
     * can never leave an immortal counter. KEYS[1] = counter key, ARGV[1] = ttl seconds.
     */
    @Bean
    public DefaultRedisScript<Long> globalCounterScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setResultType(Long.class);
        script.setScriptText("""
                local c = redis.call('INCR', KEYS[1])
                if c == 1 then redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1])) end
                return c
                """);
        return script;
    }
}
