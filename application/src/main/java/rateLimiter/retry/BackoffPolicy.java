package rateLimiter.retry;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.function.DoubleSupplier;

/** Exponential backoff with full jitter, plus Retry-After handling. */
public class BackoffPolicy {

    private final long baseMs;
    private final long maxMs;
    private final long retryAfterJitterMs;
    private final DoubleSupplier random; // [0,1)

    public BackoffPolicy(long baseMs, long maxMs, long retryAfterJitterMs, DoubleSupplier random) {
        this.baseMs = baseMs;
        this.maxMs = maxMs;
        this.retryAfterJitterMs = retryAfterJitterMs;
        this.random = random;
    }

    /** The upper bound of the window for a given attempt: min(max, base * 2^attempt). */
    public long ceilingMs(int attempt) {
        if (attempt < 0) attempt = 0;
        if (attempt >= 40) return maxMs;
        long exp = baseMs * (1L << attempt);
        if (exp < 0 || exp > maxMs) return maxMs; // overflow or over the cap
        return exp;
    }

    /** Full jitter: random(0, min(max, base * 2^attempt)). attempt is 0 for the first retry. */
    public long fullJitterMs(int attempt) {
        return (long) (random.getAsDouble() * ceilingMs(attempt));
    }

    /**
     * Delay before the next attempt. If the server sent Retry-After, wait at least that long
     * plus 0..retryAfterJitterMs; never less than the normal backoff.
     */
    public long delayMs(int attempt, Long retryAfterMs) {
        long backoff = fullJitterMs(attempt);
        if (retryAfterMs == null) {
            return backoff;
        }
        long jitter = (long) (random.getAsDouble() * (retryAfterJitterMs + 1));
        return Math.max(backoff, retryAfterMs + jitter);
    }

    /**
     * Parses Retry-After: either delta-seconds ("120") or an HTTP date. Returns milliseconds from
     * now (never negative), or null if absent or unparseable.
     */
    public static Long parseRetryAfterMs(String header, Clock clock) {
        if (header == null) return null;
        String v = header.trim();
        if (v.isEmpty()) return null;
        if (v.chars().allMatch(Character::isDigit)) {
            try {
                return Math.min(Long.parseLong(v), Long.MAX_VALUE / 1000) * 1000L;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        try {
            Instant at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0L, Duration.between(clock.instant(), at).toMillis());
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
