package rateLimiter.queue;

import java.util.Map;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.stereotype.Component;

import rateLimiter.config.FlowgateProperties;
import rateLimiter.dto.ThrottleRequest;

/**
 * Sends a request that will never be delivered to the durable queue {@code flowgate.dlq}, with
 * headers that say why. Nothing consumes it yet: it is the "failed list" for a future dashboard
 * and replay feature. Blocks until the broker confirms.
 */
@Component
public class DeadLetterService {

    private final ConfirmedPublisher confirmed;
    private final MessageCodec codec;
    private final FlowgateProperties props;

    public DeadLetterService(ConfirmedPublisher confirmed, MessageCodec codec, FlowgateProperties props) {
        this.confirmed = confirmed;
        this.codec = codec;
        this.props = props;
    }

    /**
     * @param lastStatus last HTTP status seen, or null
     * @param lastError  last error text, or null
     * @param lastBody   first 2 KB of the last response body, or null
     * @throws PublishFailedException if the DLQ publish was not confirmed (caller must not ack)
     */
    public void deadLetter(ThrottleRequest r, String limitId, String reason, Integer lastStatus,
            String lastError, String lastBody, long now) {
        Message m = codec.toMessage(r);
        MessageProperties p = m.getMessageProperties();
        p.setHeader("x-api-key", r.getApiKey());
        p.setHeader("x-limit-id", limitId);
        p.setHeader("x-reason", reason);
        p.setHeader("x-attempts", r.getAttempts());
        p.setHeader("x-last-status", lastStatus == null ? "" : String.valueOf(lastStatus));
        p.setHeader("x-last-error", lastError == null ? "" : lastError);
        p.setHeader("x-last-body", lastBody == null ? "" : lastBody);
        p.setHeader("x-enqueued-at", r.getEnqueuedAt() == null ? now : r.getEnqueuedAt());
        p.setHeader("x-failed-at", now);
        // default exchange: routing key = queue name
        confirmed.send("", props.getQueue().getDeadLetterQueue(), m, props.getQueue().getConfirmTimeoutMs());
    }

    /** For messages we could not even parse: keep the raw bytes. */
    public void deadLetterRaw(Message original, String limitId, String reason, String error, long now) {
        MessageProperties p = original.getMessageProperties();
        Map<String, Object> h = Map.of(
                "x-api-key", "", "x-limit-id", limitId == null ? "" : limitId, "x-reason", reason,
                "x-attempts", 0, "x-last-status", "", "x-last-error", error == null ? "" : error,
                "x-enqueued-at", now, "x-failed-at", now);
        Message m = new Message(original.getBody(), new MessageProperties());
        m.getMessageProperties().setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
        m.getMessageProperties().setContentType(p.getContentType());
        h.forEach(m.getMessageProperties()::setHeader);
        confirmed.send("", props.getQueue().getDeadLetterQueue(), m, props.getQueue().getConfirmTimeoutMs());
    }
}
