package rateLimiter.queue;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis counters behind the dashboard and the per-key queue cap.
 *
 * <pre>
 *   queue_depth:&lt;apiKey&gt;            requests of one key accepted but not yet finally acked
 *   route_depth:&lt;limitId&gt;           the same, for the whole route
 *   metrics:incoming|outgoing:&lt;apiKey&gt;:&lt;sec&gt;      per key, per second (15 s TTL)
 *   metrics:route-in|route-out:&lt;limitId&gt;:&lt;sec&gt;    per route, per second (15 s TTL)
 * </pre>
 * Depth counters are kept in line with the real queue by {@link #resetDepths}, called by the
 * discovery sweep when a queue is empty, so a crash can never leave a key stuck at its cap.
 */
@Component
public class QueueMetrics {

    private static final Logger log = LoggerFactory.getLogger(QueueMetrics.class);
    private static final Duration SECOND_TTL = Duration.ofSeconds(15);

    private final RedisTemplate<String, Object> redis;

    public QueueMetrics(RedisTemplate<String, Object> redis) {
        this.redis = redis;
    }

    /**
     * Reserves a place in the queue for one more request of this key.
     *
     * @return false if the key already has {@code cap} requests waiting (nothing is reserved then)
     */
    public boolean tryReserve(String apiKey, String limitId, long cap) {
        Long depth = redis.opsForValue().increment("queue_depth:" + apiKey);
        if (depth != null && depth > cap) {
            redis.opsForValue().decrement("queue_depth:" + apiKey);
            return false;
        }
        redis.opsForValue().increment("route_depth:" + limitId);
        return true;
    }

    /** Gives the place back: the request is finally done, or never made it into the queue. */
    public void release(String apiKey, String limitId) {
        try {
            redis.opsForValue().decrement("queue_depth:" + apiKey);
            redis.opsForValue().decrement("route_depth:" + limitId);
        } catch (Exception e) {
            log.warn("limitId={} could not release queue depth: {}", limitId, e.getMessage());
        }
    }

    public void incoming(String apiKey, String limitId) {
        perSecond("metrics:incoming:" + apiKey, "metrics:route-in:" + limitId);
    }

    public void outgoing(String apiKey, String limitId) {
        perSecond("metrics:outgoing:" + apiKey, "metrics:route-out:" + limitId);
    }

    private void perSecond(String keyPrefix, String routePrefix) {
        try {
            long sec = System.currentTimeMillis() / 1000;
            for (String k : new String[] { keyPrefix + ":" + sec, routePrefix + ":" + sec }) {
                redis.opsForValue().increment(k);
                redis.expire(k, SECOND_TTL);
            }
        } catch (Exception e) {
            log.warn("could not update per-second metrics: {}", e.getMessage());
        }
    }

    /** Sets the depth counters to 0 (the queue is known to be empty). */
    public void resetDepths(Iterable<String> apiKeys, String limitId) {
        for (String apiKey : apiKeys) {
            Object v = redis.opsForValue().get("queue_depth:" + apiKey);
            if (v != null && !"0".equals(v.toString())) {
                log.info("limitId={} resetting stale queue_depth:{} (was {})", limitId, apiKey, v);
                redis.opsForValue().set("queue_depth:" + apiKey, "0");
            }
        }
        Object r = redis.opsForValue().get("route_depth:" + limitId);
        if (r != null && !"0".equals(r.toString())) {
            redis.opsForValue().set("route_depth:" + limitId, "0");
        }
    }
}
