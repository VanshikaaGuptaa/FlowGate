package rateLimiter.service;

import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import rateLimiter.config.RabbitConfig;
import rateLimiter.dto.ThrottleRequest;

@Component
public class ThrottlePublisher {

    private final RabbitTemplate rabbitTemplate;

    public ThrottlePublisher(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    public void publish(ThrottleRequest payload) {
        rabbitTemplate.convertAndSend(RabbitConfig.EXCHANGE, RabbitConfig.ROUTING_KEY, payload);
    }
}
