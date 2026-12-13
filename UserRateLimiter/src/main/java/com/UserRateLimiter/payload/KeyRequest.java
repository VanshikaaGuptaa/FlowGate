package com.UserRateLimiter.payload;

/** Body of POST /routes/{id}/keys. */
public class KeyRequest {

    private String name;
    /** Optional: overrides the route's per-key queue cap for this key. */
    private Integer queueCap;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Integer getQueueCap() { return queueCap; }
    public void setQueueCap(Integer queueCap) { this.queueCap = queueCap; }
}
