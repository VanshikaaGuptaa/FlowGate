package rateLimiter.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import rateLimiter.config.FlowgateProperties;
import rateLimiter.consumer.QueueConsumerManager;
import rateLimiter.dto.ThrottleRequest;
import rateLimiter.queue.ConfirmedPublisher;
import rateLimiter.queue.MessageCodec;
import rateLimiter.queue.PublishFailedException;
import rateLimiter.queue.QueueManager;

/** Puts a request on its limit's queue and returns only once the broker has confirmed it. */
@Component
public class ThrottlePublisher {

    private static final Logger log = LoggerFactory.getLogger(ThrottlePublisher.class);

    private final ConfirmedPublisher confirmed;
    private final QueueManager queues;
    private final QueueConsumerManager consumers;
    private final MessageCodec codec;
    private final FlowgateProperties props;

    public ThrottlePublisher(ConfirmedPublisher confirmed, QueueManager queues, QueueConsumerManager consumers,
            MessageCodec codec, FlowgateProperties props) {
        this.confirmed = confirmed;
        this.queues = queues;
        this.consumers = consumers;
        this.codec = codec;
        this.props = props;
    }

    /** @throws PublishFailedException if the broker did not confirm in time */
    public void publish(ThrottleRequest request) {
        String limitId = request.getLimitId();
        try {
            queues.ensureQueue(limitId);
            confirmed.send(props.getQueue().getExchange(), limitId, codec.toMessage(request),
                    props.getQueue().getConfirmTimeoutMs());
        } catch (PublishFailedException e) {
            queues.invalidate(limitId); // maybe the queue vanished; declare again next time
            throw e;
        } catch (RuntimeException e) {
            queues.invalidate(limitId);
            throw new PublishFailedException("could not queue: " + e.getMessage(), e);
        }
        // Start consuming right away on this instance instead of waiting for the next scan.
        consumers.ensureConsuming(limitId);
        log.debug("limitId={} attempt=0 queued {} {}", limitId, request.getMethod(), request.getPath());
    }
}
