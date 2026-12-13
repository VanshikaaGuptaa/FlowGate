package rateLimiter.retry;

import java.time.Clock;
import java.util.concurrent.TimeoutException;

/**
 * Decides what a forwarding attempt means. Pure logic, no I/O.
 *
 * <pre>
 *  2xx                                  SUCCESS      ack
 *  4xx except 408, 425, 429             PERMANENT    ack, never retry (a declined payment is an answer)
 *  408, 425, 429, 5xx                   RETRYABLE
 *  timeout, refused, reset, DNS, ...    RETRYABLE
 *  anything else (1xx, 3xx)             PERMANENT    (we do not follow redirects); same handling
 *  request cannot even be built         INVALID      dead-letter now
 * </pre>
 */
public final class ResponseClassifier {

    public enum Outcome { SUCCESS, PERMANENT, RETRYABLE, INVALID }

    /**
     * @param status      HTTP status, or null when there was no response
     * @param error       short description for logs / DLQ headers
     * @param retryAfterMs value of Retry-After in ms (429/503 only), or null
     * @param body        first 2 KB of the response body for non-2xx answers, or null
     */
    public record Classification(Outcome outcome, Integer status, String error, Long retryAfterMs, String body) {
        public Classification(Outcome outcome, Integer status, String error, Long retryAfterMs) {
            this(outcome, status, error, retryAfterMs, null);
        }

        public Classification withBody(String body) {
            return new Classification(outcome, status, error, retryAfterMs, body);
        }

        public boolean isRateLimit() {
            return status != null && status == 429;
        }
    }

    private ResponseClassifier() {
    }

    public static Classification classifyStatus(int status, String retryAfterHeader, Clock clock) {
        if (status >= 200 && status < 300) {
            return new Classification(Outcome.SUCCESS, status, null, null);
        }
        boolean retryable = status == 408 || status == 425 || status == 429 || status >= 500;
        if (!retryable) {
            return new Classification(Outcome.PERMANENT, status, "HTTP " + status, null);
        }
        Long retryAfter = (status == 429 || status == 503)
                ? BackoffPolicy.parseRetryAfterMs(retryAfterHeader, clock) : null;
        return new Classification(Outcome.RETRYABLE, status, "HTTP " + status, retryAfter);
    }

    public static Classification classifyException(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
        if (t instanceof IllegalArgumentException || root instanceof IllegalArgumentException) {
            // bad URL / method: retrying can never help
            return new Classification(Outcome.INVALID, null, msg, null);
        }
        if (t instanceof TimeoutException || root instanceof TimeoutException) {
            return new Classification(Outcome.RETRYABLE, null, "timeout: " + msg, null);
        }
        // connection refused / reset, DNS failure, premature close, read timeout...
        return new Classification(Outcome.RETRYABLE, null, msg, null);
    }
}
