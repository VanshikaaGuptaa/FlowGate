package com.UserRateLimiter.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class ReportCalculatorTest {

    private static final long NOW = 10_000_000L;
    private static final long HOUR = 3_600_000L;

    private static Map<String, String> row(String status, String key, long created, long finished, int attempts,
            String reason) {
        Map<String, String> m = new java.util.HashMap<>();
        m.put("status", status);
        m.put("apiKey", key);
        m.put("createdAt", String.valueOf(created));
        m.put("attempts", String.valueOf(attempts));
        if (finished > 0) {
            m.put("finishedAt", String.valueOf(finished));
        }
        if (reason != null) {
            m.put("reason", reason);
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summarize(List<Map<String, String>> rows) {
        return ReportCalculator.summarize(rows, NOW, HOUR, 12, k -> "name-" + k, false);
    }

    @Test
    void emptyWindowHasNoRatesOrLatencies() {
        Map<String, Object> s = summarize(List.of());
        assertThat(s.get("total")).isEqualTo(0);
        assertThat(s.get("successRate")).isNull();
        assertThat((Map<String, Object>) s.get("latencyMs")).containsEntry("p95", null);
        assertThat((List<?>) s.get("timeline")).hasSize(12);
    }

    @Test
    void countsStatusesRetriesReasonsAndSuccessRate() {
        List<Map<String, String>> rows = new ArrayList<>();
        rows.add(row("DELIVERED", "a", NOW - 1000, NOW - 900, 1, null));
        rows.add(row("DELIVERED", "a", NOW - 2000, NOW - 1000, 3, null));
        rows.add(row("DELIVERED", "b", NOW - 3000, NOW - 2000, 1, null));
        rows.add(row("FAILED", "b", NOW - 4000, NOW - 3000, 1, "UPSTREAM_REJECTED"));
        rows.add(row("RETRYING", "a", NOW - 5000, 0, 2, null));
        rows.add(row("QUEUED", "a", NOW - 6000, 0, 0, null));

        Map<String, Object> s = summarize(rows);
        assertThat(s).containsEntry("total", 6).containsEntry("delivered", 3).containsEntry("failed", 1)
                .containsEntry("retrying", 1).containsEntry("queued", 1).containsEntry("retried", 2);
        assertThat(s.get("successRate")).as("3 of the 4 finished ones").isEqualTo(75.0);
        assertThat(s.get("avgAttempts")).isEqualTo(1.3); // 8 attempts / 6 requests
        assertThat((Map<String, Object>) s.get("failureReasons")).containsExactly(Map.entry("UPSTREAM_REJECTED", 1));
    }

    @Test
    @SuppressWarnings("unchecked")
    void latencyIsAcceptedToDeliveredOverDeliveredOnly() {
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 1; i <= 20; i++) { // durations 100..2000 ms
            rows.add(row("DELIVERED", "a", NOW - 50_000, NOW - 50_000 + i * 100L, 1, null));
        }
        rows.add(row("FAILED", "a", NOW - 50_000, NOW - 1, 1, "MAX_AGE_EXCEEDED")); // must not count
        Map<String, Object> lat = (Map<String, Object>) summarize(rows).get("latencyMs");
        assertThat(lat).containsEntry("max", 2000L).containsEntry("p50", 1000L).containsEntry("p95", 1900L)
                .containsEntry("avg", 1050L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void perKeyBreakdownIsSortedByVolumeAndTimelineBucketsByCreationTime() {
        List<Map<String, String>> rows = new ArrayList<>();
        rows.add(row("DELIVERED", "a", NOW - HOUR + 10, NOW - HOUR + 20, 1, null));          // first bucket
        rows.add(row("FAILED", "b", NOW - HOUR + 10, NOW - HOUR + 20, 1, "INVALID_REQUEST")); // first bucket
        rows.add(row("DELIVERED", "b", NOW - 10, NOW - 5, 1, null));                          // last bucket
        rows.add(row("DELIVERED", "b", NOW - 20, NOW - 5, 1, null));                          // last bucket

        Map<String, Object> s = summarize(rows);
        List<Map<String, Object>> byKey = (List<Map<String, Object>>) s.get("byKey");
        assertThat(byKey.get(0)).containsEntry("name", "name-b").containsEntry("total", 3)
                .containsEntry("delivered", 2).containsEntry("failed", 1);
        assertThat(byKey.get(1)).containsEntry("name", "name-a").containsEntry("total", 1);

        List<Map<String, Object>> line = (List<Map<String, Object>>) s.get("timeline");
        assertThat(line.get(0)).containsEntry("total", 2).containsEntry("delivered", 1).containsEntry("failed", 1);
        assertThat(line.get(11)).containsEntry("total", 2).containsEntry("delivered", 2);
        assertThat(line.subList(1, 11)).allSatisfy(b -> assertThat(b).containsEntry("total", 0));
    }

    @Test
    void percentileUsesNearestRank() {
        List<Long> d = List.of(10L, 20L, 30L, 40L);
        assertThat(ReportCalculator.percentile(d, 50)).isEqualTo(20L);
        assertThat(ReportCalculator.percentile(d, 95)).isEqualTo(40L);
        assertThat(ReportCalculator.percentile(List.of(7L), 95)).isEqualTo(7L);
    }

    @Test
    void numToleratesMissingAndBrokenValues() {
        assertThat(ReportCalculator.num(Map.of(), "x")).isZero();
        assertThat(ReportCalculator.num(Map.of("x", "abc"), "x")).isZero();
        assertThat(ReportCalculator.num(Map.of("x", " 42 "), "x")).isEqualTo(42);
    }
}
