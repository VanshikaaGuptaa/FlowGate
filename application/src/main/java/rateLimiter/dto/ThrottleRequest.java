package rateLimiter.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * One queued request. Serialised as JSON into RabbitMQ.
 *
 * {@code limitId}, {@code enqueuedAt} and {@code attempts} are new; messages written by older
 * gateways simply lack them (limitId then falls back to the API key, enqueuedAt to "now").
 * {@code attempts} counts attempts made during the current consumption: retries happen in place,
 * so it starts again at 0 if a message is redelivered after a restart. {@code enqueuedAt} survives.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class ThrottleRequest {
    private String apiKey;
    private String limitId;
    private String method;
    private String targetUrl;
    private String path;
    private byte[] body;
    private Long enqueuedAt;
    private int attempts;
    private String requestId;

    public ThrottleRequest() {
    }

    public ThrottleRequest(String apiKey, String limitId, String method, String targetUrl, String path,
            byte[] body, Long enqueuedAt) {
        this.apiKey = apiKey;
        this.limitId = limitId;
        this.method = method;
        this.targetUrl = targetUrl;
        this.path = path;
        this.body = body;
        this.enqueuedAt = enqueuedAt;
    }

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getLimitId() { return limitId; }
    public void setLimitId(String limitId) { this.limitId = limitId; }
    public String getMethod() { return method; }
    public void setMethod(String method) { this.method = method; }
    public String getTargetUrl() { return targetUrl; }
    public void setTargetUrl(String targetUrl) { this.targetUrl = targetUrl; }
    public String getPath() { return path; }
    public void setPath(String path) { this.path = path; }
    public byte[] getBody() { return body; }
    public void setBody(byte[] body) { this.body = body; }
    public Long getEnqueuedAt() { return enqueuedAt; }
    public void setEnqueuedAt(Long enqueuedAt) { this.enqueuedAt = enqueuedAt; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }
}
