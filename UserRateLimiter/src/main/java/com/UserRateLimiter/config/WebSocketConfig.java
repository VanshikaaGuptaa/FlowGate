package com.UserRateLimiter.config;

import com.UserRateLimiter.websocket.MetricsWebSocketHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final MetricsWebSocketHandler metricsWebSocketHandler;

    public WebSocketConfig(MetricsWebSocketHandler metricsWebSocketHandler) {
        this.metricsWebSocketHandler = metricsWebSocketHandler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // /ws/metrics/<apiKey>          one key's counters
        // /ws/metrics/route/<routeId>   the whole route (all its keys)
        registry.addHandler(metricsWebSocketHandler, "/ws/metrics/*", "/ws/metrics/route/*")
                .setAllowedOrigins("*");
    }
}
