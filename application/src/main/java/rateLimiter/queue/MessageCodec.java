package rateLimiter.queue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import rateLimiter.dto.ThrottleRequest;

/**
 * Reads and writes {@link ThrottleRequest} as plain JSON. Done by hand (no Spring converter
 * and no type headers) so messages written by the old gateway still parse.
 */
@Component
public class MessageCodec {

    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** Always persistent. */
    public Message toMessage(ThrottleRequest r) {
        try {
            return MessageBuilder.withBody(mapper.writeValueAsBytes(r))
                    .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                    .setContentEncoding(StandardCharsets.UTF_8.name())
                    .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                    .build();
        } catch (IOException e) {
            throw new IllegalStateException("cannot serialise request", e);
        }
    }

    public ThrottleRequest fromMessage(Message m) throws IOException {
        ThrottleRequest r = mapper.readValue(m.getBody(), ThrottleRequest.class);
        if (r == null || r.getApiKey() == null) {
            throw new IOException("message has no apiKey");
        }
        return r;
    }
}
