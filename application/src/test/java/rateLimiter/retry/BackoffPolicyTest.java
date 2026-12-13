package rateLimiter.retry;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Random;

import org.junit.jupiter.api.Test;

class BackoffPolicyTest {

    private final Clock clock = Clock.fixed(Instant.parse("2015-10-21T07:28:00Z"), ZoneOffset.UTC);

    private BackoffPolicy policy(double fixedRandom) {
        return new BackoffPolicy(1000, 60_000, 1000, () -> fixedRandom);
    }

    @Test
    void ceilingDoublesThenCaps() {
        BackoffPolicy p = policy(0.5);
        assertThat(p.ceilingMs(0)).isEqualTo(1000);
        assertThat(p.ceilingMs(1)).isEqualTo(2000);
        assertThat(p.ceilingMs(5)).isEqualTo(32_000);
        assertThat(p.ceilingMs(6)).isEqualTo(60_000);   // 64s capped
        assertThat(p.ceilingMs(100)).isEqualTo(60_000); // no overflow
    }

    @Test
    void fullJitterStaysInsideWindow() {
        BackoffPolicy p = new BackoffPolicy(1000, 60_000, 1000, new Random(42)::nextDouble);
        for (int attempt = 0; attempt < 12; attempt++) {
            long ceiling = p.ceilingMs(attempt);
            for (int i = 0; i < 500; i++) {
                assertThat(p.fullJitterMs(attempt)).isBetween(0L, ceiling);
            }
        }
    }

    @Test
    void fullJitterReachesBothEnds() {
        assertThat(policy(0.0).fullJitterMs(3)).isZero();
        assertThat(policy(0.999999).fullJitterMs(3)).isGreaterThan(7900).isLessThanOrEqualTo(8000);
    }

    @Test
    void retryAfterIsAFloorPlusJitter() {
        // backoff window for attempt 0 is <= 1s, Retry-After 5s -> at least 5s, at most 6s
        BackoffPolicy p = new BackoffPolicy(1000, 60_000, 1000, new Random(7)::nextDouble);
        for (int i = 0; i < 500; i++) {
            assertThat(p.delayMs(0, 5000L)).isBetween(5000L, 6000L);
        }
    }

    @Test
    void retryAfterNeverShortensBackoff() {
        // random backoff = ~32s, Retry-After only 1s -> backoff wins
        assertThat(policy(0.999).delayMs(5, 1000L)).isGreaterThan(30_000);
    }

    @Test
    void noRetryAfterMeansPlainBackoff() {
        assertThat(policy(0.5).delayMs(2, null)).isEqualTo(2000);
    }

    @Test
    void retryAfterSeconds() {
        assertThat(BackoffPolicy.parseRetryAfterMs("2", clock)).isEqualTo(2000L);
        assertThat(BackoffPolicy.parseRetryAfterMs(" 120 ", clock)).isEqualTo(120_000L);
        assertThat(BackoffPolicy.parseRetryAfterMs("0", clock)).isZero();
    }

    @Test
    void retryAfterHttpDate() {
        assertThat(BackoffPolicy.parseRetryAfterMs("Wed, 21 Oct 2015 07:28:30 GMT", clock)).isEqualTo(30_000L);
        // a date in the past means "now"
        assertThat(BackoffPolicy.parseRetryAfterMs("Wed, 21 Oct 2015 07:00:00 GMT", clock)).isZero();
    }

    @Test
    void retryAfterGarbageIsIgnored() {
        assertThat(BackoffPolicy.parseRetryAfterMs(null, clock)).isNull();
        assertThat(BackoffPolicy.parseRetryAfterMs("", clock)).isNull();
        assertThat(BackoffPolicy.parseRetryAfterMs("soon", clock)).isNull();
        assertThat(BackoffPolicy.parseRetryAfterMs("-5", clock)).isNull();
        assertThat(BackoffPolicy.parseRetryAfterMs("1.5", clock)).isNull();
    }
}
