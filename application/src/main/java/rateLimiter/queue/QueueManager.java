package rateLimiter.queue;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Binding.DestinationType;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.stereotype.Component;

import rateLimiter.config.FlowgateProperties;

/**
 * Declares, inspects and deletes the per-limit queues {@code flowgate.q.<limitId>}.
 * A queue is a durable quorum queue with single-active-consumer, bound to the direct exchange
 * with routing key = limitId. Declarations are cached so the hot path costs nothing.
 */
@Component
public class QueueManager {

    private static final Logger log = LoggerFactory.getLogger(QueueManager.class);

    private final RabbitAdmin admin;
    private final FlowgateProperties props;
    private final Set<String> declared = ConcurrentHashMap.newKeySet();

    public QueueManager(RabbitAdmin admin, FlowgateProperties props) {
        this.admin = admin;
        this.props = props;
    }

    public String queueName(String limitId) {
        return props.getQueue().getQueuePrefix() + limitId;
    }

    /** @return true if this call declared it (false: already cached as declared) */
    public boolean ensureQueue(String limitId) {
        if (declared.contains(limitId)) {
            return false;
        }
        String name = queueName(limitId);
        Queue queue = QueueBuilder.durable(name)
                .quorum()
                .singleActiveConsumer()
                .deliveryLimit(props.getQueue().getDeliveryLimit())
                .withArgument("x-consumer-timeout", props.getQueue().getConsumerTimeoutMs())
                .build();
        admin.declareQueue(queue);
        admin.declareBinding(new Binding(name, DestinationType.QUEUE, props.getQueue().getExchange(),
                limitId, null));
        declared.add(limitId);
        log.info("limitId={} declared queue {}", limitId, name);
        return true;
    }

    /** Forget the cached declaration so the next publish re-declares (after a 404 / unroutable). */
    public void invalidate(String limitId) {
        declared.remove(limitId);
    }

    /** @return null if the queue does not exist. messageCount counts READY messages only. */
    public QueueInformation info(String limitId) {
        return admin.getQueueInfo(queueName(limitId));
    }

    /**
     * Deletes the queue. The caller has already checked that it is empty: quorum queues do not
     * support the broker-side "if-empty" condition.
     */
    public void delete(String limitId) {
        admin.deleteQueue(queueName(limitId));
        declared.remove(limitId);
        log.info("limitId={} deleted queue {}", limitId, queueName(limitId));
    }
}
