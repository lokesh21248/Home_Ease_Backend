package com.homeease.tracking.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.tracking.config.TrackingResilienceConfig;
import com.homeease.tracking.dto.LocationPayload;
import com.homeease.tracking.metrics.TrackingMetrics;
import com.homeease.tracking.util.GpsKalmanFilter;
import com.homeease.tracking.util.RetryBackoffPolicy;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TrackingSpecComplianceTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private GeoOperations<String, String> geoOps;
    @Mock
    private SimpMessagingTemplate messagingTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private SimpleMeterRegistry meterRegistry;
    private TrackingMetrics trackingMetrics;
    private LiveTrackingService service;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        lenient().when(redisTemplate.opsForGeo()).thenReturn(geoOps);

        meterRegistry = new SimpleMeterRegistry();
        trackingMetrics = new TrackingMetrics(meterRegistry);

        TrackingResilienceConfig resilienceConfig = new TrackingResilienceConfig();
        CircuitBreakerRegistry cbRegistry = resilienceConfig.trackingCircuitBreakerRegistry(50f, 20L, 60f, 10L, meterRegistry);
        RetryRegistry retryRegistry = resilienceConfig.trackingRetryRegistry(meterRegistry);

        service = new LiveTrackingService(redisTemplate, objectMapper, messagingTemplate);
        service.setObservabilityAndResilience(trackingMetrics, cbRegistry, retryRegistry);
        ReflectionTestUtils.setField(service, "requireAssignment", false);
        service.init();
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    void kalmanFilterSignificantlyReducesGpsNoiseAndMarkerShaking() {
        GpsKalmanFilter filter = new GpsKalmanFilter();
        Random rng = new Random(42L);
        double trueLat = 17.4485;
        double trueLng = 78.3748;
        long ts = 1_800_000_000_000L;

        double rawRmseSum = 0.0;
        double filteredRmseSum = 0.0;
        int samples = 30;

        for (int i = 0; i < samples; i++) {
            // True stationary/slowly moving worker with +-18m noisy GPS jitter (accuracy=25m)
            double trueN = i * 4.0; // moving 4m north every 3s
            double latTrue = trueLat + (trueN / 111_132.92);
            double noiseLatM = rng.nextGaussian() * 15.0;
            double noiseLngM = rng.nextGaussian() * 15.0;

            double noisyLat = latTrue + (noiseLatM / 111_132.92);
            double noisyLng = trueLng + (noiseLngM / 106_000.0);

            GpsKalmanFilter.FilteredFix smoothed = filter.filter(noisyLat, noisyLng, 25.0, ts + i * 3000L);

            double rawErrM = Math.hypot(noiseLatM, noiseLngM);
            double filtErrM = Math.hypot(
                    (smoothed.lat() - latTrue) * 111_132.92,
                    (smoothed.lng() - trueLng) * 106_000.0);

            if (i >= 3) {
                rawRmseSum += rawErrM * rawErrM;
                filteredRmseSum += filtErrM * filtErrM;
            }
        }

        double rawRmse = Math.sqrt(rawRmseSum / (samples - 3));
        double filteredRmse = Math.sqrt(filteredRmseSum / (samples - 3));
        assertTrue(filteredRmse < rawRmse * 0.70,
                "Kalman filter must significantly reduce GPS RMSE (raw=" + rawRmse + "m, filtered=" + filteredRmse + "m)");
    }

    @Test
    void retryBackoffScheduleFollows2_4_8_16_30WithJitter() {
        assertEquals(List.of(2, 4, 8, 16, 30), RetryBackoffPolicy.scheduleSeconds());
        assertEquals(2, RetryBackoffPolicy.baseDelaySeconds(1));
        assertEquals(4, RetryBackoffPolicy.baseDelaySeconds(2));
        assertEquals(8, RetryBackoffPolicy.baseDelaySeconds(3));
        assertEquals(16, RetryBackoffPolicy.baseDelaySeconds(4));
        assertEquals(30, RetryBackoffPolicy.baseDelaySeconds(5));
        assertEquals(30, RetryBackoffPolicy.baseDelaySeconds(9)); // capped at 30s

        for (int i = 0; i < 20; i++) {
            long jittered = RetryBackoffPolicy.delayMillisWithJitter(3, 0.20); // base 8000ms +-20%
            assertTrue(jittered >= 6400L && jittered <= 9600L, "Jittered 8s delay out of range: " + jittered);
        }
    }

    @Test
    void clientSequenceAndTimestampValidationRejectsDuplicateAndBackwardFrames() {
        String bookingId = "BK-SEQ-VAL";
        long t0 = System.currentTimeMillis() - 20_000L;

        LocationPayload f1 = LocationPayload.builder()
                .bookingId(bookingId).lat(17.4400).lng(78.3800)
                .clientSequence(10L).timestamp(t0).accuracy(5.0).build();
        LocationPayload out1 = service.processLocationUpdate(bookingId, f1, "W-1");
        assertEquals(1L, out1.getSequenceNumber());

        // Newer timestamp, but duplicate/backward clientSequence=10 -> must be rejected!
        LocationPayload dupSeq = LocationPayload.builder()
                .bookingId(bookingId).lat(17.4450).lng(78.3850)
                .clientSequence(10L).timestamp(t0 + 5000L).accuracy(5.0).build();
        LocationPayload outDup = service.processLocationUpdate(bookingId, dupSeq, "W-1");
        assertEquals(1L, outDup.getSequenceNumber(), "Duplicate clientSequence must not advance server sequence");

        // Backward clientSequence=9 -> must also be rejected!
        LocationPayload backSeq = LocationPayload.builder()
                .bookingId(bookingId).lat(17.4460).lng(78.3860)
                .clientSequence(9L).timestamp(t0 + 8000L).accuracy(5.0).build();
        LocationPayload outBack = service.processLocationUpdate(bookingId, backSeq, "W-1");
        assertEquals(1L, outBack.getSequenceNumber());

        // Strictly higher clientSequence=11 and newer timestamp -> accepted!
        LocationPayload f2 = LocationPayload.builder()
                .bookingId(bookingId).lat(17.4410).lng(78.3810)
                .clientSequence(11L).timestamp(t0 + 10_000L).accuracy(5.0).build();
        LocationPayload out2 = service.processLocationUpdate(bookingId, f2, "W-1");
        assertEquals(2L, out2.getSequenceNumber());
    }

    @Test
    void adaptiveUploadIntervalSwitchesFrom5sNormalTo3sNearDestination() throws Exception {
        String bookingId = "BK-CADENCE";
        String workerId = "W-CADENCE";
        Map<String, Object> assignment = Map.of(
                "bookingId", bookingId,
                "userId", workerId,
                "workerId", workerId,
                "status", "ON_THE_WAY",
                "trackingActive", true,
                "customerLat", 17.4500,
                "customerLng", 78.3800
        );
        ReflectionTestUtils.setField(service, "requireAssignment", true);
        when(valueOps.get("tracking:assignment:" + bookingId)).thenReturn(objectMapper.writeValueAsString(assignment));

        long now = System.currentTimeMillis();
        // Far away (~2.2 km south): should recommend 5000ms normal cadence
        LocationPayload far = LocationPayload.builder()
                .bookingId(bookingId).lat(17.4300).lng(78.3800).accuracy(5.0).timestamp(now - 60_000L).build();
        LocationPayload farOut = service.processLocationUpdate(bookingId, far, workerId);
        assertEquals(5000, farOut.getRecommendedUploadIntervalMs());
        assertEquals(6000, farOut.getRecommendedPollIntervalMs());
        assertTrue(farOut.getRecommendedAnimationMs() >= 600 && farOut.getRecommendedAnimationMs() <= 1000);

        // Near destination (~165m south, within 500m nearby radius, 60s elapsed => ~34 m/s plausible speed): 3000ms cadence
        ReflectionTestUtils.setField(service, "kalmanEnabled", false);
        LocationPayload near = LocationPayload.builder()
                .bookingId(bookingId).lat(17.4485).lng(78.3800).accuracy(5.0).timestamp(now).build();
        LocationPayload nearOut = service.processLocationUpdate(bookingId, near, workerId);
        assertEquals(3000, nearOut.getRecommendedUploadIntervalMs());
    }

    @Test
    void persistentOfflineBufferBatchReplaysInOrderAndBroadcastsOnce() {
        String bookingId = "BK-OFFLINE-BUF";
        long base = System.currentTimeMillis() - 25_000L;

        // Out-of-order buffered fixes uploaded after worker internet reconnects
        LocationPayload p3 = LocationPayload.builder().lat(17.4430).lng(78.3800).clientSequence(3L).timestamp(base + 10_000L).accuracy(6.0).build();
        LocationPayload p1 = LocationPayload.builder().lat(17.4410).lng(78.3800).clientSequence(1L).timestamp(base).accuracy(6.0).build();
        LocationPayload p2 = LocationPayload.builder().lat(17.4420).lng(78.3800).clientSequence(2L).timestamp(base + 5_000L).accuracy(6.0).build();

        Map<String, Object> summary = service.processLocationBatch(bookingId, List.of(p3, p1, p2), "W-BUF");
        assertEquals(3, summary.get("acceptedCount"));
        assertEquals(3, service.getRecentHistory(bookingId).size());
        // Only the final/newest fix should be broadcast on WebSocket to prevent rapid marker replay jumps
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/tracking/" + bookingId), any(LocationPayload.class));
    }

    @Test
    void gpsWatchdogDetects9sMissingUpdateAnd30sStaleLocation() {
        String bookingId = "BK-WATCHDOG";
        long t0 = System.currentTimeMillis() - 35_000L;
        LocationPayload fix = LocationPayload.builder()
                .bookingId(bookingId).lat(17.4400).lng(78.3800).accuracy(5.0).timestamp(t0).build();
        LocationPayload saved = service.processLocationUpdate(bookingId, fix, "W-WATCH");
        // Backdate serverTimestamp to simulate 10 seconds without updates first, then 31 seconds
        saved.setServerTimestamp(t0 + 25_000L); // 10s ago relative to now

        GpsTrackingWatchdog watchdog = new GpsTrackingWatchdog(service, trackingMetrics, true, 9L, 30L);
        long now = t0 + 35_000L;
        watchdog.scanAt(now);

        assertEquals(1.0, meterRegistry.get("homeease.tracking.watchdog.missing_updates").counter().count());
        verify(messagingTemplate, atLeastOnce()).convertAndSend(eq("/topic/worker/W-WATCH/tracking"), any(Map.class));

        // Advance past 30s stale threshold relative to current wall clock
        saved.setServerTimestamp(System.currentTimeMillis() - 32_000L);
        watchdog.scanAt(System.currentTimeMillis());
        assertEquals(1.0, meterRegistry.get("homeease.tracking.watchdog.stale_warnings").counter().count());
        assertTrue(Boolean.TRUE.equals(service.getLatestLocation(bookingId).getStale()));
    }

    @Test
    void gpsDisabledNotifiesWorkerAndShowsStaleStatusToCustomer() {
        String bookingId = "BK-GPS-OFF";
        LocationPayload fix = LocationPayload.builder()
                .bookingId(bookingId).lat(17.4400).lng(78.3800).accuracy(5.0).timestamp(System.currentTimeMillis()).build();
        service.processLocationUpdate(bookingId, fix, "W-GPS");
        clearInvocations(messagingTemplate);

        Map<String, Object> res = service.reportDeviceGpsStatus(bookingId, "GPS_DISABLED", "W-GPS");
        assertEquals("GPS_DISABLED", res.get("deviceGpsState"));
        assertEquals(Boolean.TRUE, res.get("stale"));

        // Worker notified to re-enable GPS
        verify(messagingTemplate).convertAndSend(eq("/topic/worker/W-GPS/tracking"), any(Map.class));
        // Customer immediately notified of stale status
        ArgumentCaptor<LocationPayload> customerMsg = ArgumentCaptor.forClass(LocationPayload.class);
        verify(messagingTemplate).convertAndSend(eq("/topic/tracking/" + bookingId), customerMsg.capture());
        assertTrue(Boolean.TRUE.equals(customerMsg.getValue().getStale()));
        assertEquals("GPS_DISABLED", customerMsg.getValue().getDeviceGpsState());
    }

    @Test
    void controlSignalResetsStateOnWorkerReassignmentAndCancellation() {
        String bookingId = "BK-CTRL";
        LocationPayload fix = LocationPayload.builder()
                .bookingId(bookingId).lat(17.4400).lng(78.3800).clientSequence(5L)
                .timestamp(System.currentTimeMillis()).accuracy(5.0).build();
        service.processLocationUpdate(bookingId, fix, "W-OLD");
        assertNotNull(service.getLatestLocation(bookingId));

        service.handleControlSignal("{\"bookingId\":\"" + bookingId + "\",\"action\":\"REASSIGNED\"}");
        assertNull(service.getLatestLocation(bookingId), "Reassignment control signal must evict previous worker L1 state");
    }

    @Test
    void geoSignalQueueDeduplicatesRepeatedWorkerBurstsWithoutDrops() {
        long baseTs = System.currentTimeMillis() - 25_000L;
        for (int round = 1; round <= 6; round++) {
            for (int w = 0; w < 1000; w++) {
                String bookingId = "BK-BURST-" + w;
                String workerId = "W-BURST-" + w;
                LocationPayload fix = LocationPayload.builder()
                        .bookingId(bookingId)
                        .lat(17.4400 + (w % 40) * 0.001 + round * 0.0001)
                        .lng(78.3700 + (w / 40) * 0.001 + round * 0.0001)
                        .accuracy(5.0)
                        .speed(5.0)
                        .clientSequence((long) round)
                        .timestamp(baseTs + round * 3_000L)
                        .build();
                service.processLocationUpdate(bookingId, fix, workerId);
            }
        }
        assertEquals(0L, service.getDroppedEventsCount(),
                "Coalesced GEO queue must deduplicate worker keys so 1,000-worker bursts never overflow");
    }
}
