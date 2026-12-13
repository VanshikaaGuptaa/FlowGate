package com.UserRateLimiter.controller;

import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.UserRateLimiter.service.AuthService;

import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("/auth")
public class AuthController {

    public record EmailRequest(String email) {
    }

    public record VerifyRequest(String email, String otp, String password) {
    }

    public record LoginRequest(String email, String password) {
    }

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /** Step 1 of registration: send an OTP to the provided email. */
    @PostMapping("/register/initiate")
    public ResponseEntity<Map<String, String>> initiateRegistration(@RequestBody EmailRequest req,
            HttpServletRequest http) {
        authService.initiateRegistration(req.email(), clientIp(http));
        return ResponseEntity.ok(Map.of("message", "OTP sent to " + req.email()));
    }

    /** Step 2: verify the OTP and create the account. Returns a JWT. */
    @PostMapping("/register/verify")
    public ResponseEntity<Map<String, String>> completeRegistration(@RequestBody VerifyRequest req) {
        String token = authService.completeRegistration(req.email(), req.otp(), req.password());
        return ResponseEntity.ok(Map.of("token", token));
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, String>> login(@RequestBody LoginRequest req) {
        return ResponseEntity.ok(Map.of("token", authService.login(req.email(), req.password())));
    }

    /** The backend is only reachable through nginx, which sets X-Real-IP. */
    private static String clientIp(HttpServletRequest http) {
        String realIp = http.getHeader("X-Real-IP");
        return realIp != null && !realIp.isBlank() ? realIp.trim() : http.getRemoteAddr();
    }
}
