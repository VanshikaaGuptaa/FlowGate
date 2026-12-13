package rateLimiter.forward;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import reactor.core.publisher.Mono;
import rateLimiter.dto.ThrottleRequest;
import rateLimiter.retry.ResponseClassifier;
import rateLimiter.retry.ResponseClassifier.Classification;

/** Sends one request to the upstream and says what happened. Never throws for HTTP errors. */
@Component
public class UpstreamClient {

    private record Response(int status, String retryAfter, String body) {
    }

    static final int MAX_BODY_BYTES = 2048;

    private final WebClient webClient;
    private final Clock clock;
    /** Safety net on top of the netty timeouts. */
    private final Duration hardTimeout;

    public UpstreamClient(WebClient webClient, Clock clock,
            @Value("${flowgate.forward.connect-timeout-ms:5000}") long connectMs,
            @Value("${flowgate.forward.response-timeout-ms:30000}") long responseMs) {
        this.webClient = webClient;
        this.clock = clock;
        this.hardTimeout = Duration.ofMillis(connectMs + responseMs + 5000);
    }

    /** First {@value #MAX_BODY_BYTES} bytes of a response body, as text. */
    static String head(byte[] b) {
        return new String(b, 0, Math.min(b.length, MAX_BODY_BYTES), java.nio.charset.StandardCharsets.UTF_8);
    }

    public Classification send(ThrottleRequest m) {
        try {
            URI uri = URI.create(m.getTargetUrl() + m.getPath());
            HttpMethod method = HttpMethod.valueOf(m.getMethod());
            var spec = webClient.method(method).uri(uri);
            byte[] body = m.getBody();
            var request = (body != null && body.length > 0)
                    ? spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body)
                    : spec;
            Response r = request
                    .exchangeToMono(resp -> {
                        int status = resp.statusCode().value();
                        String retryAfter = resp.headers().asHttpHeaders().getFirst("Retry-After");
                        if (resp.statusCode().is2xxSuccessful()) {
                            return resp.releaseBody().thenReturn(new Response(status, retryAfter, null));
                        }
                        // keep the start of the answer: it ends up in the dead-letter headers
                        return resp.bodyToMono(byte[].class).defaultIfEmpty(new byte[0])
                                .onErrorReturn(new byte[0])
                                .map(b -> new Response(status, retryAfter, head(b)));
                    })
                    .timeout(hardTimeout, Mono.error(new TimeoutException("no response within " + hardTimeout)))
                    .block();
            return ResponseClassifier.classifyStatus(r.status(), r.retryAfter(), clock).withBody(r.body());
        } catch (Exception e) {
            return ResponseClassifier.classifyException(e);
        }
    }
}
