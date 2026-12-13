package rateLimiter.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed view of the {@code flowgate.*} settings that drive queueing, retries and the circuit
 * breaker. Every number has the default from the design; override in application.yml or env.
 * ({@code global-rps}, {@code default-target-url} and {@code forward.*} are read where used.)
 */
@ConfigurationProperties(prefix = "flowgate")
public class FlowgateProperties {

    private final Queue queue = new Queue();
    private final Wait wait = new Wait();
    private final Retry retry = new Retry();
    private final Circuit circuit = new Circuit();

    public Queue getQueue() { return queue; }
    public Wait getWait() { return wait; }
    public Retry getRetry() { return retry; }
    public Circuit getCircuit() { return circuit; }

    public static class Queue {
        private String exchange = "flowgate.exchange";
        private String queuePrefix = "flowgate.q.";
        private String deadLetterQueue = "flowgate.dlq";
        /** How long POST /proxy waits for the broker to confirm a publish. */
        private long confirmTimeoutMs = 5000;
        /** How often api_key:* is scanned for new / removed limits. */
        private long discoveryIntervalMs = 10_000;
        /**
         * RabbitMQ closes a channel whose message stays unacked longer than its consumer timeout
         * (default 30 min). Retrying in place holds a message unacked, so queues are declared with
         * this larger timeout (x-consumer-timeout) and max retry age is clamped below it.
         */
        private long consumerTimeoutMs = 2 * 60 * 60 * 1000L;
        /** Quorum queues drop a message after this many redeliveries; keep it high. */
        private int deliveryLimit = 1000;

        public String getExchange() { return exchange; }
        public void setExchange(String exchange) { this.exchange = exchange; }
        public String getQueuePrefix() { return queuePrefix; }
        public void setQueuePrefix(String queuePrefix) { this.queuePrefix = queuePrefix; }
        public String getDeadLetterQueue() { return deadLetterQueue; }
        public void setDeadLetterQueue(String deadLetterQueue) { this.deadLetterQueue = deadLetterQueue; }
        public long getConfirmTimeoutMs() { return confirmTimeoutMs; }
        public void setConfirmTimeoutMs(long confirmTimeoutMs) { this.confirmTimeoutMs = confirmTimeoutMs; }
        public long getDiscoveryIntervalMs() { return discoveryIntervalMs; }
        public void setDiscoveryIntervalMs(long discoveryIntervalMs) { this.discoveryIntervalMs = discoveryIntervalMs; }
        public long getConsumerTimeoutMs() { return consumerTimeoutMs; }
        public void setConsumerTimeoutMs(long consumerTimeoutMs) { this.consumerTimeoutMs = consumerTimeoutMs; }
        public int getDeliveryLimit() { return deliveryLimit; }
        public void setDeliveryLimit(int deliveryLimit) { this.deliveryLimit = deliveryLimit; }
    }

    /** Clamp for "sleep until the next token" waits. */
    public static class Wait {
        private long minMs = 10;
        private long maxMs = 1000;

        public long getMinMs() { return minMs; }
        public void setMinMs(long minMs) { this.minMs = minMs; }
        public long getMaxMs() { return maxMs; }
        public void setMaxMs(long maxMs) { this.maxMs = maxMs; }
    }

    public static class Retry {
        private long baseBackoffMs = 1000;
        private long maxBackoffMs = 60_000;
        /** Used when api_key:&lt;key&gt; has no maxRetryAgeSeconds. */
        private long maxAgeSeconds = 3600;
        /** Random 0..N ms added on top of a Retry-After wait. */
        private long retryAfterJitterMs = 1000;

        public long getBaseBackoffMs() { return baseBackoffMs; }
        public void setBaseBackoffMs(long baseBackoffMs) { this.baseBackoffMs = baseBackoffMs; }
        public long getMaxBackoffMs() { return maxBackoffMs; }
        public void setMaxBackoffMs(long maxBackoffMs) { this.maxBackoffMs = maxBackoffMs; }
        public long getMaxAgeSeconds() { return maxAgeSeconds; }
        public void setMaxAgeSeconds(long maxAgeSeconds) { this.maxAgeSeconds = maxAgeSeconds; }
        public long getRetryAfterJitterMs() { return retryAfterJitterMs; }
        public void setRetryAfterJitterMs(long retryAfterJitterMs) { this.retryAfterJitterMs = retryAfterJitterMs; }
    }

    public static class Circuit {
        private int failureThreshold = 5;
        private long initialPauseMs = 5000;
        private long maxPauseMs = 300_000;

        public int getFailureThreshold() { return failureThreshold; }
        public void setFailureThreshold(int failureThreshold) { this.failureThreshold = failureThreshold; }
        public long getInitialPauseMs() { return initialPauseMs; }
        public void setInitialPauseMs(long initialPauseMs) { this.initialPauseMs = initialPauseMs; }
        public long getMaxPauseMs() { return maxPauseMs; }
        public void setMaxPauseMs(long maxPauseMs) { this.maxPauseMs = maxPauseMs; }
    }
}
