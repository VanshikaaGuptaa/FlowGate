package rateLimiter.retry;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {

    static class MutableClock extends Clock {
        long now = 1_000_000;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(now); }
        @Override public long millis() { return now; }
        void advance(long ms) { now += ms; }
    }

    static class MemoryStore implements CircuitStore {
        final Map<String, CircuitState> m = new HashMap<>();
        public CircuitState load(String id) { return m.getOrDefault(id, CircuitState.CLOSED); }
        public void save(String id, CircuitState s) { m.put(id, s); }
        public void delete(String id) { m.remove(id); }
    }

    private MutableClock clock;
    private MemoryStore store;
    private CircuitBreaker cb;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        store = new MemoryStore();
        // random fixed at 0.5 => jitter factor exactly 1.0 for pauses, +500ms for Retry-After
        cb = new CircuitBreaker(store, clock, 5, 5000, 300_000, 1000, () -> 0.5);
    }

    private void fail(int times) {
        for (int i = 0; i < times; i++) cb.recordFailure("L", "HTTP 503", null, false);
    }

    @Test
    void startsClosed() {
        assertThat(cb.pauseRemainingMs("L")).isZero();
        assertThat(cb.state("L").open()).isFalse();
    }

    @Test
    void staysClosedBelowThreshold() {
        fail(4);
        assertThat(cb.state("L").open()).isFalse();
        assertThat(cb.state("L").consecutiveFailures()).isEqualTo(4);
        assertThat(cb.pauseRemainingMs("L")).isZero();
    }

    @Test
    void opensAtThresholdWithInitialPause() {
        fail(5);
        CircuitState s = cb.state("L");
        assertThat(s.open()).isTrue();
        assertThat(s.pausedUntil()).isEqualTo(clock.now + 5000);
        assertThat(s.lastError()).isEqualTo("HTTP 503");
        assertThat(s.lastFailureAt()).isEqualTo(clock.now);
        assertThat(cb.pauseRemainingMs("L")).isEqualTo(5000);
    }

    @Test
    void pauseCountsDownAndEnds() {
        fail(5);
        clock.advance(3000);
        assertThat(cb.pauseRemainingMs("L")).isEqualTo(2000);
        clock.advance(2000);
        assertThat(cb.pauseRemainingMs("L")).isZero();
        assertThat(cb.state("L").open()).as("stays OPEN until a probe succeeds").isTrue();
    }

    @Test
    void failedProbePausesLonger() {
        fail(5);
        clock.advance(5000);
        cb.recordFailure("L", "probe failed", null, false);   // 6th failure
        assertThat(cb.pauseRemainingMs("L")).isEqualTo(10_000);
        clock.advance(10_000);
        cb.recordFailure("L", "probe failed", null, false);   // 7th
        assertThat(cb.pauseRemainingMs("L")).isEqualTo(20_000);
    }

    @Test
    void pauseIsCappedAtFiveMinutes() {
        fail(5 + 20);
        assertThat(cb.pauseRemainingMs("L")).isEqualTo(300_000);
    }

    @Test
    void successfulProbeClosesAndResets() {
        fail(7);
        clock.advance(60_000);
        cb.recordSuccess("L");
        CircuitState s = cb.state("L");
        assertThat(s.open()).isFalse();
        assertThat(s.consecutiveFailures()).isZero();
        assertThat(cb.pauseRemainingMs("L")).isZero();
        // and it takes a full N failures to open again
        fail(4);
        assertThat(cb.state("L").open()).isFalse();
    }

    @Test
    void successInTheMiddleBreaksTheStreak() {
        fail(4);
        cb.recordSuccess("L");
        fail(4);
        assertThat(cb.state("L").open()).isFalse();
    }

    @Test
    void rateLimitOpensImmediatelyFromRetryAfter() {
        cb.recordFailure("L", "HTTP 429", 2000L, true);
        CircuitState s = cb.state("L");
        assertThat(s.open()).isTrue();
        assertThat(s.consecutiveFailures()).isEqualTo(1);
        assertThat(s.pausedUntil()).isEqualTo(clock.now + 2000 + 500); // 500 = jitter at random 0.5
    }

    @Test
    void rateLimitWithoutRetryAfterIsAnOrdinaryFailure() {
        cb.recordFailure("L", "HTTP 429", null, true);
        assertThat(cb.state("L").open()).isFalse();
    }

    @Test
    void limitsAreIndependent() {
        fail(5);
        assertThat(cb.pauseRemainingMs("OTHER")).isZero();
    }

    @Test
    void jitterStaysWithinTwentyPercentAndCap() {
        for (double r : new double[] { 0.0, 0.5, 0.999999 }) {
            CircuitBreaker b = new CircuitBreaker(new MemoryStore(), clock, 5, 5000, 300_000, 1000, () -> r);
            assertThat(b.pauseMs(0)).isBetween(4000L, 6000L);
            assertThat(b.pauseMs(30)).isBetween(240_000L, 300_000L);
        }
    }
}
