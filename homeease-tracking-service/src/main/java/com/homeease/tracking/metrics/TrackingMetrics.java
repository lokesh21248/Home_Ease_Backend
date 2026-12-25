package com.homeease.tracking.metrics;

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
 * Micrometer + Prometheus telemetry for live GPS tracking failures, delays, watchdog detections,
 * Kalman filter noise reduction, and Google Routes fallback events.
 */
@Component
public class TrackingMetrics {

    private final MeterRegistry registry;
    private final Timer ingestLatencyTimer;
    private final Timer redisPersistTimer;
    private final Timer websocketPublishTimer;
    private final Counter websocketPublishFailureCounter;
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
                    .description("End-to-end GPS update ingest, Redis persistence and broadcast latency")
                    .register(registry);
            this.redisPersistTimer = Timer.builder("homeease.tracking.redis.persist.latency")
                    .description("Durable Redis GPS snapshot persistence latency")
                    .register(registry);
            this.websocketPublishTimer = Timer.builder("homeease.tracking.websocket.publish.latency")
                    .description("Time spent enqueueing a tracking frame to local STOMP broker destinations")
                    .register(registry);
            this.websocketPublishFailureCounter = Counter.builder("homeease.tracking.websocket.publish.failures")
                    .description("Tracking frame publish attempts that failed before broker enqueue completed")
                    .register(registry);
            this.acceptedUpdatesCounter = Counter.builder("homeease.tracking.updates.accepted")
                    .description("Total accepted live GPS updates")
                    .register(registry);
            this.freshnessBreachCounter = Counter.builder("homeease.tracking.freshness.breaches")
                    .description("GPS updates or snapshots exceeding the 10-second customer freshness target")
                    .register(registry);
            this.watchdogMissingUpdateCounter = Counter.builder("homeease.tracking.watchdog.missing_updates")
                    .description("Active tracking sessions exceeding the 8-10s missing update recovery threshold")
                    .register(registry);
            this.watchdogStaleWarningCounter = Counter.builder("homeease.tracking.watchdog.stale_warnings")
                    .description("Active tracking sessions exceeding the 30s stale location warning threshold")
                    .register(registry);
            this.deviceGpsDisabledCounter = Counter.builder("homeease.tracking.device.gps_disabled")
                    .description("Partner device GPS disabled or permission denied notifications")
                    .register(registry);
            this.routeStaleFallbackCounter = Counter.builder("homeease.tracking.routes.stale_fallback")
                    .description("Times Google Routes was unavailable and last valid route was preserved with stale ETA")
                    .register(registry);
            this.redisFailureCounter = Counter.builder("homeease.tracking.redis.failures")
                    .description("Redis persistence or lookup failures in tracking service")
                    .register(registry);
            this.kalmanAdjustmentSummary = DistributionSummary.builder("homeease.tracking.kalman.adjustment.meters")
                    .description("GPS noise displacement smoothed by the 2D Kalman Filter in metres")
                    .baseUnit("meters")
                    .register(registry);
        } else {
            this.ingestLatencyTimer = null;
            this.redisPersistTimer = null;
            this.websocketPublishTimer = null;
            this.websocketPublishFailureCounter = null;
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

    public void bindSessionGauges(Supplier<Number> activeSessions,
                                  Supplier<Number> staleSessions,
                                  Supplier<Number> geoQueueSize) {
        if (registry == null) {
            return;
        }
        Gauge.builder("homeease.tracking.sessions.active", activeSessions)
                .description("Currently cached active tracking sessions")
                .register(registry);
        Gauge.builder("homeease.tracking.sessions.stale", staleSessions)
                .description("Currently active tracking sessions in stale warning state (>30s)")
                .register(registry);
        Gauge.builder("homeease.tracking.geo.queue.size", geoQueueSize)
                .description("Pending coalesced Redis GEO writes")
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
                .description("Rejected or suppressed GPS updates by reason")
                .tag("reason", reason != null ? reason : "unknown")
                .register(registry)
                .increment();
    }

    public void recordWebSocketPublish(long durationMs) {
        if (websocketPublishTimer != null) {
            websocketPublishTimer.record(Math.max(0L, durationMs), TimeUnit.MILLISECONDS);
        }
    }

    public void recordWebSocketPublishFailure() {
        if (websocketPublishFailureCounter != null) {
            websocketPublishFailureCounter.increment();
        }
    }

    public void recordRedisFailure() {
        if (redisFailureCounter != null) {
            redisFailureCounter.increment();
        }
    }

    public void recordFreshnessBreach() {
        if (freshnessBreachCounter != null) {
            freshnessBreachCounter.increment();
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
