package com.homeease.backend.tracking;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Core backend Micrometer + Prometheus tracking metrics for ingest delays, Redis storage failures,
 * GPS watchdog events (8–10s missing update & 30s stale warning), Kalman filter smoothing, and
 * Google Routes degraded fallbacks.
 */
@Component
public class TrackingMetrics {

    private final MeterRegistry registry;
    private final Timer ingestLatencyTimer;
    private final Timer redisPersistTimer;
    private final Counter acceptedUpdatesCounter;
    private final Counter freshnessBreachCounter;
    private final Counter watchdogMissingUpdateCounter;
    private final Counter watchdogStaleWarningCounter;
    private final Counter deviceGpsDisabledCounter;
    private final Counter routeStaleFallbackCounter;
    private final Counter redisFailureCounter;
    private final DistributionSummary kalmanAdjustmentSummary;

    @Autowired
    public TrackingMetrics(@Autowired(required = false) MeterRegistry registry) {
        this.registry = registry;
        if (registry != null) {
            this.ingestLatencyTimer = Timer.builder("homeease.tracking.ingest.latency")
                    .description("Core GPS update processing and persistence latency")
                    .register(registry);
            this.redisPersistTimer = Timer.builder("homeease.tracking.redis.persist.latency")
                    .description("Redis GPS coordinate persistence latency")
                    .register(registry);
            this.acceptedUpdatesCounter = Counter.builder("homeease.tracking.updates.accepted")
                    .description("Accepted live GPS updates in core backend")
                    .register(registry);
            this.freshnessBreachCounter = Counter.builder("homeease.tracking.freshness.breaches")
                    .description("Fixes or snapshots exceeding the 10s customer freshness target")
                    .register(registry);
            this.watchdogMissingUpdateCounter = Counter.builder("homeease.tracking.watchdog.missing_updates")
                    .description("Active tracking sessions exceeding the 8-10s missing update threshold")
                    .register(registry);
            this.watchdogStaleWarningCounter = Counter.builder("homeease.tracking.watchdog.stale_warnings")
                    .description("Active tracking sessions exceeding the 30s stale warning threshold")
                    .register(registry);
            this.deviceGpsDisabledCounter = Counter.builder("homeease.tracking.device.gps_disabled")
                    .description("Partner device GPS disabled or permission denied reports")
                    .register(registry);
            this.routeStaleFallbackCounter = Counter.builder("homeease.tracking.routes.stale_fallback")
                    .description("Times Google Routes failed and last valid route was preserved with stale ETA")
                    .register(registry);
            this.redisFailureCounter = Counter.builder("homeease.tracking.redis.failures")
                    .description("Redis tracking storage or read failures")
                    .register(registry);
            this.kalmanAdjustmentSummary = DistributionSummary.builder("homeease.tracking.kalman.adjustment.meters")
                    .description("GPS noise displacement smoothed by the 2D Kalman Filter in metres")
                    .baseUnit("meters")
                    .register(registry);
        } else {
            this.ingestLatencyTimer = null;
            this.redisPersistTimer = null;
            this.acceptedUpdatesCounter = null;
            this.freshnessBreachCounter = null;
            this.watchdogMissingUpdateCounter = null;
            this.watchdogStaleWarningCounter = null;
            this.deviceGpsDisabledCounter = null;
            this.routeStaleFallbackCounter = null;
            this.redisFailureCounter = null;
            this.kalmanAdjustmentSummary = null;
        }
    }

    public static TrackingMetrics noop() {
        return new TrackingMetrics(null);
    }

    public void bindActiveSessionsGauge(Supplier<Number> activeSessions) {
        if (registry == null) {
            return;
        }
        Gauge.builder("homeease.tracking.sessions.active", activeSessions)
                .description("Active tracking sessions monitored by core backend")
                .register(registry);
    }

    public void recordAccepted(long ingestLatencyMs, long redisPersistMs, long fixAgeMs, double kalmanAdjustmentMeters) {
        if (registry == null) {
            return;
        }
        acceptedUpdatesCounter.increment();
        ingestLatencyTimer.record(Math.max(0L, ingestLatencyMs), TimeUnit.MILLISECONDS);
        redisPersistTimer.record(Math.max(0L, redisPersistMs), TimeUnit.MILLISECONDS);
        if (fixAgeMs > 10_000L) {
            freshnessBreachCounter.increment();
        }
        if (kalmanAdjustmentMeters > 0.0) {
            kalmanAdjustmentSummary.record(kalmanAdjustmentMeters);
        }
    }

    public void recordRejected(String reason) {
        if (registry == null) {
            return;
        }
        Counter.builder("homeease.tracking.updates.rejected")
                .description("Rejected GPS updates in core backend by reason")
                .tag("reason", reason != null ? reason : "unknown")
                .register(registry)
                .increment();
    }

    public void recordRedisFailure() {
        if (redisFailureCounter != null) {
            redisFailureCounter.increment();
        }
    }

    public void recordWatchdogMissingUpdate() {
        if (watchdogMissingUpdateCounter != null) {
            watchdogMissingUpdateCounter.increment();
        }
    }

    public void recordWatchdogStaleWarning() {
        if (watchdogStaleWarningCounter != null) {
            watchdogStaleWarningCounter.increment();
        }
    }

    public void recordDeviceGpsDisabled() {
        if (deviceGpsDisabledCounter != null) {
            deviceGpsDisabledCounter.increment();
        }
    }

    public void recordRouteStaleFallback() {
        if (routeStaleFallbackCounter != null) {
            routeStaleFallbackCounter.increment();
        }
    }
}
