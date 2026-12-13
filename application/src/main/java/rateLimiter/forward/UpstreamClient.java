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

    private record Response(int status, String retryAfter) {
    }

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
                    .exchangeToMono(resp -> resp.releaseBody().thenReturn(new Response(
                            resp.statusCode().value(), resp.headers().asHttpHeaders().getFirst("Retry-After"))))
                    .timeout(hardTimeout, Mono.error(new TimeoutException("no response within " + hardTimeout)))
                    .block();
            return ResponseClassifier.classifyStatus(r.status(), r.retryAfter(), clock);
        } catch (Exception e) {
            return ResponseClassifier.classifyException(e);
        }
    }
}
