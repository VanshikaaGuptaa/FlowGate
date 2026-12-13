package com.UserRateLimiter.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * Turns the gateway's per-request records (the {@code req:<id>} hashes) into the numbers of a
 * route report. Pure functions, no Redis, so they can be tested directly.
 */
public final class ReportCalculator {

    private ReportCalculator() {
    }

    public static boolean isPending(String status) {
        return "QUEUED".equals(status) || "RETRYING".equals(status);
    }

    public static long num(Map<String, String> row, String field) {
        String v = row.get(field);
        if (v == null || v.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * @param rows      request records created inside the window
     * @param windowMs  length of the window that ends at {@code now}
     * @param buckets   number of bars in the timeline
     * @param keyName   maps an API key to the name shown to the user
     * @param truncated true if there were more requests than could be read
     */
    public static Map<String, Object> summarize(List<Map<String, String>> rows, long now, long windowMs,
            int buckets, Function<String, String> keyName, boolean truncated) {
        int delivered = 0;
        int failed = 0;
        int queued = 0;
        int retrying = 0;
        int retried = 0;
        long attemptsTotal = 0;
        List<Long> durations = new ArrayList<>();
        Map<String, Integer> reasons = new TreeMap<>();
        Map<String, int[]> perKey = new LinkedHashMap<>(); // total, delivered, failed, pending

        long start = now - windowMs;
        long width = Math.max(1, windowMs / buckets);
        int[][] timeline = new int[buckets][3]; // total, delivered, failed

        for (Map<String, String> r : rows) {
            String status = r.getOrDefault("status", "");
            long attempts = num(r, "attempts");
            attemptsTotal += attempts;
            if (attempts > 1) {
                retried++;
            }
            int[] k = perKey.computeIfAbsent(keyName.apply(r.getOrDefault("apiKey", "")), x -> new int[4]);
            k[0]++;
            long created = num(r, "createdAt");
            int b = (int) Math.min(buckets - 1, Math.max(0, (created - start) / width));
            timeline[b][0]++;
            switch (status) {
                case "DELIVERED" -> {
                    delivered++;
                    k[1]++;
                    timeline[b][1]++;
                    long fin = num(r, "finishedAt");
                    if (fin > 0 && created > 0 && fin >= created) {
                        durations.add(fin - created);
                    }
                }
                case "FAILED" -> {
                    failed++;
                    k[2]++;
                    timeline[b][2]++;
                    reasons.merge(r.getOrDefault("reason", "UNKNOWN"), 1, Integer::sum);
                }
                case "RETRYING" -> {
                    retrying++;
                    k[3]++;
                }
                default -> {
                    queued++;
                    k[3]++;
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("windowMs", windowMs);
        out.put("from", start);
        out.put("to", now);
        out.put("truncated", truncated);
        out.put("total", rows.size());
        out.put("delivered", delivered);
        out.put("failed", failed);
        out.put("queued", queued);
        out.put("retrying", retrying);
        out.put("retried", retried);
        out.put("avgAttempts", rows.isEmpty() ? 0.0 : round(attemptsTotal / (double) rows.size()));
        int finished = delivered + failed;
        out.put("successRate", finished == 0 ? null : round(100.0 * delivered / finished));
        out.put("latencyMs", latency(durations));
        out.put("failureReasons", reasons);

        List<Map<String, Object>> keys = new ArrayList<>();
        perKey.forEach((name, v) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("total", v[0]);
            m.put("delivered", v[1]);
            m.put("failed", v[2]);
            m.put("pending", v[3]);
            keys.add(m);
        });
        keys.sort((a, c) -> Integer.compare((Integer) c.get("total"), (Integer) a.get("total")));
        out.put("byKey", keys);

        List<Map<String, Object>> line = new ArrayList<>();
        for (int i = 0; i < buckets; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", start + i * width);
            m.put("total", timeline[i][0]);
            m.put("delivered", timeline[i][1]);
            m.put("failed", timeline[i][2]);
            line.add(m);
        }
        out.put("timeline", line);
        return out;
    }

    /** Time from "accepted" to "delivered", over delivered requests only. */
    static Map<String, Object> latency(List<Long> durations) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (durations.isEmpty()) {
            m.put("avg", null);
            m.put("p50", null);
            m.put("p95", null);
            m.put("max", null);
            return m;
        }
        List<Long> d = new ArrayList<>(durations);
        Collections.sort(d);
        long sum = 0;
        for (long x : d) {
            sum += x;
        }
        m.put("avg", Math.round(sum / (double) d.size()));
        m.put("p50", percentile(d, 50));
        m.put("p95", percentile(d, 95));
        m.put("max", d.get(d.size() - 1));
        return m;
    }

    /** Nearest-rank percentile of an ascending list. */
    static long percentile(List<Long> sorted, int p) {
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
    }

    private static double round(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
