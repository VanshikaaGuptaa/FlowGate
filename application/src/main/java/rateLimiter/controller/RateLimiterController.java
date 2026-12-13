package rateLimiter.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import rateLimiter.service.RateLimiterService;
import rateLimiter.service.RateLimiterService.Decision;

/**
 * Manual check of a token bucket: takes a token from {@code rate_limit:<key>} if there is one.
 * (Restored from main; it was lost in an earlier local commit.)
 */
@RestController
@RequestMapping("/rate-limit")
public class RateLimiterController {

    private final RateLimiterService rateLimiterService;

    public RateLimiterController(RateLimiterService rateLimiterService) {
        this.rateLimiterService = rateLimiterService;
    }

    /**
     * @return {@code allowed}, {@code tokensLeft} and, when not allowed, {@code retryAfterMs}
     *         (how long until the next token exists)
     */
    @PostMapping("/check")
    public ResponseEntity<Map<String, Object>> check(
            @RequestParam String key,
            @RequestParam(defaultValue = "10.0") double capacity,
            @RequestParam(defaultValue = "1.0") double refillRate) {

        Decision d = rateLimiterService.tryAcquire(key, capacity, refillRate);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("allowed", d.allowed());
        response.put("tokensLeft", d.tokensLeft());
        if (!d.allowed()) {
            response.put("retryAfterMs", d.waitMs());
        }
        return ResponseEntity.ok(response);
    }
}
