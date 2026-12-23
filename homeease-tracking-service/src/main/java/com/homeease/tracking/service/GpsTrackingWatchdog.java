package com.homeease.tracking.service;

import com.homeease.tracking.dto.LocationPayload;
import com.homeease.tracking.metrics.TrackingMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Real-time GPS Watchdog for active travelling sessions:
 * <ul>
 *   <li><b>Missing update recovery (~8–10 seconds):</b> detects silent GPS gaps at {@code missingUpdateSeconds}
 *       (default 9s), emits a worker ping request to trigger immediate GPS / offline-buffer flush, and records
 *       Prometheus metrics.</li>
 *   <li><b>Stale location warning (30 seconds):</b> detects sessions without a GPS fix for {@code staleWarningSeconds}
 *       (default 30s), marks the location stale, broadcasts a {@code TRACKING_STALE_WARNING} event to customer
 *       WebSocket subscribers (and Redis bridge), and alerts the worker.</li>
 * </ul>
 */
@Component
public class GpsTrackingWatchdog {

    private static final Logger logger = LoggerFactory.getLogger(GpsTrackingWatchdog.class);

    private final LiveTrackingService trackingService;
    private final TrackingMetrics metrics;
    private final long missingUpdateMs;
    private final long staleWarningMs;
    private final boolean enabled;

    /** Tracks the last serverTimestamp for which a missing-update recovery ping was sent. */
    private final ConcurrentHashMap<String, Long> missingPingSentForTs = new ConcurrentHashMap<>();
    /** Tracks the last serverTimestamp for which a 30s stale warning was broadcast. */
    private final ConcurrentHashMap<String, Long> staleWarningSentForTs = new ConcurrentHashMap<>();

    @Autowired
    public GpsTrackingWatchdog(
            LiveTrackingService trackingService,
            @Autowired(required = false) TrackingMetrics metrics,
            @Value("${homeease.tracking.watchdog.enabled:true}") boolean enabled,
            @Value("${homeease.tracking.watchdog.missing-update-seconds:9}") long missingUpdateSeconds,
            @Value("${homeease.tracking.stale-warning-seconds:30}") long staleWarningSeconds) {
        this.trackingService = trackingService;
        this.metrics = metrics != null ? metrics : TrackingMetrics.noop();
        this.enabled = enabled;
        this.missingUpdateMs = Math.max(5_000L, missingUpdateSeconds * 1000L);
        this.staleWarningMs = Math.max(15_000L, staleWarningSeconds * 1000L);
    }

    @Scheduled(fixedDelayString = "${homeease.tracking.watchdog.check-interval-ms:3000}")
    public void scanActiveSessions() {
        if (!enabled) {
            return;
        }
        scanAt(System.currentTimeMillis());
    }

    public void scanAt(long nowMs) {
        Map<String, LocationPayload> sessions = trackingService.snapshotActiveSessions();
        missingPingSentForTs.keySet().retainAll(sessions.keySet());
        staleWarningSentForTs.keySet().retainAll(sessions.keySet());

        for (Map.Entry<String, LocationPayload> entry : sessions.entrySet()) {
            String bookingId = entry.getKey();
            LocationPayload loc = entry.getValue();
            if (loc == null || !Boolean.TRUE.equals(loc.getTrackingActive())) {
                continue;
            }
            long lastFixMs = loc.getServerTimestamp() != null && loc.getServerTimestamp() > 0
                    ? loc.getServerTimestamp()
                    : (loc.getTimestamp() != null ? loc.getTimestamp() : nowMs);
            long ageMs = Math.max(0L, nowMs - lastFixMs);

            if (ageMs >= missingUpdateMs) {
                Long lastNotifiedTs = missingPingSentForTs.get(bookingId);
                if (lastNotifiedTs == null || lastNotifiedTs != lastFixMs) {
                    missingPingSentForTs.put(bookingId, lastFixMs);
                    metrics.recordWatchdogMissingUpdate();
                    notifyWorkerMissingUpdate(bookingId, loc, ageMs, nowMs);
                }
            }

            if (ageMs >= staleWarningMs) {
                Long lastStaleTs = staleWarningSentForTs.get(bookingId);
                if (lastStaleTs == null || lastStaleTs != lastFixMs) {
                    staleWarningSentForTs.put(bookingId, lastFixMs);
                    metrics.recordWatchdogStaleWarning();
                    loc.setStale(true);
                    loc.setFresh(false);
                    broadcastStaleWarningToCustomer(bookingId, loc, ageMs, nowMs);
                }
            }
        }
    }

    private void notifyWorkerMissingUpdate(String bookingId, LocationPayload loc, long ageMs, long nowMs) {
        String workerId = loc.getEffectiveId();
        if (workerId == null || workerId.isBlank() || "unknown_partner".equals(workerId)) {
            return;
        }
        Map<String, Object> ping = new LinkedHashMap<>();
        ping.put("type", "GPS_WATCHDOG_PING_REQUIRED");
        ping.put("bookingId", bookingId);
        ping.put("lastFixAgeMs", ageMs);
        ping.put("action", "FLUSH_OFFLINE_BUFFER_AND_PING");
        ping.put("timestamp", nowMs);
        try {
            trackingService.messagingTemplate().convertAndSend("/topic/worker/" + workerId + "/tracking", ping);
            trackingService.messagingTemplate().convertAndSend("/topic/worker/" + workerId + "/stream", ping);
            logger.debug("[WATCHDOG] Missing GPS update ({} ms) for booking {}; pinged worker {}", ageMs, bookingId, workerId);
        } catch (Exception e) {
            logger.debug("[WATCHDOG] Worker ping skipped for booking {}: {}", bookingId, e.getMessage());
        }
    }

    private void broadcastStaleWarningToCustomer(String bookingId, LocationPayload loc, long ageMs, long nowMs) {
        LocationPayload staleEvent = LocationPayload.builder()
                .bookingId(bookingId)
                .workerId(loc.getWorkerId())
                .partnerId(loc.getPartnerId())
                .lat(loc.getLat())
                .lng(loc.getLng())
                .bearing(loc.getBearing())
                .speed(loc.getSpeed())
                .accuracy(loc.getAccuracy())
                .timestamp(loc.getTimestamp())
                .serverTimestamp(nowMs)
                .sequenceNumber(loc.getSequenceNumber())
                .trackingActive(true)
                .status("STALE_WARNING")
                .fresh(false)
                .stale(true)
                .deviceGpsState(loc.getDeviceGpsState())
                .recommendedPollIntervalMs(trackingService.restFallbackPollMs())
                .message("Partner location has not updated for " + (ageMs / 1000) + " seconds")
                .build();
        try {
            trackingService.messagingTemplate().convertAndSend("/topic/tracking/" + bookingId, staleEvent);
            trackingService.messagingTemplate().convertAndSend("/topic/track/" + bookingId, staleEvent);
            trackingService.messagingTemplate().convertAndSend("/topic/tracking/booking/" + bookingId, staleEvent);

            Map<String, Object> bridgeMsg = new LinkedHashMap<>();
            bridgeMsg.put("destination", "/topic/tracking/" + bookingId);
            bridgeMsg.put("bookingId", bookingId);
            bridgeMsg.put("payload", staleEvent);
            trackingService.redisTemplate().convertAndSend(
                    "ws:broadcast:tracking",
                    trackingService.objectMapper().writeValueAsString(bridgeMsg));
            logger.info("[WATCHDOG] Stale GPS warning ({} s) broadcast for booking {}", ageMs / 1000, bookingId);
        } catch (Exception e) {
            logger.debug("[WATCHDOG] Stale broadcast skipped for booking {}: {}", bookingId, e.getMessage());
        }
    }
}
