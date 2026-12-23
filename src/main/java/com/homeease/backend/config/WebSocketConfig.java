package com.homeease.backend.config;

import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.routing.BookingRouteContextLoader;
import com.homeease.backend.security.JwtService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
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
    private final long heartbeatIntervalMs;

    public WebSocketConfig(ObjectProvider<JwtService> jwtService,
                           ObjectProvider<BookingRouteContextLoader> contextLoader,
                           ObjectProvider<WorkerRepository> workerRepository,
                           boolean strictWorkerTopics) {
        this(jwtService, contextLoader, workerRepository, strictWorkerTopics, 10_000L);
    }

    @Autowired
    public WebSocketConfig(ObjectProvider<JwtService> jwtService,
                           ObjectProvider<BookingRouteContextLoader> contextLoader,
                           ObjectProvider<WorkerRepository> workerRepository,
                           @Value("${homeease.security.strict-worker-topics:false}") boolean strictWorkerTopics,
                           @Value("${homeease.tracking.websocket.heartbeat-ms:10000}") long heartbeatIntervalMs) {
        this.jwtService = jwtService;
        this.contextLoader = contextLoader;
        this.workerRepository = workerRepository;
        this.strictWorkerTopics = strictWorkerTopics;
        this.heartbeatIntervalMs = heartbeatIntervalMs > 0 ? heartbeatIntervalMs : 10_000L;
    }

    @Bean(name = "coreWsHeartbeatScheduler")
    public TaskScheduler coreWsHeartbeatScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("core-ws-heartbeat-");
        scheduler.setDaemon(true);
        scheduler.initialize();
        return scheduler;
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        config.enableSimpleBroker("/topic")
                .setHeartbeatValue(new long[] { heartbeatIntervalMs, heartbeatIntervalMs })
                .setTaskScheduler(coreWsHeartbeatScheduler());
        config.setApplicationDestinationPrefixes("/app");
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // Pure WebSockets for Mobile Apps (React Native / Android / iOS native WebSocket)
        registry.addEndpoint("/ws", "/worker/stream", "/ws/websocket", "/worker/stream/websocket")
                .setAllowedOriginPatterns("*");

        // SockJS fallback for Web Browsers
        registry.addEndpoint("/ws", "/worker/stream")
                .setAllowedOriginPatterns("*")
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
