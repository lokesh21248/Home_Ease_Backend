package com.homeease.backend.config;

import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.routing.BookingRouteContextLoader;
import com.homeease.backend.security.JwtService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    // ObjectProvider keeps these lazy: the broker config is created very early and must not pull in JPA eagerly.
    private final ObjectProvider<JwtService> jwtService;
    private final ObjectProvider<BookingRouteContextLoader> contextLoader;

    private final ObjectProvider<WorkerRepository> workerRepository;
    private final boolean strictWorkerTopics;

    public WebSocketConfig(ObjectProvider<JwtService> jwtService,
                           ObjectProvider<BookingRouteContextLoader> contextLoader,
                           ObjectProvider<WorkerRepository> workerRepository,
                           @Value("${homeease.security.strict-worker-topics:false}") boolean strictWorkerTopics) {
        this.jwtService = jwtService;
        this.contextLoader = contextLoader;
        this.workerRepository = workerRepository;
        this.strictWorkerTopics = strictWorkerTopics;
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
        registry.addEndpoint("/ws", "/worker/stream", "/ws/websocket", "/worker/stream/websocket")
                .setAllowedOriginPatterns(allowedBrowserOrigins());

        // SockJS fallback for Web Browsers
        registry.addEndpoint("/ws", "/worker/stream")
                .setAllowedOriginPatterns(allowedBrowserOrigins())
                .withSockJS();
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        // Booking-scoped topics (live worker location, booking status) are participant-only.
        BookingTopicSecurityInterceptor security = new BookingTopicSecurityInterceptor(jwtService, contextLoader);
        if (strictWorkerTopics) {
            // A partner is addressed by user id or by worker id.
            security.protectPartnerTopics((userId, segment) -> userId.toString().equalsIgnoreCase(segment)
                    || workerRepository.getObject().findByUser_UserId(userId)
                            .map(w -> String.valueOf(w.getWorkerId()).equalsIgnoreCase(segment))
                            .orElse(false));
        }
        registration.interceptors(security);
    }
}
