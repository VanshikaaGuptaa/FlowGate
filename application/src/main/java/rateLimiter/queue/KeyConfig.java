package rateLimiter.queue;

/**
 * Everything the gateway needs to know about one API key, resolved through its route.
 *
 * @param limitId     queue + token bucket + circuit id. For a key on a route this is the route id,
 *                    so every key of the route shares one limit.
 * @param maxQueued   most requests of THIS key allowed to wait in the queue at once
 */
public record KeyConfig(String apiKey, String limitId, Double capacity, Double refillRate, String targetUrl,
        Long maxRetryAgeSeconds, long maxQueued) {

    /** Both bucket numbers present and sane. */
    public boolean usable() {
        return capacity != null && refillRate != null && capacity > 0 && refillRate >= 0;
    }
}
