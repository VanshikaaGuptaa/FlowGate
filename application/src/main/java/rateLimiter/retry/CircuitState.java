package rateLimiter.retry;

/**
 * Mirror of the Redis hash {@code circuit:<limitId>}.
 *
 * @param open                 state OPEN (true) or CLOSED (false)
 * @param consecutiveFailures  retryable failures in a row
 * @param pausedUntil          epoch ms; meaningful while open
 */
public record CircuitState(boolean open, int consecutiveFailures, long pausedUntil, String lastError,
        long lastFailureAt) {

    public static final CircuitState CLOSED = new CircuitState(false, 0, 0, "", 0);
}
