package com.homeease.backend.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;

@Configuration
public class RedisConfig {

    /**
     * Keeps Upstash TLS (and local Redis) connections warm with TCP keep-alive probes and fast auto-reconnect so
     * idle pub/sub and command sockets are not silently dropped by serverless proxies.
     */
    @Bean
    public LettuceClientConfigurationBuilderCustomizer upstashResilientLettuceCustomizer(RedisProperties properties) {
        return builder -> {
            Duration connectTimeout = properties.getConnectTimeout() != null
                    ? properties.getConnectTimeout()
                    : Duration.ofSeconds(5);
            Duration commandTimeout = properties.getTimeout() != null
                    ? properties.getTimeout()
                    : Duration.ofSeconds(2);

            SocketOptions.KeepAliveOptions keepAlive = SocketOptions.KeepAliveOptions.builder()
                    .enable()
                    .idle(Duration.ofSeconds(30))
                    .interval(Duration.ofSeconds(10))
                    .count(3)
                    .build();

            SocketOptions socketOptions = SocketOptions.builder()
                    .connectTimeout(connectTimeout)
                    .keepAlive(keepAlive)
                    .tcpNoDelay(true)
                    .build();

            ClientOptions clientOptions = ClientOptions.builder()
                    .autoReconnect(true)
                    .pingBeforeActivateConnection(true)
                    .timeoutOptions(TimeoutOptions.enabled(commandTimeout))
                    .socketOptions(socketOptions)
                    .build();

            builder.clientOptions(clientOptions);
        };
    }

    /**
     * {@code @Primary}: Spring Boot also auto-configures {@code stringRedisTemplate}, and a {@code StringRedisTemplate}
     * IS-A {@code RedisTemplate<String,String>}, so every {@code RedisTemplate<String,String>} injection point has TWO
     * candidates. Without a primary, Spring resolves the tie only by matching the parameter name to the bean name, so
     * a constructor parameter not literally called {@code redisTemplate} stops the whole service from starting
     * (see RedisTemplateWiringTest).
     */
    @Bean
    @Primary
    public RedisTemplate<String, String> redisTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String, String> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        StringRedisSerializer stringSerializer = new StringRedisSerializer();
        template.setKeySerializer(stringSerializer);
        template.setValueSerializer(stringSerializer);
        template.setHashKeySerializer(stringSerializer);
        template.setHashValueSerializer(stringSerializer);
        template.afterPropertiesSet();
        return template;
    }
}
