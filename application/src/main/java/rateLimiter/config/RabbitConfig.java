package rateLimiter.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory.ConfirmType;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Broker wiring. The connection factory is built by hand (instead of by Spring Boot) because
 * we need three things Boot does not expose together: publisher confirms + returns, and our
 * own unbounded consumer thread pool.
 *
 * <p>Why the pool: with one consumer per queue, each message handler can block for a long time
 * (waiting for a token, a backoff, or a circuit pause). The RabbitMQ client runs each channel's
 * handler on a pool thread, so the pool must have a free thread for every queue; a bounded pool
 * would let one blocked queue starve another.
 */
@Configuration
public class RabbitConfig {

    private static final Logger log = LoggerFactory.getLogger(RabbitConfig.class);

    /** Pre-per-limit shared queue; still drained by LegacyQueueMigrator. */
    public static final String LEGACY_EXCHANGE = "throttle.exchange";
    public static final String LEGACY_QUEUE = "throttle.queue.v2";
    public static final String LEGACY_ROUTING_KEY = "throttle.key.v2";

    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService rabbitConsumerExecutor() {
        AtomicInteger n = new AtomicInteger();
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "flowgate-consumer-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        return Executors.newCachedThreadPool(tf);
    }

    @Bean
    public CachingConnectionFactory connectionFactory(
            @Value("${spring.rabbitmq.host:localhost}") String host,
            @Value("${spring.rabbitmq.port:5672}") int port,
            @Value("${spring.rabbitmq.username:guest}") String username,
            @Value("${spring.rabbitmq.password:guest}") String password,
            ExecutorService rabbitConsumerExecutor) {
        CachingConnectionFactory cf = new CachingConnectionFactory(host, port);
        cf.setUsername(username);
        cf.setPassword(password);
        cf.setPublisherConfirmType(ConfirmType.CORRELATED);
        cf.setPublisherReturns(true);
        cf.setExecutor(rabbitConsumerExecutor);
        return cf;
    }

    @Bean
    public RabbitTemplate rabbitTemplate(CachingConnectionFactory connectionFactory) {
        RabbitTemplate t = new RabbitTemplate(connectionFactory);
        t.setMandatory(true);
        // The returned message is also stored on the CorrelationData, which ConfirmedPublisher reads.
        t.setReturnsCallback(r -> log.warn("unroutable message returned: exchange={} key={} reason={}",
                r.getExchange(), r.getRoutingKey(), r.getReplyText()));
        return t;
    }

    @Bean
    public RabbitAdmin rabbitAdmin(CachingConnectionFactory connectionFactory) {
        return new RabbitAdmin(connectionFactory);
    }

    @Bean
    public DirectExchange flowgateExchange(FlowgateProperties props) {
        return new DirectExchange(props.getQueue().getExchange(), true, false);
    }

    /** The single dead-letter queue. Durable quorum; nothing consumes it yet. */
    @Bean
    public Queue deadLetterQueue(FlowgateProperties props) {
        return QueueBuilder.durable(props.getQueue().getDeadLetterQueue()).quorum().build();
    }

    // ---- legacy shared queue (declared exactly as before so the broker accepts it) ----

    @Bean
    public DirectExchange legacyExchange() {
        return new DirectExchange(LEGACY_EXCHANGE);
    }

    @Bean
    public Queue legacyQueue() {
        return QueueBuilder.durable(LEGACY_QUEUE).build();
    }

    @Bean
    public Binding legacyBinding() {
        return BindingBuilder.bind(legacyQueue()).to(legacyExchange()).with(LEGACY_ROUTING_KEY);
    }
}
