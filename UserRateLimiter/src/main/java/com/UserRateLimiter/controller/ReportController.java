package com.UserRateLimiter.controller;

import java.util.Map;

import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.UserRateLimiter.service.ReportService;

/**
 * What happened to the requests sent through a route (kept by the gateway for a few days).
 * <pre>
 *   GET /routes/{id}/report?window=1h|24h|7d        totals, success rate, latency, failures, per key, timeline
 *   GET /routes/{id}/requests?status=&amp;keyId=&amp;q=&amp;limit=&amp;before=    one page, newest first
 *   GET /routes/{id}/requests/{requestId}           one request with every attempt
 * </pre>
 */
@RestController
@RequestMapping("/routes/{id}")
public class ReportController {

    private final ReportService reports;

    public ReportController(ReportService reports) {
        this.reports = reports;
    }

    @GetMapping("/report")
    public Map<String, Object> report(@PathVariable Long id, @RequestParam(defaultValue = "24h") String window) {
        return reports.summary(email(), id, window);
    }

    @GetMapping("/requests")
    public Map<String, Object> requests(@PathVariable Long id,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long keyId,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) Long before) {
        return reports.list(email(), id, status, keyId, q, limit, before);
    }

    @GetMapping("/requests/{requestId}")
    public Map<String, Object> request(@PathVariable Long id, @PathVariable String requestId) {
        return reports.detail(email(), id, requestId);
    }

    private static String email() {
        return (String) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
    }
}
