package com.UserRateLimiter.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;

/**
 * A route: one upstream (target URL) with ONE shared rate limit. Every API key created under
 * a route shares the route's queue, token bucket and retry/pause state in the gateway.
 */
@Entity
public class Route {

    @Id
    @GeneratedValue
    private Long id;

    /** Public id; also the gateway's "limit id" (queue flowgate.q.&lt;publicId&gt;). */
    @Column(unique = true, nullable = false)
    private String publicId;

    private String name;
    private String targetUrl;
    private double capacity;
    private double refillRate;

    /** How many requests of ONE key may wait in the route's queue at once. */
    private int maxQueuedPerKey = 1000;

    /** Give up on a failing request after this long; null = gateway default. */
    private Long maxRetryAgeSeconds;

    @ManyToOne
    private User user;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getPublicId() { return publicId; }
    public void setPublicId(String publicId) { this.publicId = publicId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getTargetUrl() { return targetUrl; }
    public void setTargetUrl(String targetUrl) { this.targetUrl = targetUrl; }
    public double getCapacity() { return capacity; }
    public void setCapacity(double capacity) { this.capacity = capacity; }
    public double getRefillRate() { return refillRate; }
    public void setRefillRate(double refillRate) { this.refillRate = refillRate; }
    public int getMaxQueuedPerKey() { return maxQueuedPerKey; }
    public void setMaxQueuedPerKey(int maxQueuedPerKey) { this.maxQueuedPerKey = maxQueuedPerKey; }
    public Long getMaxRetryAgeSeconds() { return maxRetryAgeSeconds; }
    public void setMaxRetryAgeSeconds(Long maxRetryAgeSeconds) { this.maxRetryAgeSeconds = maxRetryAgeSeconds; }
    public User getUser() { return user; }
    public void setUser(User user) { this.user = user; }
}
