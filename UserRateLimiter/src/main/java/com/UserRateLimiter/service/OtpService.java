package com.UserRateLimiter.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import com.UserRateLimiter.config.FlowgateProperties;
import com.UserRateLimiter.error.ApiException;

@Service
public class OtpService {

    private static final Logger log = LoggerFactory.getLogger(OtpService.class);

    private static final String OTP_PREFIX = "otp:";
    private static final String OTP_ATTEMPTS_PREFIX = "otp_attempts:";
    private static final String OTP_COOLDOWN_PREFIX = "otp_cooldown:";
    private static final String OTP_EMAIL_HOUR_PREFIX = "otp_email_hr:";
    private static final String OTP_IP_HOUR_PREFIX = "otp_ip_hr:";

    private static final int OTP_TTL_MINUTES = 10;
    private static final int MAX_WRONG_ATTEMPTS = 5;
    private static final Duration RESEND_COOLDOWN = Duration.ofSeconds(60);
    private static final int MAX_SENDS_PER_EMAIL_PER_HOUR = 5;
    private static final int MAX_SENDS_PER_IP_PER_HOUR = 20;

    private final StringRedisTemplate redis;
    private final JavaMailSender mailSender;
    private final FlowgateProperties props;
    private final SecureRandom random = new SecureRandom();

    public OtpService(StringRedisTemplate redis, JavaMailSender mailSender, FlowgateProperties props) {
        this.redis = redis;
        this.mailSender = mailSender;
        this.props = props;
    }

    public void sendOtp(String email, String clientIp) {
        Boolean first = redis.opsForValue().setIfAbsent(OTP_COOLDOWN_PREFIX + email, "1", RESEND_COOLDOWN);
        if (!Boolean.TRUE.equals(first)) {
            Long ttl = redis.getExpire(OTP_COOLDOWN_PREFIX + email);
            throw ApiException.tooMany("Please wait before requesting another code.", ttl != null && ttl > 0 ? ttl : 60);
        }
        if (bump(OTP_EMAIL_HOUR_PREFIX + email, Duration.ofHours(1)) > MAX_SENDS_PER_EMAIL_PER_HOUR) {
            throw ApiException.tooMany("Too many codes requested for this email. Try again later.", 3600);
        }
        if (bump(OTP_IP_HOUR_PREFIX + clientIp, Duration.ofHours(1)) > MAX_SENDS_PER_IP_PER_HOUR) {
            throw ApiException.tooMany("Too many codes requested from your network. Try again later.", 3600);
        }

        String otp = String.valueOf(100000 + random.nextInt(900000));
        redis.opsForValue().set(OTP_PREFIX + email, otp, Duration.ofMinutes(OTP_TTL_MINUTES));
        redis.delete(OTP_ATTEMPTS_PREFIX + email);
        sendEmail(email, otp);
    }

    public boolean verifyOtp(String email, String otp) {
        String stored = redis.opsForValue().get(OTP_PREFIX + email);
        if (stored == null || otp == null) {
            return false;
        }
        if (bump(OTP_ATTEMPTS_PREFIX + email, Duration.ofMinutes(OTP_TTL_MINUTES)) > MAX_WRONG_ATTEMPTS) {
            redis.delete(OTP_PREFIX + email);
            redis.delete(OTP_ATTEMPTS_PREFIX + email);
            return false;
        }
        boolean match = MessageDigest.isEqual(
                stored.getBytes(StandardCharsets.UTF_8), otp.getBytes(StandardCharsets.UTF_8));
        if (match) {
            redis.delete(OTP_PREFIX + email);
            redis.delete(OTP_ATTEMPTS_PREFIX + email);
        }
        return match;
    }

    /** INCR with a TTL that is (re)applied whenever the key has none. */
    private long bump(String key, Duration ttl) {
        Long count = redis.opsForValue().increment(key);
        if (count != null && count == 1L) {
            redis.expire(key, ttl);
        } else {
            Long left = redis.getExpire(key);
            if (left != null && left == -1L) {
                // Crash between INCR and EXPIRE: re-apply so counters can never get stuck forever.
                redis.expire(key, ttl);
            }
        }
        return count == null ? 0 : count;
    }

    private void sendEmail(String to, String otp) {
        if (props.mail().devMode()) {
            log.warn("MAIL_DEV_MODE: OTP for {} is {}", to, otp);
        }
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(props.mail().from());
        message.setTo(to);
        message.setSubject("FlowGate - Your Verification Code");
        message.setText("Hello,\n\n"
                + "Your FlowGate verification code is:\n\n"
                + "  " + otp + "\n\n"
                + "This code expires in " + OTP_TTL_MINUTES + " minutes.\n\n"
                + "If you did not request this, please ignore this email.\n\n"
                + "- The FlowGate Team");
        try {
            mailSender.send(message);
        } catch (MailException e) {
            log.error("Failed to send OTP email to {}", to, e);
            if (!props.mail().devMode()) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "mail_failed",
                        "We could not send the verification email. Please try again later.");
            }
        }
    }
}
