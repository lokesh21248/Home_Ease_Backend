package com.homeease.backend.tracking;

import com.homeease.backend.dto.TrackingDto.TrackingEventMessage;
import com.homeease.backend.dto.TrackingDto.TrackingSessionDto;
import com.homeease.backend.model.enums.TrackingSessionStatus;
import com.homeease.backend.service.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Core-backend GPS Watchdog for active {@code ON_THE_WAY} tracking sessions:
 * <ul>
 *   <li><b>Missing update recovery (~8–10 seconds):</b> detects silent GPS gaps at {@code missingUpdateSeconds}
 *       (default 9s), emits a worker ping request to flush any offline buffer, and records Prometheus metrics.</li>
 *   <li><b>Stale location warning (30 seconds):</b> detects sessions without a GPS fix for {@code staleWarningSeconds}
 *       (default 30s) and broadcasts {@code TRACKING_STALE_WARNING} to customer tracking topics.</li>
 * </ul>
 */
@Component
public class CoreGpsTrackingWatchdog {

    private static final Logger logger = LoggerFactory.getLogger(CoreGpsTrackingWatchdog.class);

    private final TrackingService trackingService;
    private final LatestFixReader fixReader;
    private final TrackingMetrics metrics;
    private final boolean enabled;
    private final long missingUpdateMs;
    private final long staleWarningMs;

    private final ConcurrentHashMap<UUID, Long> missingPingSentForTs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> staleWarningSentForTs = new ConcurrentHashMap<>();

    @Autowired
    public CoreGpsTrackingWatchdog(
            TrackingService trackingService,
            @Autowired(required = false) LatestFixReader fixReader,
            @Autowired(required = false) TrackingMetrics metrics,
            @Value("${homeease.tracking.watchdog.enabled:true}") boolean enabled,
            @Value("${homeease.tracking.watchdog.missing-update-seconds:9}") long missingUpdateSeconds,
            @Value("${homeease.tracking.live-window-seconds:30}") long staleWarningSeconds) {
        this.trackingService = trackingService;
        this.fixReader = fixReader;
        this.metrics = metrics != null ? metrics : TrackingMetrics.noop();
        this.enabled = enabled;
        this.missingUpdateMs = Math.max(5_000L, missingUpdateSeconds * 1000L);
        this.staleWarningMs = Math.max(15_000L, staleWarningSeconds * 1000L);
    }

    @org.springframework.beans.factory.annotation.Value("${homeease.tracking.reliability.single-writer-enabled:false}")
    private boolean singleWriterEnabled = false;

    @Scheduled(fixedDelayString = "${homeease.tracking.watchdog.check-interval-ms:3000}")
    public void scanActiveSessions() {
        if (!enabled || singleWriterEnabled) {
            return;
        }
        scanAt(System.currentTimeMillis());
    }

    public void scanAt(long nowMs) {
        Map<UUID, TrackingSessionDto> sessions = trackingService.snapshotWatchdogSessions();
        missingPingSentForTs.keySet().retainAll(sessions.keySet());
        staleWarningSentForTs.keySet().retainAll(sessions.keySet());

        for (Map.Entry<UUID, TrackingSessionDto> entry : sessions.entrySet()) {
            UUID bookingId = entry.getKey();
            TrackingSessionDto session = entry.getValue();
            if (session == null || session.getStatus() != TrackingSessionStatus.ACTIVE
                    || !Boolean.TRUE.equals(session.getTrackingActive())) {
                continue;
            }

            long lastFixMs = resolveLatestFixTimeMs(bookingId, session, nowMs);
            long ageMs = Math.max(0L, nowMs - lastFixMs);

            if (ageMs >= missingUpdateMs) {
                Long prevNotified = missingPingSentForTs.get(bookingId);
                if (prevNotified == null || prevNotified != lastFixMs) {
                    missingPingSentForTs.put(bookingId, lastFixMs);
                    metrics.recordWatchdogMissingUpdate();
                    pingWorkerForMissingUpdate(bookingId, session.getWorkerUserId(), ageMs, nowMs);
                }
            }

            if (ageMs >= staleWarningMs) {
                Long prevStale = staleWarningSentForTs.get(bookingId);
                if (prevStale == null || prevStale != lastFixMs) {
                    staleWarningSentForTs.put(bookingId, lastFixMs);
                    metrics.recordWatchdogStaleWarning();
                    broadcastStaleWarning(bookingId, session, ageMs, nowMs);
                }
            }
        }
    }

    private long resolveLatestFixTimeMs(UUID bookingId, TrackingSessionDto session, long nowMs) {
        long localTs = session.getLastServerTimestamp() != null && session.getLastServerTimestamp() > 0
                ? session.getLastServerTimestamp()
                : (session.getStartedAt() != null ? session.getStartedAt().toEpochMilli() : nowMs);
        if (fixReader != null) {
            return fixReader.read(bookingId)
                    .map(f -> Math.max(localTs, f.receivedAtMs()))
                    .orElse(localTs);
        }
        return localTs;
    }

    private void pingWorkerForMissingUpdate(UUID bookingId, UUID workerUserId, long ageMs, long nowMs) {
        if (workerUserId == null) {
            return;
        }
        Map<String, Object> ping = new LinkedHashMap<>();
        ping.put("type", "GPS_WATCHDOG_PING_REQUIRED");
        ping.put("bookingId", bookingId.toString());
        ping.put("lastFixAgeMs", ageMs);
        ping.put("action", "FLUSH_OFFLINE_BUFFER_AND_PING");
        ping.put("timestamp", nowMs);
        try {
            trackingService.messagingTemplate().convertAndSend("/topic/worker/" + workerUserId + "/tracking", ping);
            trackingService.messagingTemplate().convertAndSend("/topic/worker/" + workerUserId + "/stream", ping);
        } catch (Exception e) {
            logger.debug("[WATCHDOG] Worker ping skipped for booking {}: {}", bookingId, e.getMessage());
        }
    }

    private void broadcastStaleWarning(UUID bookingId, TrackingSessionDto session, long ageMs, long nowMs) {
        TrackingEventMessage staleMsg = TrackingEventMessage.builder()
                .type("TRACKING_STALE_WARNING")
                .bookingId(bookingId.toString())
                .status("ON_THE_WAY")
                .trackingStatus("STALE_WARNING")
                .trackingActive(true)
                .lat(session.getLastLat())
                .lng(session.getLastLng())
                .sequenceNumber(session.getLastSequenceNumber())
                .fresh(false)
                .stale(true)
                .recommendedPollIntervalMs(trackingService.restFallbackPollMs())
                .reason("MISSING_GPS_UPDATES")
                .message("Partner location has not updated for " + (ageMs / 1000) + " seconds.")
                .timestamp(nowMs)
                .build();
        trackingService.broadcastTrackingEvent(bookingId, session.getCustomerUserId(), staleMsg);
    }
}
