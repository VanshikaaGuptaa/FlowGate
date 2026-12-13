package com.example.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import com.example.demo.controller.FailureSimulationController;

class FailureSimulationControllerTest {

    @Test
    void flakyFailsTheFirstNCallsThenSucceeds() {
        var c = new FailureSimulationController();
        assertEquals(503, c.flaky(2, "t").getStatusCode().value());
        assertEquals(503, c.flaky(2, "t").getStatusCode().value());
        assertEquals(200, c.flaky(2, "t").getStatusCode().value());
        assertEquals(200, c.flaky(2, "t").getStatusCode().value());
    }

    @Test
    void flakyCountersAreIndependentPerId() {
        var c = new FailureSimulationController();
        assertEquals(503, c.flaky(1, "a").getStatusCode().value());
        assertEquals(503, c.flaky(1, "b").getStatusCode().value());
        assertEquals(200, c.flaky(1, "a").getStatusCode().value());
    }

    @Test
    void rateLimitedAlwaysAnswers429WithRetryAfter() {
        var c = new FailureSimulationController();
        var r = c.rateLimited(7, -1, "t");
        assertEquals(429, r.getStatusCode().value());
        assertEquals("7", r.getHeaders().getFirst("Retry-After"));
        assertEquals(429, c.rateLimited(7, -1, "t").getStatusCode().value());
    }

    @Test
    void rateLimitedCanBeLimitedToNCalls() {
        var c = new FailureSimulationController();
        assertEquals(429, c.rateLimited(1, 1, "t").getStatusCode().value());
        var ok = c.rateLimited(1, 1, "t");
        assertEquals(200, ok.getStatusCode().value());
        assertNull(ok.getHeaders().getFirst("Retry-After"));
    }
}
