package com.UserRateLimiter.service;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.UserRateLimiter.entity.ApiDefinition;
import com.UserRateLimiter.entity.Route;

/**
 * The one place that writes what the gateway reads:
 * <pre>
 *   route:&lt;publicId&gt;   targetUrl, capacity, refillRate, maxQueuedPerKey, maxRetryAgeSeconds
 *   api_key:&lt;key&gt;      routeId, name, queueCap
 * </pre>
 * (The gateway also still understands older key hashes that carry capacity/refillRate themselves.)
 */
@Component
public class GatewayRedis {

    private final StringRedisTemplate redis;

    public GatewayRedis(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void writeRoute(Route r) {
        String key = "route:" + r.getPublicId();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("targetUrl", r.getTargetUrl() == null ? "" : r.getTargetUrl());
        h.put("capacity", String.valueOf(r.getCapacity()));
        h.put("refillRate", String.valueOf(r.getRefillRate()));
        h.put("maxQueuedPerKey", String.valueOf(r.getMaxQueuedPerKey()));
        redis.opsForHash().putAll(key, h);
        if (r.getMaxRetryAgeSeconds() != null) {
            redis.opsForHash().put(key, "maxRetryAgeSeconds", String.valueOf(r.getMaxRetryAgeSeconds()));
        } else {
            redis.opsForHash().delete(key, "maxRetryAgeSeconds");
        }
    }

    public void writeKey(ApiDefinition k) {
        String key = "api_key:" + k.getApiKey();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("routeId", k.getRoute().getPublicId());
        h.put("name", k.getName() == null ? "" : k.getName());
        redis.opsForHash().putAll(key, h);
        if (k.getQueueCap() != null) {
            redis.opsForHash().put(key, "queueCap", String.valueOf(k.getQueueCap()));
        } else {
            redis.opsForHash().delete(key, "queueCap");
        }
    }

    /** Removes the key; its queued requests are dead-lettered by the gateway (API_KEY_DELETED). */
    public void deleteKey(String apiKey) {
        redis.delete("api_key:" + apiKey);
        redis.delete("queue_depth:" + apiKey);
        redis.delete("throttle:" + apiKey);
    }

    public void deleteRoute(String publicId) {
        redis.delete("route:" + publicId);
        redis.delete("rate_limit:" + publicId);
        redis.delete("route_depth:" + publicId);
        redis.delete("circuit:" + publicId);
    }

    public boolean routeExists(String publicId) {
        return Boolean.TRUE.equals(redis.hasKey("route:" + publicId));
    }

    public boolean keyExists(String apiKey) {
        return Boolean.TRUE.equals(redis.hasKey("api_key:" + apiKey));
    }

    public boolean isRateLimited(String apiKey) {
        return Boolean.TRUE.equals(redis.hasKey("throttle:" + apiKey));
    }

    public long depth(String redisKey) {
        String v = redis.opsForValue().get(redisKey);
        try {
            return v == null ? 0 : Math.max(0, Long.parseLong(v));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** True while the gateway has paused this route after repeated upstream failures. */
    public boolean circuitOpen(String publicId, long nowMs) {
        Object state = redis.opsForHash().get("circuit:" + publicId, "state");
        Object until = redis.opsForHash().get("circuit:" + publicId, "pausedUntil");
        if (!"OPEN".equals(state) || until == null) return false;
        try {
            return Long.parseLong(until.toString()) > nowMs;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
