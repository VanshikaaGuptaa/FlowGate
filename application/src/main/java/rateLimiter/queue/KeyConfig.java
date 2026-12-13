package rateLimiter.queue;

/** The parts of the Redis hash {@code api_key:<key>} the gateway cares about. */
public record KeyConfig(String apiKey, String limitId, Double capacity, Double refillRate, String targetUrl,
        Long maxRetryAgeSeconds) {

    /** Both bucket numbers present and sane. */
    public boolean usable() {
        return capacity != null && refillRate != null && capacity > 0 && refillRate >= 0;
    }
}
