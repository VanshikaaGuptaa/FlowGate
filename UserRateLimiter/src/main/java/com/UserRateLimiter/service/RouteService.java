package com.UserRateLimiter.service;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.entity.Route;
import com.UserRateLimiter.entity.User;
import com.UserRateLimiter.error.ApiException;
import com.UserRateLimiter.payload.KeyRequest;
import com.UserRateLimiter.payload.RouteRequest;
import com.UserRateLimiter.repository.ApiRepository;
import com.UserRateLimiter.repository.RouteRepository;
import com.UserRateLimiter.repository.UserRepository;

/**
 * Routes (target URL + one shared rate limit) and the API keys that live under them.
 * Every change is written to Redis straight away, where the gateway picks it up.
 */
@Service
public class RouteService {

    public static final int DEFAULT_MAX_QUEUED_PER_KEY = 1000;

    private final RouteRepository routes;
    private final ApiRepository keys;
    private final UserRepository users;
    private final GatewayRedis gateway;

    public RouteService(RouteRepository routes, ApiRepository keys, UserRepository users, GatewayRedis gateway) {
        this.routes = routes;
        this.keys = keys;
        this.users = users;
        this.gateway = gateway;
    }

    // ---- routes ----

    @Transactional
    public Route createRoute(String email, RouteRequest req) {
        validate(req);
        Route r = new Route();
        r.setPublicId(UUID.randomUUID().toString());
        r.setUser(user(email));
        apply(r, req);
        routes.save(r);
        gateway.writeRoute(r);
        return r;
    }

    @Transactional
    public Route updateRoute(String email, Long id, RouteRequest req) {
        validate(req);
        Route r = ownedRoute(email, id);
        apply(r, req);
        routes.save(r);
        gateway.writeRoute(r); // workers pick up the new rate/target within seconds
        return r;
    }

    /**
     * @param deleteKeys what to do when the route still has keys: false refuses (409), true deletes
     *                   them too. Requests still queued for deleted keys are dead-lettered.
     */
    @Transactional
    public void deleteRoute(String email, Long id, boolean deleteKeys) {
        Route r = ownedRoute(email, id);
        List<ApiDefinition> routeKeys = keys.findByRoute(r);
        if (!routeKeys.isEmpty() && !deleteKeys) {
            throw ApiException.conflict("route_has_keys",
                    "This route still has " + routeKeys.size() + " API key(s). Delete them first, or confirm deleting them too.");
        }
        for (ApiDefinition k : routeKeys) {
            gateway.deleteKey(k.getApiKey());
            keys.delete(k);
        }
        gateway.deleteRoute(r.getPublicId());
        routes.delete(r);
    }

    /** All of a user's routes with their keys and live numbers, for the dashboard. */
    public List<Map<String, Object>> listRoutes(String email) {
        List<Map<String, Object>> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Route r : routes.findByUser(user(email))) {
            List<Map<String, Object>> keyViews = new ArrayList<>();
            for (ApiDefinition k : keys.findByRoute(r)) {
                keyViews.add(keyView(k, r));
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("routeId", r.getPublicId());
            m.put("name", r.getName());
            m.put("targetUrl", r.getTargetUrl());
            m.put("capacity", r.getCapacity());
            m.put("refillRate", r.getRefillRate());
            m.put("maxQueuedPerKey", r.getMaxQueuedPerKey());
            m.put("maxRetryAgeSeconds", r.getMaxRetryAgeSeconds());
            m.put("queueDepth", gateway.depth("route_depth:" + r.getPublicId()));
            m.put("status", gateway.circuitOpen(r.getPublicId(), now) ? "PAUSED" : "ACTIVE");
            m.put("keys", keyViews);
            out.add(m);
        }
        return out;
    }

    // ---- keys ----

    @Transactional
    public ApiDefinition createKey(String email, Long routeId, KeyRequest req) {
        Route r = ownedRoute(email, routeId);
        if (req == null || req.getName() == null || req.getName().isBlank()) {
            throw ApiException.badRequest("missing_name", "Give the API key a name.");
        }
        if (req.getQueueCap() != null && req.getQueueCap() < 1) {
            throw ApiException.badRequest("invalid_queue_cap", "Queue cap must be at least 1.");
        }
        ApiDefinition k = new ApiDefinition();
        k.setName(req.getName().trim());
        k.setApiKey(UUID.randomUUID().toString());
        k.setRoute(r);
        k.setQueueCap(req.getQueueCap());
        k.setUser(r.getUser());
        // legacy columns mirror the route so rows stay readable by older code
        k.setTargetUrl(r.getTargetUrl());
        k.setCapacity(r.getCapacity());
        k.setRefillRate(r.getRefillRate());
        keys.save(k);
        gateway.writeKey(k);
        return k;
    }

    @Transactional
    public void deleteKey(String email, Long keyId) {
        ApiDefinition k = keys.findById(keyId).orElseThrow(() -> ApiException.notFound("API key not found."));
        if (k.getUser() == null || !k.getUser().getEmail().equals(email)) {
            throw ApiException.notFound("API key not found."); // do not reveal other users' ids
        }
        gateway.deleteKey(k.getApiKey());
        keys.delete(k);
    }

    public Map<String, Object> keyView(ApiDefinition k, Route r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", k.getId());
        m.put("name", k.getName());
        m.put("apiKey", k.getApiKey());
        m.put("queueCap", k.getQueueCap());
        m.put("effectiveQueueCap", k.getQueueCap() != null ? k.getQueueCap() : r.getMaxQueuedPerKey());
        m.put("queueDepth", gateway.depth("queue_depth:" + k.getApiKey()));
        m.put("routeId", r.getPublicId());
        return m;
    }

    // ---- helpers ----

    private void apply(Route r, RouteRequest req) {
        r.setName(req.getName().trim());
        r.setTargetUrl(req.getTargetUrl().trim());
        r.setCapacity(req.getCapacity());
        r.setRefillRate(req.getRefillRate());
        r.setMaxQueuedPerKey(req.getMaxQueuedPerKey() == null ? DEFAULT_MAX_QUEUED_PER_KEY : req.getMaxQueuedPerKey());
        r.setMaxRetryAgeSeconds(req.getMaxRetryAgeSeconds());
    }

    static void validate(RouteRequest req) {
        if (req == null || req.getName() == null || req.getName().isBlank()) {
            throw ApiException.badRequest("missing_name", "Give the route a name.");
        }
        if (req.getTargetUrl() == null || req.getTargetUrl().isBlank()) {
            throw ApiException.badRequest("missing_target", "Target URL is required.");
        }
        try {
            URI u = URI.create(req.getTargetUrl().trim());
            String scheme = u.getScheme();
            if (u.getHost() == null || scheme == null
                    || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_target", "Target URL must be a full http:// or https:// URL.");
        }
        if (!(req.getCapacity() > 0) || Double.isInfinite(req.getCapacity())) {
            throw ApiException.badRequest("invalid_capacity", "Capacity must be greater than 0.");
        }
        if (!(req.getRefillRate() > 0) || Double.isInfinite(req.getRefillRate())) {
            throw ApiException.badRequest("invalid_rate", "Requests per second must be greater than 0.");
        }
        if (req.getMaxQueuedPerKey() != null && req.getMaxQueuedPerKey() < 1) {
            throw ApiException.badRequest("invalid_queue_cap", "Max queued per key must be at least 1.");
        }
        if (req.getMaxRetryAgeSeconds() != null && req.getMaxRetryAgeSeconds() < 1) {
            throw ApiException.badRequest("invalid_retry_age", "Max retry age must be at least 1 second.");
        }
    }

    private User user(String email) {
        return users.findByEmail(email).orElseThrow(() -> ApiException.notFound("User not found."));
    }

    /** The route, if it belongs to this user; otherwise a 404 (other users' ids are not revealed). */
    public Route findOwned(String email, Long id) {
        return ownedRoute(email, id);
    }

    private Route ownedRoute(String email, Long id) {
        Route r = routes.findById(id).orElseThrow(() -> ApiException.notFound("Route not found."));
        if (r.getUser() == null || !r.getUser().getEmail().equals(email)) {
            throw ApiException.notFound("Route not found."); // do not reveal other users' ids
        }
        return r;
    }
}
