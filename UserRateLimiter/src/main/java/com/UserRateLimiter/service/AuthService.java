package com.UserRateLimiter.service;

import java.time.Duration;
import java.util.Locale;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.UserRateLimiter.config.JwtUtil;
import com.UserRateLimiter.entity.User;
import com.UserRateLimiter.error.ApiException;
import com.UserRateLimiter.repository.UserRepository;

@Service
public class AuthService {

    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final int MAX_FAILED_LOGINS = 10;
    private static final Duration FAILED_LOGIN_WINDOW = Duration.ofMinutes(15);
    private static final String LOGIN_FAIL_PREFIX = "login_fail:";

    private final UserRepository userRepo;
    private final PasswordEncoder encoder;
    private final JwtUtil jwtUtil;
    private final OtpService otpService;
    private final StringRedisTemplate redis;

    public AuthService(UserRepository userRepo, PasswordEncoder encoder, JwtUtil jwtUtil, OtpService otpService,
            StringRedisTemplate redis) {
        this.userRepo = userRepo;
        this.encoder = encoder;
        this.jwtUtil = jwtUtil;
        this.otpService = otpService;
        this.redis = redis;
    }

    public static String normalizeEmail(String email) {
        if (email == null || email.isBlank() || !email.contains("@") || email.length() > 254) {
            throw ApiException.badRequest("invalid_email", "A valid email address is required.");
        }
        return email.trim().toLowerCase(Locale.ROOT);
    }

    public void initiateRegistration(String rawEmail, String clientIp) {
        String email = normalizeEmail(rawEmail);
        if (userRepo.findByEmail(email).isPresent()) {
            throw ApiException.badRequest("email_taken", "Email is already registered");
        }
        otpService.sendOtp(email, clientIp);
    }

    /** Verifies the OTP and creates the account. Returns a JWT so the user is logged in immediately. */
    public String completeRegistration(String rawEmail, String otp, String password) {
        String email = normalizeEmail(rawEmail);
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw ApiException.badRequest("weak_password",
                    "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
        if (userRepo.findByEmail(email).isPresent()) {
            throw ApiException.badRequest("email_taken", "Email is already registered");
        }
        if (!otpService.verifyOtp(email, otp)) {
            throw ApiException.badRequest("invalid_otp", "Invalid or expired OTP");
        }
        User user = new User();
        user.setEmail(email);
        user.setPassword(encoder.encode(password));
        userRepo.save(user);
        return jwtUtil.generateToken(email);
    }

    public String login(String rawEmail, String password) {
        String email;
        try {
            email = normalizeEmail(rawEmail);
        } catch (ApiException e) {
            throw invalidCredentials();
        }
        String failKey = LOGIN_FAIL_PREFIX + email;
        String failures = redis.opsForValue().get(failKey);
        if (failures != null && Long.parseLong(failures) >= MAX_FAILED_LOGINS) {
            Long ttl = redis.getExpire(failKey);
            throw ApiException.tooMany("Too many failed login attempts. Try again later.",
                    ttl != null && ttl > 0 ? ttl : FAILED_LOGIN_WINDOW.toSeconds());
        }

        User user = userRepo.findByEmail(email).orElse(null);
        boolean ok = user != null && password != null && encoder.matches(password, user.getPassword());
        if (!ok) {
            Long count = redis.opsForValue().increment(failKey);
            if (count != null && count == 1L) {
                redis.expire(failKey, FAILED_LOGIN_WINDOW);
            }
            throw invalidCredentials();
        }
        redis.delete(failKey);
        return jwtUtil.generateToken(email);
    }

    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials", "Invalid credentials");
    }
}
