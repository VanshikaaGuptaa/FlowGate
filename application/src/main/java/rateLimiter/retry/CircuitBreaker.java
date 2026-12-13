package rateLimiter.retry;

import java.time.Clock;
import java.util.function.DoubleSupplier;

/**
 * Pauses a whole limit when its upstream keeps failing.
 *
 * <ul>
 *   <li>After {@code failureThreshold} consecutive retryable failures: OPEN, paused for
 *       {@code initialPause}, doubling on each further failure up to {@code maxPause}, with jitter.</li>
 *   <li>While OPEN the worker waits until {@code pausedUntil}, then sends exactly one attempt
 *       (the probe). Success closes the circuit and resets the counters; failure pauses again, longer.</li>
 *   <li>A 429 opens the circuit immediately, for as long as Retry-After says (plus 0..1 s jitter).</li>
 * </ul>
 *
 * There is exactly one worker per limit (single active consumer), so the read-modify-write on
 * the shared state needs no extra locking.
 */
public class CircuitBreaker {

    private final CircuitStore store;
    private final Clock clock;
    private final int failureThreshold;
    private final long initialPauseMs;
    private final long maxPauseMs;
    private final long retryAfterJitterMs;
    private final DoubleSupplier random;

    public CircuitBreaker(CircuitStore store, Clock clock, int failureThreshold, long initialPauseMs,
            long maxPauseMs, long retryAfterJitterMs, DoubleSupplier random) {
        this.store = store;
        this.clock = clock;
        this.failureThreshold = failureThreshold;
        this.initialPauseMs = initialPauseMs;
        this.maxPauseMs = maxPauseMs;
        this.retryAfterJitterMs = retryAfterJitterMs;
        this.random = random;
    }

    public CircuitState state(String limitId) {
        return store.load(limitId);
    }

    /** Milliseconds the worker must still wait before it may send; 0 if it may send now. */
    public long pauseRemainingMs(String limitId) {
        CircuitState s = store.load(limitId);
        if (!s.open()) return 0;
        return Math.max(0, s.pausedUntil() - clock.millis());
    }

    /** The upstream answered sensibly (2xx, or a permanent 4xx): close and reset. */
    public void recordSuccess(String limitId) {
        CircuitState s = store.load(limitId);
        if (s.open() || s.consecutiveFailures() != 0) {
            store.save(limitId, new CircuitState(false, 0, 0, s.lastError(), s.lastFailureAt()));
        }
    }

    /**
     * A retryable failure.
     *
     * @param retryAfterMs Retry-After in ms for a 429/503, or null
     * @param rateLimited  the failure was a 429
     * @return the resulting state
     */
    public CircuitState recordFailure(String limitId, String error, Long retryAfterMs, boolean rateLimited) {
        CircuitState prev = store.load(limitId);
        long now = clock.millis();
        int failures = prev.consecutiveFailures() + 1;
        boolean open = prev.open();
        long pausedUntil = prev.pausedUntil();

        if (rateLimited && retryAfterMs != null) {
            open = true;
            pausedUntil = now + retryAfterMs + (long) (random.getAsDouble() * (retryAfterJitterMs + 1));
        } else if (failures >= failureThreshold) {
            open = true;
            pausedUntil = now + pauseMs(failures - failureThreshold);
        }
        CircuitState next = new CircuitState(open, failures, open ? pausedUntil : 0,
                truncate(error), now);
        store.save(limitId, next);
        return next;
    }

    /** initial * 2^n, capped, with +-20% jitter (still capped). */
    long pauseMs(int n) {
        long p = initialPauseMs;
        for (int i = 0; i < n && p < maxPauseMs; i++) {
            p *= 2;
        }
        p = Math.min(p, maxPauseMs);
        long jittered = (long) (p * (0.8 + 0.4 * random.getAsDouble()));
        return Math.min(jittered, maxPauseMs);
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() > 500 ? s.substring(0, 500) : s;
    }
}
