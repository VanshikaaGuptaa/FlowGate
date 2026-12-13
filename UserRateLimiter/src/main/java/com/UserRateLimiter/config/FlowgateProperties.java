package com.UserRateLimiter.config;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "flowgate")
public record FlowgateProperties(Cors cors, Mail mail) {

    public record Cors(List<String> allowedOrigins) {
    }

    public record Mail(String from, boolean devMode) {
    }
}
