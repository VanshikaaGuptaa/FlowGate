package rateLimiter.consumer;

import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import rateLimiter.config.RabbitConfig;
import rateLimiter.dto.ThrottleRequest;
import rateLimiter.service.RateLimiterService;

@Component
public class ThrottleConsumer {

    private static final Logger log = LoggerFactory.getLogger(ThrottleConsumer.class);

    private final WebClient webClient;
    private final RateLimiterService rateLimiter;
    private final RedisTemplate<String, Object> redis;

    public ThrottleConsumer(WebClient webClient, RateLimiterService rateLimiter, RedisTemplate<String, Object> redis) {
        this.webClient = webClient;
        this.rateLimiter = rateLimiter;
        this.redis = redis;
    }

    @RabbitListener(queues = RabbitConfig.QUEUE)
    public void consume(ThrottleRequest msg) {
        try {
            String apiKey = msg.getApiKey();
            Map<Object, Object> config = redis.opsForHash().entries("api_key:" + apiKey);
            if (config.isEmpty() || config.get("capacity") == null || config.get("refillRate") == null) {
                log.error("No usable config for API key {}; dropping message", apiKey);
                return;
            }
            double capacity = Double.parseDouble(config.get("capacity").toString());
            double refillRate = Double.parseDouble(config.get("refillRate").toString());

            while (!rateLimiter.isAllowed(apiKey, capacity, refillRate)) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }

            try {
                String outgoingKey = "metrics:outgoing:" + apiKey + ":" + (System.currentTimeMillis() / 1000);
                redis.opsForValue().increment(outgoingKey);
                redis.expire(outgoingKey, Duration.ofSeconds(15));
                redis.opsForValue().decrement("queue_depth:" + apiKey);
            } catch (Exception e) {
                log.warn("Failed to update consumer metrics in Redis: {}", e.getMessage());
            }

            String url = msg.getTargetUrl() + msg.getPath();
            var spec = webClient.method(HttpMethod.valueOf(msg.getMethod())).uri(url);
            byte[] body = msg.getBody();
            var request = (body != null && body.length > 0)
                    ? spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                    : spec;
            var response = request.retrieve().toBodilessEntity().block();
            log.info("Forwarded {} {} -> {}", msg.getMethod(), url,
                    response == null ? "no response" : response.getStatusCode().value());
        } catch (Exception e) {
            log.error("Error processing message: {}", e.getMessage(), e);
        }
    }
}
