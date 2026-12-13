package com.UserRateLimiter.entity;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;

@Entity
public class ApiDefinition {

    @Id
    @GeneratedValue
    private Long id;

    private String name;
    private String apiKey;
    private String targetUrl;
    private double capacity;
    private double refillRate;

    /**
     * The route this key belongs to; it owns target URL and rate limit. The target/capacity/refill
     * columns above are legacy: kept only so old rows and old gateways keep working.
     */
    @ManyToOne
    private Route route;

    /** Optional override of the route's per-key queue cap. */
    private Integer queueCap;

    @ManyToOne
    private User user;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getTargetUrl() {
        return targetUrl;
    }

    public void setTargetUrl(String targetUrl) {
        this.targetUrl = targetUrl;
    }

    public double getCapacity() {
        return capacity;
    }

    public void setCapacity(double capacity) {
        this.capacity = capacity;
    }

    public double getRefillRate() {
        return refillRate;
    }

    public void setRefillRate(double refillRate) {
        this.refillRate = refillRate;
    }

    public Route getRoute() {
        return route;
    }

    public void setRoute(Route route) {
        this.route = route;
    }

    public Integer getQueueCap() {
        return queueCap;
    }

    public void setQueueCap(Integer queueCap) {
        this.queueCap = queueCap;
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        this.user = user;
    }
}
