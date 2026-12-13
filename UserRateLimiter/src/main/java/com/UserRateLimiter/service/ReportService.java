package com.UserRateLimiter.service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.entity.Route;
import com.UserRateLimiter.error.ApiException;
import com.UserRateLimiter.repository.ApiRepository;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads the per-request history the gateway keeps in Redis ({@code req:<id>}, {@code req_events:<id>},
 * {@code req_index:<routeId>}) and presents it to the owner of the route.
 */
@Service
public class ReportService {

    static final int BATCH = 500;
    static final int MAX_SCAN = 5000;

    private final StringRedisTemplate redis;
    private final RouteService routeService;
    private final ApiRepository keys;
    private final Clock clock = Clock.systemUTC();
    private final JsonMapper mapper = JsonMapper.builder().build();

    public ReportService(StringRedisTemplate redis, RouteService routeService, ApiRepository keys) {
        this.redis = redis;
        this.routeService = routeService;
        this.keys = keys;
    }

    /** One page of a route's requests, newest first. {@code before} = createdAt of the last row of the previous page. */
    public Map<String, Object> list(String email, Long routeId, String status, Long keyId, String q, int limit,
            Long before) {
        Route route = routeService.findOwned(email, routeId);
        int max = Math.max(1, Math.min(200, limit));
        KeyNames names = keyNames(route);
        String apiKeyFilter = null;
        if (keyId != null) {
            apiKeyFilter = names.apiKeyOf(keyId);
            if (apiKeyFilter == null) {
                throw ApiException.notFound("API key not found.");
            }
        }
        Set<String> statuses = parseStatuses(status);
        String needle = q == null || q.isBlank() ? null : q.trim().toLowerCase();

        List<Map<String, Object>> page = new ArrayList<>();
        boolean more = false;
        long cursor = before == null ? Long.MAX_VALUE : before - 1;
        int scanned = 0;
        outer:
        while (scanned < MAX_SCAN) {
            List<Map<String, String>> rows = fetch(route.getPublicId(), 0, cursor, BATCH);
            if (rows.isEmpty()) {
                break;
            }
            for (Map<String, String> r : rows) {
                scanned++;
                cursor = ReportCalculator.num(r, "createdAt") - 1;
                if (!matches(r, statuses, apiKeyFilter, needle)) {
                    continue;
                }
                if (page.size() == max) {
                    more = true;
                    break outer;
                }
                page.add(view(r, names, false));
            }
            if (rows.size() < BATCH) {
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requests", page);
        out.put("hasMore", more);
        out.put("nextBefore", page.isEmpty() ? null : page.get(page.size() - 1).get("createdAt"));
        out.put("scanLimited", scanned >= MAX_SCAN && !more);
        return out;
    }

    public Map<String, Object> summary(String email, Long routeId, String window) {
        Route route = routeService.findOwned(email, routeId);
        long windowMs;
        int buckets;
        switch (window == null ? "24h" : window) {
            case "1h" -> { windowMs = 3_600_000L; buckets = 12; }
            case "7d" -> { windowMs = 7 * 86_400_000L; buckets = 28; }
            case "24h" -> { windowMs = 86_400_000L; buckets = 24; }
            default -> throw ApiException.badRequest("invalid_window", "Window must be 1h, 24h or 7d.");
        }
        long now = clock.millis();
        List<Map<String, String>> all = new ArrayList<>();
        long cursor = Long.MAX_VALUE;
        boolean truncated = false;
        while (true) {
            List<Map<String, String>> rows = fetch(route.getPublicId(), now - windowMs, cursor, BATCH);
            all.addAll(rows);
            if (rows.size() < BATCH) {
                break;
            }
            if (all.size() >= MAX_SCAN) {
                truncated = true;
                break;
            }
            cursor = ReportCalculator.num(rows.get(rows.size() - 1), "createdAt") - 1;
        }
        KeyNames names = keyNames(route);
        Map<String, Object> out = ReportCalculator.summarize(all, now, windowMs, buckets, names::nameOf, truncated);
        out.put("routeId", route.getId());
        out.put("window", window == null ? "24h" : window);
        return out;
    }

    public Map<String, Object> detail(String email, Long routeId, String requestId) {
        Route route = routeService.findOwned(email, routeId);
        Map<String, String> r = hash(requestId);
        if (r == null || !route.getPublicId().equals(r.get("routeId"))) {
            throw ApiException.notFound("Request not found. It may be older than the retention period.");
        }
        Map<String, Object> out = view(r, keyNames(route), true);
        List<Object> events = new ArrayList<>();
        List<String> raw = redis.opsForList().range("req_events:" + requestId, 0, -1);
        if (raw != null) {
            for (String line : raw) {
                try {
                    events.add(mapper.readValue(line, Map.class));
                } catch (Exception e) {
                    // skip an unreadable line
                }
            }
        }
        out.put("events", events);
        return out;
    }

    // ---- reading Redis ----

    private Map<String, String> hash(String requestId) {
        Map<Object, Object> m = redis.opsForHash().entries("req:" + requestId);
        return m == null || m.isEmpty() ? null : stringify(m);
    }

    /** Newest-first request records of a route with createdAt in [min, max]. Expired records are skipped. */
    List<Map<String, String>> fetch(String publicId, long min, long max, int count) {
        Set<String> ids = redis.opsForZSet().reverseRangeByScore("req_index:" + publicId, min, max, 0, count);
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<String> order = new ArrayList<>(ids);
        List<Object> res = redis.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings({ "unchecked", "rawtypes" })
            public Object execute(RedisOperations ops) {
                for (String id : order) {
                    ops.opsForHash().entries("req:" + id);
                }
                return null;
            }
        });
        List<Map<String, String>> rows = new ArrayList<>(order.size());
        for (Object o : res) {
            if (o instanceof Map<?, ?> m && !m.isEmpty()) {
                rows.add(stringify(m));
            }
        }
        // keep the zset order even if some records expired
        rows.sort((a, b) -> Long.compare(ReportCalculator.num(b, "createdAt"), ReportCalculator.num(a, "createdAt")));
        return rows;
    }

    private static Map<String, String> stringify(Map<?, ?> m) {
        Map<String, String> out = new HashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
        return out;
    }

    // ---- presenting ----

    private boolean matches(Map<String, String> r, Set<String> statuses, String apiKey, String needle) {
        if (!statuses.isEmpty()) {
            String s = r.getOrDefault("status", "");
            boolean ok = statuses.contains(s) || (statuses.contains("PENDING") && ReportCalculator.isPending(s));
            if (!ok) {
                return false;
            }
        }
        if (apiKey != null && !apiKey.equals(r.get("apiKey"))) {
            return false;
        }
        return needle == null || r.getOrDefault("path", "").toLowerCase().contains(needle)
                || r.getOrDefault("requestId", "").toLowerCase().startsWith(needle);
    }

    private static Set<String> parseStatuses(String status) {
        if (status == null || status.isBlank()) {
            return Set.of();
        }
        Set<String> out = new java.util.HashSet<>();
        for (String s : status.split(",")) {
            String v = s.trim().toUpperCase();
            if (!Set.of("QUEUED", "RETRYING", "DELIVERED", "FAILED", "PENDING").contains(v)) {
                throw ApiException.badRequest("invalid_status",
                        "Status must be one of QUEUED, RETRYING, PENDING, DELIVERED, FAILED.");
            }
            out.add(v);
        }
        return out;
    }

    private Map<String, Object> view(Map<String, String> r, KeyNames names, boolean full) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("requestId", r.get("requestId"));
        m.put("status", r.get("status"));
        putIfSet(m, "reason", r.get("reason"));
        m.put("method", r.get("method"));
        m.put("path", r.get("path"));
        m.put("keyName", names.nameOf(r.getOrDefault("apiKey", "")));
        m.put("attempts", ReportCalculator.num(r, "attempts"));
        m.put("createdAt", ReportCalculator.num(r, "createdAt"));
        long fin = ReportCalculator.num(r, "finishedAt");
        m.put("finishedAt", fin == 0 ? null : fin);
        m.put("durationMs", fin == 0 ? null : fin - ReportCalculator.num(r, "createdAt"));
        long next = ReportCalculator.num(r, "nextRetryAt");
        m.put("nextRetryAt", next == 0 ? null : next);
        String ls = r.get("lastStatus");
        m.put("lastStatus", ls == null || ls.isBlank() ? null : ReportCalculator.num(r, "lastStatus"));
        putIfSet(m, "lastError", r.get("lastError"));
        if (full) {
            putIfSet(m, "lastBody", r.get("lastBody"));
        }
        return m;
    }

    private static void putIfSet(Map<String, Object> m, String k, String v) {
        m.put(k, v == null || v.isBlank() ? null : v);
    }

    private KeyNames keyNames(Route route) {
        Map<String, String> byKey = new HashMap<>();
        Map<Long, String> idToKey = new HashMap<>();
        for (ApiDefinition k : keys.findByRoute(route)) {
            byKey.put(k.getApiKey(), k.getName());
            idToKey.put(k.getId(), k.getApiKey());
        }
        return new KeyNames(byKey, idToKey);
    }

    private record KeyNames(Map<String, String> byKey, Map<Long, String> idToKey) {
        String nameOf(String apiKey) {
            return byKey.getOrDefault(apiKey, "(deleted key)");
        }

        String apiKeyOf(Long keyId) {
            return idToKey.get(keyId);
        }
    }
}
