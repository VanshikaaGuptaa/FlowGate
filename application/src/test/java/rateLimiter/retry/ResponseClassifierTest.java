package rateLimiter.retry;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import rateLimiter.retry.ResponseClassifier.Outcome;

class ResponseClassifierTest {

    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    @ParameterizedTest
    @ValueSource(ints = { 200, 201, 202, 204, 299 })
    void twoXxIsSuccess(int status) {
        assertThat(ResponseClassifier.classifyStatus(status, null, clock).outcome()).isEqualTo(Outcome.SUCCESS);
    }

    @ParameterizedTest
    @ValueSource(ints = { 400, 401, 402, 403, 404, 405, 409, 410, 422, 451 })
    void clientErrorsArePermanent(int status) {
        assertThat(ResponseClassifier.classifyStatus(status, null, clock).outcome()).isEqualTo(Outcome.PERMANENT);
    }

    @ParameterizedTest
    @ValueSource(ints = { 408, 425, 429, 500, 501, 502, 503, 504, 599 })
    void retryableStatuses(int status) {
        assertThat(ResponseClassifier.classifyStatus(status, null, clock).outcome()).isEqualTo(Outcome.RETRYABLE);
    }

    @ParameterizedTest
    @ValueSource(ints = { 100, 301, 302, 304 })
    void otherStatusesAreNotRetried(int status) {
        assertThat(ResponseClassifier.classifyStatus(status, null, clock).outcome()).isEqualTo(Outcome.PERMANENT);
    }

    @ParameterizedTest
    @CsvSource({ "429,3,3000", "503,3,3000", "500,3,", "408,3,", "404,3," })
    void retryAfterOnlyHonouredFor429And503(int status, String header, Long expectedMs) {
        assertThat(ResponseClassifier.classifyStatus(status, header, clock).retryAfterMs()).isEqualTo(expectedMs);
    }

    @Test
    void only429IsRateLimit() {
        assertThat(ResponseClassifier.classifyStatus(429, "1", clock).isRateLimit()).isTrue();
        assertThat(ResponseClassifier.classifyStatus(503, "1", clock).isRateLimit()).isFalse();
    }

    @Test
    void networkProblemsAreRetryable() {
        assertThat(ResponseClassifier.classifyException(new ConnectException("refused")).outcome())
                .isEqualTo(Outcome.RETRYABLE);
        assertThat(ResponseClassifier.classifyException(new UnknownHostException("nope")).outcome())
                .isEqualTo(Outcome.RETRYABLE);
        assertThat(ResponseClassifier.classifyException(new IOException("Connection reset")).outcome())
                .isEqualTo(Outcome.RETRYABLE);
        assertThat(ResponseClassifier.classifyException(new TimeoutException("slow")).outcome())
                .isEqualTo(Outcome.RETRYABLE);
        // wrapped, as WebClient does
        assertThat(ResponseClassifier.classifyException(new RuntimeException("wrapped", new ConnectException("x")))
                .outcome()).isEqualTo(Outcome.RETRYABLE);
    }

    @Test
    void unbuildableRequestIsInvalid() {
        assertThat(ResponseClassifier.classifyException(new IllegalArgumentException("bad uri")).outcome())
                .isEqualTo(Outcome.INVALID);
    }
}
