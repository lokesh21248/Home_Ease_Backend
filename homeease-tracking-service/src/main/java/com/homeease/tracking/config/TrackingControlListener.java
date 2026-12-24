package com.homeease.tracking.config;

import com.homeease.tracking.service.LiveTrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

/**
 * Fault-tolerant Redis Pub/Sub listener on {@code tracking:control} for authoritative booking lifecycle
 * transitions from {@code homeease-backend} (worker reassignment, arrival, cancellation).
 *
 * <p>Never blocks or aborts Spring {@code ApplicationContext} startup if Redis is unreachable at boot:
 * connection failures during startup are logged and retried asynchronously.</p>
 */
@Configuration
@ConditionalOnBean(RedisConnectionFactory.class)
public class TrackingControlListener {

    private static final Logger LOG = LoggerFactory.getLogger(TrackingControlListener.class);

    @Bean
    public RedisMessageListenerContainer trackingControlMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            LiveTrackingService trackingService) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer() {
            @Override
            public void start() {
                try {
                    super.start();
                } catch (RuntimeException ex) {
                    LOG.warn("Redis unreachable at startup for tracking control listener ({}); service will continue and recover when Redis becomes available",
                            ex.getClass().getSimpleName());
                }
            }
        };
        container.setConnectionFactory(connectionFactory);
        container.setRecoveryInterval(2000L);

        MessageListener listener = (Message message, byte[] pattern) ->
                trackingService.handleControlSignal(new String(message.getBody(), StandardCharsets.UTF_8));

        container.addMessageListener(listener, new ChannelTopic(LiveTrackingService.CONTROL_CHANNEL));
        LOG.info("Configured resilient tracking control listener for Redis channel {}", LiveTrackingService.CONTROL_CHANNEL);
        return container;
    }
}
