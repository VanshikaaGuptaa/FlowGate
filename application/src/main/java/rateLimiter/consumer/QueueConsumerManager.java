package rateLimiter.consumer;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.listener.DirectMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.stereotype.Component;

import rateLimiter.config.FlowgateProperties;
import rateLimiter.queue.KeyConfig;
import rateLimiter.queue.KeyConfigRepository;
import rateLimiter.queue.QueueManager;
import rateLimiter.queue.QueueMetrics;
import rateLimiter.retry.CircuitStore;

/**
 * Keeps one consumer on every limit's queue.
 *
 * <ul>
 *   <li>One {@link DirectMessageListenerContainer} with one consumer per queue, prefetch 1,
 *       manual acks. Queues are added and removed at runtime.</li>
 *   <li>Every {@code discovery-interval-ms} it SCANs {@code api_key:*} (never KEYS) so keys
 *       created through the management service or by another gateway are picked up.</li>
 *   <li>When an api_key hash is gone, the queue is empty and nothing is in flight, the consumer
 *       and the queue are removed. A queue that still has messages is never deleted.</li>
 * </ul>
 */
@Component
public class QueueConsumerManager implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(QueueConsumerManager.class);

    private final RedisTemplate<String, Object> redis;
    private final KeyConfigRepository keys;
    private final QueueManager queues;
    private final CircuitStore circuitStore;
    private final QueueMetrics metrics;
    private final ThrottleConsumer handler;
    private final ShutdownFlag shutdown;
    private final FlowgateProperties props;
    private final DirectMessageListenerContainer container;

    private final Set<String> consuming = ConcurrentHashMap.newKeySet();
    /** limitId -> number of consecutive sweeps in which no api_key pointed at it. */
    private final Map<String, Integer> goneSweeps = new HashMap<>();
    /** limitId -> consecutive sweeps in which its queue was empty with nothing in flight. */
    private final Map<String, Integer> emptySweeps = new HashMap<>();
    /** Consumer already removed but the queue delete failed: retried on later sweeps. */
    private final Set<String> pendingDeletes = new java.util.HashSet<>();
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    public QueueConsumerManager(RedisTemplate<String, Object> redis, KeyConfigRepository keys, QueueManager queues,
            CircuitStore circuitStore, QueueMetrics metrics, ThrottleConsumer handler, ShutdownFlag shutdown, FlowgateProperties props,
            CachingConnectionFactory connectionFactory) {
        this.redis = redis;
        this.keys = keys;
        this.queues = queues;
        this.circuitStore = circuitStore;
        this.metrics = metrics;
        this.handler = handler;
        this.shutdown = shutdown;
        this.props = props;

        container = new DirectMessageListenerContainer(connectionFactory);
        container.setBeanName("flowgate-consumers");
        container.setConsumersPerQueue(1);
        container.setPrefetchCount(1);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setMissingQueuesFatal(false);
        container.setMessageListener((ChannelAwareMessageListener) handler::onMessage);
        container.setShutdownTimeout(2000);
        container.setAutoStartup(false); // we start it ourselves once there is something to consume
    }

    // ---- lifecycle ----

    @Override
    public void start() {
        shutdown.reset();
        container.afterPropertiesSet();
        running = true;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "flowgate-discovery");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::discoverSafely, 0, props.getQueue().getDiscoveryIntervalMs(),
                TimeUnit.MILLISECONDS);
    }

    @Override
    public void stop() {
        running = false;
        shutdown.stop(); // wake blocked workers: they leave their message unacked
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        container.stop();
        container.destroy();
        log.info("consumers stopped");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 10; // start last, stop first
    }

    // ---- consuming ----

    /** Called right after a publish so the first message of a new limit does not wait for the next scan. */
    public void ensureConsuming(String limitId) {
        if (!running || consuming.contains(limitId)) {
            return;
        }
        try {
            addConsumer(limitId);
        } catch (Exception e) {
            log.warn("limitId={} could not start consumer now, discovery will retry: {}", limitId, e.getMessage());
        }
    }

    private synchronized void addConsumer(String limitId) {
        if (consuming.contains(limitId)) {
            return;
        }
        queues.ensureQueue(limitId);
        container.addQueueNames(queues.queueName(limitId));
        consuming.add(limitId);
        goneSweeps.remove(limitId);
        if (!container.isRunning()) {
            container.start();
        }
        log.info("limitId={} consumer added", limitId);
    }

    private synchronized void removeConsumer(String limitId) {
        container.removeQueueNames(queues.queueName(limitId));
        consuming.remove(limitId);
        goneSweeps.remove(limitId);
        log.info("limitId={} consumer removed", limitId);
    }

    // ---- discovery ----

    private void discoverSafely() {
        try {
            discover();
        } catch (Exception e) {
            log.warn("queue discovery failed (will retry): {}", e.toString());
        }
    }

    /** Package-private so tests can run a sweep on demand. */
    void discover() {
        Map<String, java.util.List<String>> keysByLimit = new HashMap<>();
        Set<String> live = new java.util.HashSet<>();
        ScanOptions options = ScanOptions.scanOptions().match("api_key:*").count(200).build();
        try (Cursor<String> cursor = redis.scan(options)) {
            while (cursor.hasNext()) {
                String redisKey = cursor.next();
                String apiKey = redisKey.substring("api_key:".length());
                KeyConfig cfg = keys.find(apiKey);
                if (cfg != null) {
                    live.add(cfg.limitId());
                    keysByLimit.computeIfAbsent(cfg.limitId(), k -> new java.util.ArrayList<>()).add(apiKey);
                }
            }
        }
        for (String limitId : live) {
            if (!consuming.contains(limitId)) {
                try {
                    addConsumer(limitId);
                } catch (Exception e) {
                    log.warn("limitId={} could not add consumer: {}", limitId, e.getMessage());
                }
            }
        }
        for (String limitId : Set.copyOf(pendingDeletes)) {
            if (live.contains(limitId)) {
                pendingDeletes.remove(limitId); // key came back: keep the queue
            } else {
                deleteQueue(limitId);
            }
        }
        for (String limitId : Set.copyOf(consuming)) {
            if (live.contains(limitId)) {
                goneSweeps.remove(limitId);
                reconcileDepths(limitId, keysByLimit.getOrDefault(limitId, java.util.List.of()));
            } else {
                considerRemoval(limitId);
            }
        }
    }

    /**
     * Self-heal: when a queue has been empty, with nothing in flight, on two sweeps in a row, its
     * depth counters must be 0. A crash between an ack and the counter update could otherwise leave
     * a key permanently at its queue cap.
     */
    private void reconcileDepths(String limitId, java.util.List<String> apiKeys) {
        try {
            QueueInformation info = queues.info(limitId);
            boolean inflight = Boolean.TRUE.equals(redis.hasKey(ThrottleConsumer.inflightKey(limitId)));
            if (info == null || info.getMessageCount() != 0 || inflight) {
                emptySweeps.remove(limitId);
                return;
            }
            if (emptySweeps.merge(limitId, 1, Integer::sum) >= 2) {
                metrics.resetDepths(apiKeys, limitId);
            }
        } catch (Exception e) {
            log.debug("limitId={} depth reconcile skipped: {}", limitId, e.getMessage());
        }
    }

    /**
     * The key behind this limit is gone. Remove consumer and queue only when it is safe: the
     * queue was empty and nothing was in flight on two sweeps in a row.
     */
    private void considerRemoval(String limitId) {
        try {
            QueueInformation info = queues.info(limitId);
            boolean missing = info == null;
            boolean empty = missing || info.getMessageCount() == 0;
            boolean inflight = Boolean.TRUE.equals(redis.hasKey(ThrottleConsumer.inflightKey(limitId)));
            if (!empty || inflight) {
                goneSweeps.remove(limitId); // messages left: keep the consumer, it dead-letters them
                return;
            }
            int sweeps = goneSweeps.merge(limitId, 1, Integer::sum);
            if (sweeps < 2) {
                return;
            }
            removeConsumer(limitId);
            if (!missing) {
                deleteQueue(limitId);
            }
            circuitStore.delete(limitId);
        } catch (Exception e) {
            log.warn("limitId={} cleanup failed (will retry): {}", limitId, e.toString());
        }
    }

    private void deleteQueue(String limitId) {
        try {
            QueueInformation info = queues.info(limitId);
            if (info != null && info.getMessageCount() > 0) {
                pendingDeletes.remove(limitId); // got messages after all: never delete those
                return;
            }
            if (info != null) {
                queues.delete(limitId);
            }
            pendingDeletes.remove(limitId);
        } catch (Exception e) {
            pendingDeletes.add(limitId);
            log.warn("limitId={} could not delete queue (will retry): {}", limitId, e.toString());
        }
    }

    /** For tests and diagnostics. */
    public Set<String> consumingLimits() {
        return Set.copyOf(consuming);
    }
}
