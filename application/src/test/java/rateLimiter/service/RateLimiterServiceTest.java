package rateLimiter.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.ResponseEntity;

import rateLimiter.controller.RateLimiterController;
import rateLimiter.service.RateLimiterService.Decision;

/** Replaces ReproTest: no Spring context, no live Redis. The Lua script itself runs in the integration tests. */
class RateLimiterServiceTest {

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private RateLimiterService serviceReturning(List<?> scriptResult) {
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        when(redis.execute(any(DefaultRedisScript.class), anyList(), any(Object[].class)))
                .thenReturn((List) scriptResult);
        return new RateLimiterService(redis, new DefaultRedisScript<>(), new DefaultRedisScript<>());
    }

    @Test
    void allowedResultHasNoWait() {
        Decision d = serviceReturning(List.of(1L, 9L, 0L)).tryAcquire("k", 10, 1);
        assertThat(d).isEqualTo(new Decision(true, 9, 0));
    }

    @Test
    void deniedResultCarriesTheWaitHint() {
        Decision d = serviceReturning(List.of(0L, 0L, 4200L)).tryAcquire("k", 10, 0.2);
        assertThat(d.allowed()).isFalse();
        assertThat(d.waitMs()).isEqualTo(4200);
    }

    @Test
    void oldTwoElementShapeStillParses() {
        Decision d = serviceReturning(List.of(1L, 5L)).tryAcquire("k", 10, 1);
        assertThat(d.allowed()).isTrue();
        assertThat(d.tokensLeft()).isEqualTo(5);
    }

    @Test
    void isAllowedIsAShortcut() {
        assertThat(serviceReturning(List.of(1L, 0L, 0L)).isAllowed("k", 1, 1)).isTrue();
        assertThat(serviceReturning(List.of(0L, 0L, 10L)).isAllowed("k", 1, 1)).isFalse();
    }

    @Test
    void controllerReportsRetryAfterOnlyWhenDenied() {
        RateLimiterService svc = mock(RateLimiterService.class);
        when(svc.tryAcquire(eq("k"), eq(10.0), eq(1.0))).thenReturn(new Decision(false, 0, 750));
        ResponseEntity<Map<String, Object>> denied = new RateLimiterController(svc).check("k", 10, 1);
        assertThat(denied.getBody()).containsEntry("allowed", false).containsEntry("retryAfterMs", 750L);

        when(svc.tryAcquire(eq("j"), eq(10.0), eq(1.0))).thenReturn(new Decision(true, 9, 0));
        ResponseEntity<Map<String, Object>> ok = new RateLimiterController(svc).check("j", 10, 1);
        assertThat(ok.getBody()).containsEntry("allowed", true).containsEntry("tokensLeft", 9L)
                .doesNotContainKey("retryAfterMs");
    }
}
