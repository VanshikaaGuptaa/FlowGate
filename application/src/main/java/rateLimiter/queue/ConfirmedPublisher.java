package rateLimiter.queue;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/** Publishes and blocks until the broker confirms (publisher confirms + mandatory returns). */
@Component
public class ConfirmedPublisher {

    private final RabbitTemplate template;

    public ConfirmedPublisher(RabbitTemplate template) {
        this.template = template;
    }

    /**
     * @throws PublishFailedException on nack, timeout, an unroutable message or an I/O error
     */
    public void send(String exchange, String routingKey, Message message, long timeoutMs) {
        CorrelationData correlation = new CorrelationData();
        try {
            template.send(exchange, routingKey, message, correlation);
            CorrelationData.Confirm confirm = correlation.getFuture().get(timeoutMs, TimeUnit.MILLISECONDS);
            if (!confirm.isAck()) {
                throw new PublishFailedException("broker nacked: " + confirm.getReason());
            }
            if (correlation.getReturned() != null) {
                throw new PublishFailedException("unroutable: "
                        + correlation.getReturned().getReplyText());
            }
        } catch (TimeoutException e) {
            throw new PublishFailedException("no broker confirm within " + timeoutMs + " ms", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PublishFailedException("interrupted while waiting for broker confirm", e);
        } catch (ExecutionException e) {
            throw new PublishFailedException("confirm failed", e.getCause());
        } catch (RuntimeException e) {
            if (e instanceof PublishFailedException) throw e;
            throw new PublishFailedException("publish failed: " + e.getMessage(), e);
        }
    }
}
