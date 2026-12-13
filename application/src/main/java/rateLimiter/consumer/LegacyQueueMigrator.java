package rateLimiter.consumer;

import java.time.Clock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.listener.DirectMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.rabbitmq.client.Channel;

import rateLimiter.config.FlowgateProperties;
import rateLimiter.config.RabbitConfig;
import rateLimiter.dto.ThrottleRequest;
import rateLimiter.queue.DeadLetterService;
import rateLimiter.queue.KeyConfig;
import rateLimiter.queue.KeyConfigRepository;
import rateLimiter.queue.MessageCodec;
import rateLimiter.queue.PublishFailedException;
import rateLimiter.service.ThrottlePublisher;

/**
 * TODO: remove once no gateway publishes to (or has messages left in) the old shared queue
 * {@code throttle.queue.v2}.
 *
 * <p>Drains the old queue: each message is republished to its per-limit queue (waiting for the
 * broker confirm) and only then acked. Messages whose API key no longer exists go straight to
 * the dead-letter queue.
 */
@Configuration
public class LegacyQueueMigrator {

    private static final Logger log = LoggerFactory.getLogger(LegacyQueueMigrator.class);

    @Bean
    public DirectMessageListenerContainer legacyQueueContainer(CachingConnectionFactory cf, KeyConfigRepository keys,
            ThrottlePublisher publisher, DeadLetterService deadLetters, MessageCodec codec, Clock clock,
            FlowgateProperties props) {
        DirectMessageListenerContainer c = new DirectMessageListenerContainer(cf);
        c.setQueueNames(RabbitConfig.LEGACY_QUEUE);
        c.setConsumersPerQueue(1);
        c.setPrefetchCount(10);
        c.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        c.setMissingQueuesFatal(false);
        c.setMessageListener((ChannelAwareMessageListener) (Message m, Channel ch) -> {
            long tag = m.getMessageProperties().getDeliveryTag();
            try {
                ThrottleRequest r = codec.fromMessage(m);
                KeyConfig cfg = keys.find(r.getApiKey());
                String limitId = cfg != null ? cfg.limitId() : r.getApiKey();
                r.setLimitId(limitId);
                if (r.getEnqueuedAt() == null) {
                    r.setEnqueuedAt(clock.millis()); // first time we see it
                }
                if (cfg == null) {
                    deadLetters.deadLetter(r, limitId, "API_KEY_DELETED", null, "api key no longer exists",
                            null, clock.millis());
                } else {
                    publisher.publish(r);
                }
                ch.basicAck(tag, false);
                log.info("limitId={} attempt=0 migrated message from legacy queue", limitId);
            } catch (PublishFailedException e) {
                log.warn("legacy migration: broker did not confirm, will retry: {}", e.getMessage());
                pause();
                ch.basicNack(tag, false, true);
            } catch (java.io.IOException e) {
                log.error("legacy migration: unparseable message, dead-lettering raw: {}", e.getMessage());
                deadLetters.deadLetterRaw(m, null, "UNPARSEABLE", e.getMessage(), clock.millis());
                ch.basicAck(tag, false);
            }
        });
        return c;
    }

    private static void pause() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
