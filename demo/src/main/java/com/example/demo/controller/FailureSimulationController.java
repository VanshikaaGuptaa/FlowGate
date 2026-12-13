package com.example.demo.controller;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Endpoints for trying FlowGate's retry behaviour by hand.
 *
 * <pre>
 *   /flaky?failures=3        503 for the first 3 calls, then 200
 *   /flaky?failures=3&amp;id=a   same, with its own counter "a" (use a new id for a fresh run)
 *   /ratelimited?retryAfter=2            always 429 with "Retry-After: 2"
 *   /ratelimited?retryAfter=2&amp;times=1    429 once, then 200
 * </pre>
 * Both accept any HTTP method, since FlowGate forwards the method the client chose.
 */
@RestController
public class FailureSimulationController {

    private final Map<String, AtomicInteger> counters = new ConcurrentHashMap<>();

    @RequestMapping(path = "/flaky", method = { RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT })
    public ResponseEntity<Map<String, Object>> flaky(
            @RequestParam(defaultValue = "3") int failures,
            @RequestParam(defaultValue = "default") String id) {
        int call = counters.computeIfAbsent("flaky:" + id, k -> new AtomicInteger()).incrementAndGet();
        System.out.println("[BACKEND] /flaky id=" + id + " call #" + call + " (fails first " + failures + ")");
        if (call <= failures) {
            return ResponseEntity.status(503).body(Map.of("status", "unavailable", "call", call));
        }
        return ResponseEntity.ok(Map.of("status", "ok", "call", call));
    }

    @RequestMapping(path = "/ratelimited", method = { RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT })
    public ResponseEntity<Map<String, Object>> rateLimited(
            @RequestParam(defaultValue = "2") int retryAfter,
            @RequestParam(defaultValue = "-1") int times,
            @RequestParam(defaultValue = "default") String id) {
        int call = counters.computeIfAbsent("ratelimited:" + id, k -> new AtomicInteger()).incrementAndGet();
        System.out.println("[BACKEND] /ratelimited id=" + id + " call #" + call + " (Retry-After " + retryAfter + ")");
        if (times < 0 || call <= times) {
            return ResponseEntity.status(429).header("Retry-After", String.valueOf(retryAfter))
                    .body(Map.of("status", "too many requests", "call", call));
        }
        return ResponseEntity.ok(Map.of("status", "ok", "call", call));
    }
}
