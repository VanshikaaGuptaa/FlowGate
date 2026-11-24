package com.UserRateLimiter.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import io.jsonwebtoken.JwtException;

class JwtUtilTest {

    private static final String SECRET = "0123456789abcdef0123456789abcdef-secret";

    @Test
    void failsFastWhenSecretMissingOrShort() {
        assertThrows(IllegalStateException.class, () -> new JwtUtil("", 1000));
        assertThrows(IllegalStateException.class, () -> new JwtUtil(null, 1000));
        assertThrows(IllegalStateException.class, () -> new JwtUtil("too-short", 1000));
    }

    @Test
    void roundTripsSubject() {
        JwtUtil jwt = new JwtUtil(SECRET, 60_000);
        assertEquals("a@b.com", jwt.extractEmail(jwt.generateToken("a@b.com")));
    }

    @Test
    void rejectsTamperedExpiredAndGarbageTokens() {
        JwtUtil jwt = new JwtUtil(SECRET, 60_000);
        String token = jwt.generateToken("a@b.com");
        assertThrows(JwtException.class, () -> jwt.extractEmail(token + "x"));
        assertThrows(JwtException.class, () -> new JwtUtil(SECRET, -1000).extractEmail(
                new JwtUtil(SECRET, -1000).generateToken("a@b.com")));
        assertThrows(JwtException.class, () -> jwt.extractEmail("abc.def.ghi"));
        assertThrows(JwtException.class, () -> new JwtUtil(SECRET + "other", 60_000).extractEmail(token));
    }
}
