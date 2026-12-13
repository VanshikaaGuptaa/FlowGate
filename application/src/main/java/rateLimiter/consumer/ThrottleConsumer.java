package rateLimiter.consumer;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import com.rabbitmq.client.Channel;

import rateLimiter.config.FlowgateProperties;
import rateLimiter.dto.ThrottleRequest;
import rateLimiter.forward.UpstreamClient;
import rateLimiter.queue.DeadLetterService;
import rateLimiter.queue.KeyConfig;
import rateLimiter.queue.KeyConfigRepository;
import rateLimiter.queue.MessageCodec;
import rateLimiter.queue.QueueMetrics;
import rateLimiter.queue.PublishFailedException;
import rateLimiter.report.RequestLog;
import rateLimiter.retry.BackoffPolicy;
import rateLimiter.retry.CircuitBreaker;
import rateLimiter.retry.ResponseClassifier.Classification;
import rateLimiter.service.RateLimiterService;
import rateLimiter.service.RateLimiterService.Decision;

/**
 * Handles one message at a time per limit (one consumer per queue, prefetch 1, manual acks).
 *
 * <p>The message is acked only when it is finally dealt with: delivered, permanently rejected by
 * the upstream (4xx), or dead-lettered. Failures are retried IN PLACE (the message stays unacked
 * at the head of its queue), so requests of one limit stay in order and other limits keep flowing
 * on their own threads. On shutdown or interrupt the message is never acked, so RabbitMQ
 * redelivers it.
 */
@Component
public class ThrottleConsumer {

    private static final Logger log = LoggerFactory.getLogger(ThrottleConsumer.class);
    private static final long INFLIGHT_TTL_MS = 120_000;
    private static final long INFLIGHT_REFRESH_MS = 30_000;
    private static final long KEY_RECHECK_NANOS = 5_000_000_000L;

    private final KeyConfigRepository keys;
    private final RateLimiterService limiter;
    private final UpstreamClient upstream;
    private final CircuitBreaker circuit;
    private final BackoffPolicy backoff;
    private final DeadLetterService deadLetters;
    private final MessageCodec codec;
    private final QueueMetrics metrics;
    private final RequestLog requestLog;
    private final RedisTemplate<String, Object> redis;
    private final FlowgateProperties props;
    private final ShutdownFlag shutdown;
    private final Clock clock;
    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);

    public ThrottleConsumer(KeyConfigRepository keys, RateLimiterService limiter, UpstreamClient upstream,
            CircuitBreaker circuit, BackoffPolicy backoff, DeadLetterService deadLetters, MessageCodec codec,
            QueueMetrics metrics, RequestLog requestLog, RedisTemplate<String, Object> redis, FlowgateProperties props, ShutdownFlag shutdown, Clock clock) {
        this.keys = keys;
        this.limiter = limiter;
        this.upstream = upstream;
        this.circuit = circuit;
        this.backoff = backoff;
        this.deadLetters = deadLetters;
        this.codec = codec;
        this.metrics = metrics;
        this.requestLog = requestLog;
        this.redis = redis;
        this.props = props;
        this.shutdown = shutdown;
        this.clock = clock;
    }

    /** Redis key that says "a worker is busy with a message of this limit" (see queue cleanup). */
    public static String inflightKey(String limitId) {
        return "inflight:" + limitId;
    }

    /** Entry point called by the listener container on a consumer thread. */
    public void onMessage(Message message, Channel channel) throws IOException {
        String queueLimit = limitIdFromQueue(message.getMessageProperties().getConsumerQueue());
        try {
            handle(message, channel);
        } finally {
            // only after the ack/nack, so cleanup never sees "empty queue, nothing in flight" too early
            if (queueLimit != null) {
                clearInflight(queueLimit);
            }
        }
    }

    private void handle(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        String queue = message.getMessageProperties().getConsumerQueue();
        String limitId = limitIdFromQueue(queue);

        ThrottleRequest req;
        try {
            req = codec.fromMessage(message);
        } catch (Exception e) {
            log.error("limitId={} attempt=0 unparseable message, dead-lettering raw: {}", limitId, e.getMessage());
            try {
                deadLetters.deadLetterRaw(message, limitId, "UNPARSEABLE", e.getMessage(), clock.millis());
                channel.basicAck(tag, false);
            } catch (RuntimeException re) {
                log.error("limitId={} attempt=0 could not dead-letter raw message: {}", limitId, re.getMessage());
                nackRequeue(channel, tag, limitId, 0);
            }
            return;
        }
        if (limitId == null || limitId.isBlank()) {
            limitId = req.getLimitId() != null ? req.getLimitId() : req.getApiKey();
        }
        req.setLimitId(limitId);
        if (req.getRequestId() == null || req.getRequestId().isBlank()) {
            // queued by an older gateway: give it an id so it shows up in reports from now on
            req.setRequestId(UUID.randomUUID().toString());
            requestLog.accepted(req);
        }

        try {
            touchInflight(limitId);
            process(req, limitId);
        } catch (InterruptedException e) {
            // Shutdown or interrupt while waiting: do NOT ack. Hand the message back for redelivery.
            log.info("limitId={} attempt={} interrupted while waiting; leaving message for redelivery",
                    limitId, req.getAttempts());
            nackRequeue(channel, tag, limitId, req.getAttempts());
            return;
        } catch (RuntimeException e) {
            // Redis down, script error, ... Not the upstream's fault: try again shortly.
            log.error("limitId={} attempt={} infrastructure error, message will be redelivered: {}",
                    limitId, req.getAttempts(), e.toString());
            try {
                sleep(2000, limitId);
            } catch (InterruptedException ie) {
                // fall through to the nack
            }
            nackRequeue(channel, tag, limitId, req.getAttempts());
            return;
        }

        // Final state reached (delivered / rejected / dead-lettered): ack, then count it as gone.
        try {
            channel.basicAck(tag, false);
        } catch (Exception e) {
            log.warn("limitId={} attempt={} ack failed (message will be redelivered): {}", limitId,
                    req.getAttempts(), e.toString());
            return;
        }
        metrics.release(req.getApiKey(), limitId);
    }

    /** Runs the attempt/retry loop until the message reaches a final state. */
    void process(ThrottleRequest req, String limitId) throws InterruptedException {
        if (req.getEnqueuedAt() == null) {
            req.setEnqueuedAt(clock.millis()); // legacy message: counts from first consumption
        }
        String apiKey = req.getApiKey();

        while (true) {
            int attemptNo = req.getAttempts() + 1;

            KeyConfig cfg = keys.find(apiKey);
            if (cfg == null) {
                deadLetter(req, limitId, "API_KEY_DELETED", null, "api key no longer exists", null, false);
                return;
            }
            if (!cfg.usable()) {
                deadLetter(req, limitId, "INVALID_KEY_CONFIG", null, "capacity/refillRate missing or invalid", null, false);
                return;
            }

            // The route owns the target: an edited target URL applies to requests already queued.
            if (cfg.targetUrl() != null && !cfg.targetUrl().isBlank()) {
                req.setTargetUrl(cfg.targetUrl().trim());
            }

            long pause = circuit.pauseRemainingMs(limitId);
            if (pause > 0) {
                log.info("limitId={} attempt={} circuit open, waiting {} ms before the probe", limitId,
                        attemptNo, pause);
                sleep(pause, limitId);
                continue;
            }

            if (!awaitToken(limitId, cfg, attemptNo)) {
                continue; // key vanished or changed while waiting: re-evaluate from the top
            }

            req.setAttempts(attemptNo);
            recordOutgoing(apiKey, limitId, attemptNo);
            Classification c = upstream.send(req);
            checkNotStopping();

            switch (c.outcome()) {
                case SUCCESS -> {
                    circuit.recordSuccess(limitId);
                    requestLog.delivered(req, attemptNo, c.status());
                    log.info("limitId={} attempt={} delivered {} {}{} -> {}", limitId, attemptNo, req.getMethod(),
                            req.getTargetUrl(), req.getPath(), c.status());
                    return;
                }
                case PERMANENT -> {
                    // The upstream answered, so it is alive; but nobody sees this failure unless we
                    // keep it, so it goes to the dead-letter queue before the ack.
                    circuit.recordSuccess(limitId);
                    log.warn("limitId={} attempt={} upstream rejected {} {}{} with {}; dead-lettering, not retrying",
                            limitId, attemptNo, req.getMethod(), req.getTargetUrl(), req.getPath(), c.status());
                    deadLetter(req, limitId, "UPSTREAM_REJECTED", c.status(), c.error(), c.body(), true);
                    return;
                }
                case INVALID -> {
                    deadLetter(req, limitId, "INVALID_REQUEST", null, c.error(), null, true);
                    return;
                }
                case RETRYABLE -> {
                    circuit.recordFailure(limitId, c.error(), c.retryAfterMs(), c.isRateLimit());
                    long delay = Math.max(backoff.delayMs(attemptNo - 1, c.retryAfterMs()),
                            circuit.pauseRemainingMs(limitId));
                    long age = clock.millis() + delay - req.getEnqueuedAt();
                    long maxAge = maxAgeMs(cfg);
                    if (age > maxAge) {
                        log.warn("limitId={} attempt={} giving up: next attempt would be at age {} ms > max {} ms",
                                limitId, attemptNo, age, maxAge);
                        deadLetter(req, limitId, "MAX_AGE_EXCEEDED", c.status(), c.error(), c.body(), true);
                        return;
                    }
                    log.warn("limitId={} attempt={} failed ({}); retrying in {} ms", limitId, attemptNo,
                            c.error(), delay);
                    requestLog.attemptFailed(req, attemptNo, c.status(), c.error(), delay);
                    sleep(delay, limitId);
                }
            }
        }
    }

    /**
     * Sleeps until a token is available (sleeping exactly as long as the bucket says, clamped),
     * then takes it. Every ~5 s of waiting it re-reads the key so a deleted key or a changed
     * rate is noticed.
     *
     * @return false if the key's config changed or vanished while waiting (no token was taken)
     */
    private boolean awaitToken(String limitId, KeyConfig cfg, int attemptNo) throws InterruptedException {
        FlowgateProperties.Wait w = props.getWait();
        long lastCheck = System.nanoTime();
        while (true) {
            Decision d = limiter.tryAcquire(limitId, cfg.capacity(), cfg.refillRate());
            if (d.allowed()) {
                return true;
            }
            if (System.nanoTime() - lastCheck > KEY_RECHECK_NANOS) {
                KeyConfig fresh = keys.find(cfg.apiKey());
                if (fresh == null || !fresh.equals(cfg)) {
                    return false;
                }
                lastCheck = System.nanoTime();
            }
            long ms = Math.max(w.getMinMs(), Math.min(w.getMaxMs(), d.waitMs()));
            log.trace("limitId={} attempt={} no token, sleeping {} ms", limitId, attemptNo, ms);
            sleep(ms, limitId);
        }
    }

    private void deadLetter(ThrottleRequest req, String limitId, String reason, Integer status, String error,
            String body, boolean attempted)
            throws InterruptedException {
        while (true) {
            try {
                deadLetters.deadLetter(req, limitId, reason, status, error, body, clock.millis());
                break;
            } catch (PublishFailedException e) {
                log.error("limitId={} attempt={} dead-letter publish not confirmed ({}); retrying in 2 s",
                        limitId, req.getAttempts(), e.getMessage());
                sleep(2000, limitId);
            }
        }
        requestLog.failed(req, reason, status, error, body, attempted);
        try {
            redis.opsForValue().increment("metrics:failed:" + limitId);
        } catch (Exception e) {
            log.warn("limitId={} attempt={} could not bump metrics:failed: {}", limitId, req.getAttempts(),
                    e.getMessage());
        }
        log.warn("limitId={} attempt={} dead-lettered: reason={} lastStatus={} lastError={}", limitId,
                req.getAttempts(), reason, status, error);
    }

    private long maxAgeMs(KeyConfig cfg) {
        long seconds = cfg.maxRetryAgeSeconds() != null && cfg.maxRetryAgeSeconds() > 0
                ? cfg.maxRetryAgeSeconds() : props.getRetry().getMaxAgeSeconds();
        // A message is held unacked while it retries; stay below RabbitMQ's consumer timeout.
        long ceiling = Math.max(1000, props.getQueue().getConsumerTimeoutMs() - 60_000);
        return Math.min(seconds * 1000, ceiling);
    }

    private void recordOutgoing(String apiKey, String limitId, int attemptNo) {
        metrics.outgoing(apiKey, limitId);
    }

    // ---- waiting ----

    private final java.util.Map<String, Long> lastInflightRefresh = new java.util.concurrent.ConcurrentHashMap<>();

    /** Interruptible sleep that also notices shutdown and keeps the in-flight marker alive. */
    private void sleep(long ms, String limitId) throws InterruptedException {
        long end = System.nanoTime() + ms * 1_000_000L;
        while (true) {
            checkNotStopping();
            long left = (end - System.nanoTime()) / 1_000_000L;
            if (left <= 0) {
                return;
            }
            Thread.sleep(Math.min(left, 250));
            if (System.currentTimeMillis() - lastInflightRefresh.getOrDefault(limitId, 0L) > INFLIGHT_REFRESH_MS) {
                touchInflight(limitId);
            }
        }
    }

    private void checkNotStopping() throws InterruptedException {
        if (shutdown.isStopping() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("gateway is stopping");
        }
    }

    private void touchInflight(String limitId) {
        try {
            redis.opsForValue().set(inflightKey(limitId), instanceId, Duration.ofMillis(INFLIGHT_TTL_MS));
            lastInflightRefresh.put(limitId, System.currentTimeMillis());
        } catch (Exception e) {
            log.debug("limitId={} could not refresh in-flight marker: {}", limitId, e.getMessage());
        }
    }

    private void clearInflight(String limitId) {
        try {
            lastInflightRefresh.remove(limitId);
            redis.delete(inflightKey(limitId));
        } catch (Exception e) {
            log.debug("limitId={} could not clear in-flight marker: {}", limitId, e.getMessage());
        }
    }

    private void nackRequeue(Channel channel, long tag, String limitId, int attempt) {
        try {
            channel.basicNack(tag, false, true);
        } catch (Exception e) {
            // channel already closing: the broker redelivers anyway
            log.debug("limitId={} attempt={} nack failed: {}", limitId, attempt, e.getMessage());
        }
    }

    private String limitIdFromQueue(String queue) {
        String prefix = props.getQueue().getQueuePrefix();
        return queue != null && queue.startsWith(prefix) ? queue.substring(prefix.length()) : null;
    }
}
