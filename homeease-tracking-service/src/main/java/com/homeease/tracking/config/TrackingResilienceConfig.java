package com.homeease.tracking.config;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedRetryMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedTimeLimiterMetrics;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import io.github.resilience4j.timelimiter.TimeLimiterRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Resilience4j circuit breakers, timeouts, and controlled retries for Redis tracking operations
 * and Google Routes calls, automatically exported to Micrometer / Prometheus.
 */
@Configuration
public class TrackingResilienceConfig {

    public static final String CB_GOOGLE_ROUTES = "googleRoutes";
    public static final String CB_REDIS_PERSISTENCE = "redisPersistence";
    public static final String TL_GOOGLE_ROUTES = "googleRoutes";
    public static final String RETRY_GOOGLE_ROUTES = "googleRoutes";

    @Bean
    public CircuitBreakerRegistry trackingCircuitBreakerRegistry(
            @Value("${homeease.tracking.resilience.routes.failure-rate-threshold:50}") float routesFailureRate,
            @Value("${homeease.tracking.resilience.routes.open-wait-seconds:20}") long routesOpenWaitSeconds,
            @Value("${homeease.tracking.resilience.redis.failure-rate-threshold:60}") float redisFailureRate,
            @Value("${homeease.tracking.resilience.redis.open-wait-seconds:10}") long redisOpenWaitSeconds,
            @Autowired(required = false) MeterRegistry meterRegistry) {

        CircuitBreakerConfig defaultConfig = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(routesFailureRate)
                .waitDurationInOpenState(Duration.ofSeconds(routesOpenWaitSeconds))
                .permittedNumberOfCallsInHalfOpenState(2)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();

        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(defaultConfig);
        registry.circuitBreaker(CB_GOOGLE_ROUTES, defaultConfig);

        CircuitBreakerConfig redisConfig = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(12)
                .minimumNumberOfCalls(6)
                .failureRateThreshold(redisFailureRate)
                .waitDurationInOpenState(Duration.ofSeconds(redisOpenWaitSeconds))
                .permittedNumberOfCallsInHalfOpenState(2)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();
        registry.circuitBreaker(CB_REDIS_PERSISTENCE, redisConfig);

        if (meterRegistry != null) {
            TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
        }
        return registry;
    }

    @Bean
    public TimeLimiterRegistry trackingTimeLimiterRegistry(
            @Value("${homeease.tracking.resilience.routes.timeout-ms:4500}") long routesTimeoutMs,
            @Autowired(required = false) MeterRegistry meterRegistry) {
        TimeLimiterConfig config = TimeLimiterConfig.custom()
                .timeoutDuration(Duration.ofMillis(routesTimeoutMs))
                .cancelRunningFuture(true)
                .build();
        TimeLimiterRegistry registry = TimeLimiterRegistry.of(config);
        registry.timeLimiter(TL_GOOGLE_ROUTES, config);
        if (meterRegistry != null) {
            TaggedTimeLimiterMetrics.ofTimeLimiterRegistry(registry).bindTo(meterRegistry);
        }
        return registry;
    }

    @Bean
    public RetryRegistry trackingRetryRegistry(@Autowired(required = false) MeterRegistry meterRegistry) {
        RetryConfig routesRetry = RetryConfig.custom()
                .maxAttempts(2)
                .waitDuration(Duration.ofMillis(200))
                .build();
        RetryRegistry registry = RetryRegistry.of(routesRetry);
        registry.retry(RETRY_GOOGLE_ROUTES, routesRetry);
        if (meterRegistry != null) {
            TaggedRetryMetrics.ofRetryRegistry(registry).bindTo(meterRegistry);
        }
        return registry;
    }
}
