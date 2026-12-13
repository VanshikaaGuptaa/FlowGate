package rateLimiter.config;

import java.time.Clock;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import rateLimiter.retry.BackoffPolicy;
import rateLimiter.retry.CircuitBreaker;
import rateLimiter.retry.RedisCircuitStore;

@Configuration
public class RetryConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public BackoffPolicy backoffPolicy(FlowgateProperties p) {
        FlowgateProperties.Retry r = p.getRetry();
        return new BackoffPolicy(r.getBaseBackoffMs(), r.getMaxBackoffMs(), r.getRetryAfterJitterMs(),
                () -> ThreadLocalRandom.current().nextDouble());
    }

    @Bean
    public CircuitBreaker circuitBreaker(FlowgateProperties p, RedisCircuitStore store, Clock clock) {
        FlowgateProperties.Circuit c = p.getCircuit();
        return new CircuitBreaker(store, clock, c.getFailureThreshold(), c.getInitialPauseMs(),
                c.getMaxPauseMs(), p.getRetry().getRetryAfterJitterMs(),
                () -> ThreadLocalRandom.current().nextDouble());
    }
}
