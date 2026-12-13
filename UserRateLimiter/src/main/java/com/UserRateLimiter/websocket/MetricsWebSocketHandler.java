package com.UserRateLimiter.websocket;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Component
public class MetricsWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(MetricsWebSocketHandler.class);

    private final RedisTemplate<String, String> redisTemplate;
    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(4);
    private final Map<String, ScheduledFuture<?>> tasks = new ConcurrentHashMap<>();

    public MetricsWebSocketHandler(RedisTemplate<String, String> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        String path = session.getUri().getPath();
        String id = path.substring(path.lastIndexOf('/') + 1);
        boolean routeMode = path.contains("/ws/metrics/route/") || path.contains("/metrics/route/");

        log.debug("WebSocket metrics connection established for {} {}", routeMode ? "route" : "API key", id);

        ScheduledFuture<?> future = executor.scheduleAtFixedRate(() -> {
            if (!session.isOpen()) {
                cancelTask(session.getId());
                return;
            }

            try {
                long currentSec = System.currentTimeMillis() / 1000;
                long targetSec = currentSec - 1; // completed second

                // Resolve which limit (queue + bucket) this id belongs to, and its rate.
                Map<Object, Object> keyHash = routeMode ? Map.of()
                        : redisTemplate.opsForHash().entries("api_key:" + id);
                String limitId;
                Map<Object, Object> rateHash;
                if (routeMode) {
                    limitId = id;
                    rateHash = redisTemplate.opsForHash().entries("route:" + id);
                } else if (keyHash.get("routeId") != null) {
                    limitId = keyHash.get("routeId").toString();
                    rateHash = redisTemplate.opsForHash().entries("route:" + limitId);
                } else { // key created before routes existed
                    Object legacyLimit = keyHash.get("limitId");
                    limitId = legacyLimit != null ? legacyLimit.toString() : id;
                    rateHash = keyHash;
                }

                String capStr = (String) rateHash.get("capacity");
                String refillStr = (String) rateHash.get("refillRate");
                double capacity = capStr != null ? Double.parseDouble(capStr) : 10.0;
                double refillRate = refillStr != null ? Double.parseDouble(refillStr) : 1.0;

                // Per-second counters: the key's own, or the route's totals
                String inKey = routeMode ? "metrics:route-in:" + id : "metrics:incoming:" + id;
                String outKey = routeMode ? "metrics:route-out:" + id : "metrics:outgoing:" + id;
                String depthKey = routeMode ? "route_depth:" + id : "queue_depth:" + id;

                String incomingVal = redisTemplate.opsForValue().get(inKey + ":" + targetSec);
                int incoming = incomingVal != null ? Integer.parseInt(incomingVal) : 0;

                String outgoingVal = redisTemplate.opsForValue().get(outKey + ":" + targetSec);
                int outgoing = outgoingVal != null ? Integer.parseInt(outgoingVal) : 0;

                String depthVal = redisTemplate.opsForValue().get(depthKey);
                int queueDepth = depthVal != null ? Math.max(0, Integer.parseInt(depthVal)) : 0;

                String tokensVal = (String) redisTemplate.opsForHash().get("rate_limit:" + limitId, "tokens");
                String lastRefillStr = (String) redisTemplate.opsForHash().get("rate_limit:" + limitId, "lastRefillTime");

                double tokens;
                if (tokensVal == null || lastRefillStr == null) {
                    tokens = capacity;
                } else {
                    try {
                        double storedTokens = Double.parseDouble(tokensVal);
                        long lastRefillTime = Long.parseLong(lastRefillStr);
                        long now = System.currentTimeMillis();
                        double elapsed = (now - lastRefillTime) / 1000.0;
                        double refill = elapsed * refillRate;
                        tokens = Math.min(capacity, Math.max(0.0, storedTokens + refill));
                    } catch (NumberFormatException e) {
                        tokens = capacity;
                    }
                }

                // Manually construct JSON to avoid Jackson ObjectMapper classpath dependency
                String json = String.format(
                    "{\"timestamp\":%d,\"incoming\":%d,\"outgoing\":%d,\"queueDepth\":%d,\"tokens\":%.2f,\"capacity\":%.2f,\"refillRate\":%.2f}",
                    System.currentTimeMillis(),
                    incoming,
                    outgoing,
                    queueDepth,
                    tokens,
                    capacity,
                    refillRate
                );

                session.sendMessage(new TextMessage(json));

            } catch (Exception e) {
                log.warn("Error sending metrics to WS client: {}", e.getMessage());
            }
        }, 0, 1000, TimeUnit.MILLISECONDS);

        tasks.put(session.getId(), future);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        log.debug("WebSocket metrics connection closed: {}", session.getId());
        cancelTask(session.getId());
    }

    private void cancelTask(String sessionId) {
        ScheduledFuture<?> future = tasks.remove(sessionId);
        if (future != null) {
            future.cancel(true);
        }
    }
}
