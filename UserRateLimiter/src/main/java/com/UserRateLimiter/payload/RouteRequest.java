package com.UserRateLimiter.payload;

/** Body of POST /routes and PUT /routes/{id}. */
public class RouteRequest {

    private String name;
    private String targetUrl;
    private double capacity;
    private double refillRate;
    private Integer maxQueuedPerKey;
    private Long maxRetryAgeSeconds;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getTargetUrl() { return targetUrl; }
    public void setTargetUrl(String targetUrl) { this.targetUrl = targetUrl; }
    public double getCapacity() { return capacity; }
    public void setCapacity(double capacity) { this.capacity = capacity; }
    public double getRefillRate() { return refillRate; }
    public void setRefillRate(double refillRate) { this.refillRate = refillRate; }
    public Integer getMaxQueuedPerKey() { return maxQueuedPerKey; }
    public void setMaxQueuedPerKey(Integer maxQueuedPerKey) { this.maxQueuedPerKey = maxQueuedPerKey; }
    public Long getMaxRetryAgeSeconds() { return maxRetryAgeSeconds; }
    public void setMaxRetryAgeSeconds(Long maxRetryAgeSeconds) { this.maxRetryAgeSeconds = maxRetryAgeSeconds; }
}
