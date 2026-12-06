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

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // Pure WebSockets for Mobile Apps (React Native / Android / iOS native WebSocket)
        registry.addEndpoint("/ws", "/ws/websocket")
                .setAllowedOriginPatterns("*");

        // SockJS fallback for Web Browsers
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns("*")
                .withSockJS();
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new TrackingStompSecurityInterceptor(jwtValidator, accessGuard));
    }
}
