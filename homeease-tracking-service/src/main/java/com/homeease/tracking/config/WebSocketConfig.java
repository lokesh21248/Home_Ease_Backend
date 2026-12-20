package com.homeease.tracking.config;

import com.homeease.tracking.security.JwtTokenValidator;
import com.homeease.tracking.security.TrackingAccessGuard;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    private final JwtTokenValidator jwtValidator;
    private final TrackingAccessGuard accessGuard;

    public WebSocketConfig(JwtTokenValidator jwtValidator, TrackingAccessGuard accessGuard) {
        this.jwtValidator = jwtValidator;
        this.accessGuard = accessGuard;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        config.enableSimpleBroker("/topic");
        config.setApplicationDestinationPrefixes("/app");
    }

    @org.springframework.beans.factory.annotation.Value("${homeease.security.browser-origins:*}")
    private String browserOrigins = "*";

    private String[] allowedBrowserOrigins() {
        return java.util.Arrays.stream(browserOrigins.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // Pure WebSockets for Mobile Apps (React Native / Android / iOS native WebSocket)
        registry.addEndpoint("/ws", "/ws/websocket")
                .setAllowedOriginPatterns(allowedBrowserOrigins());

        // SockJS fallback for Web Browsers
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns(allowedBrowserOrigins())
                .withSockJS();
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new TrackingStompSecurityInterceptor(jwtValidator, accessGuard));
    }
}
