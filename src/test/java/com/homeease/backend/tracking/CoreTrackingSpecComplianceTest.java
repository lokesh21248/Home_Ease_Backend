package com.homeease.backend.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.config.TrackingResilienceConfig;
import com.homeease.backend.dto.BookingRouteResponse;
import com.homeease.backend.dto.TrackingDto.LocationUpdateResult;
import com.homeease.backend.dto.WorkerDto.LocationUpdateRequest;
import com.homeease.backend.exception.RoutingException;
import com.homeease.backend.exception.RoutingException.Code;
import com.homeease.backend.exception.TrackingApiException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.routing.BookingRouteContextLoader;
import com.homeease.backend.routing.BookingRouteService;
import com.homeease.backend.routing.ComputedRoute;
import com.homeease.backend.routing.GoogleRoutesClient;
import com.homeease.backend.routing.PolylineCodec;
import com.homeease.backend.routing.RouteContext;
import com.homeease.backend.routing.RouteRefreshReason;
import com.homeease.backend.service.FcmNotificationService;
import com.homeease.backend.service.TrackingService;
import com.homeease.backend.service.WorkerService;
import com.homeease.backend.tracking.TrackingBookingLoader.BookingFacts;
import com.homeease.backend.tracking.TrackingPhaseResolver.DeviceGpsState;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class CoreTrackingSpecComplianceTest {

    private RedisTemplate<String, String> redisTemplate;
    private ValueOperations<String, String> valueOps;
    private SimpMessagingTemplate messagingTemplate;
    private BookingRepository bookingRepository;
    private WorkerRepository workerRepository;
    private WorkerService workerService;
    private FcmNotificationService fcmService;
    private SimpleMeterRegistry meterRegistry;
    private TrackingMetrics trackingMetrics;
    private TrackingService trackingService;

    private final Map<String, String> redisStore = new HashMap<>();
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    private UUID bookingId;
    private UUID customerId;
    private UUID worker1UserId;
    private UUID worker1EntityId;
    private UUID worker2UserId;
    private UUID worker2EntityId;
    private Booking booking;

    @BeforeEach
    void setUp() {
        redisStore.clear();
        redisTemplate = mock(RedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        messagingTemplate = mock(SimpMessagingTemplate.class);
        bookingRepository = mock(BookingRepository.class);
        workerRepository = mock(WorkerRepository.class);
        workerService = mock(WorkerService.class);
        fcmService = mock(FcmNotificationService.class);

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(inv -> redisStore.get(inv.<String>getArgument(0)));
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any());
        when(redisTemplate.delete(anyString())).thenAnswer(inv -> redisStore.remove(inv.<String>getArgument(0)) != null);

        meterRegistry = new SimpleMeterRegistry();
        trackingMetrics = new TrackingMetrics(meterRegistry);
        TrackingResilienceConfig resCfg = new TrackingResilienceConfig();
        CircuitBreakerRegistry cbRegistry = resCfg.coreTrackingCircuitBreakerRegistry(50f, 20L, 60f, 10L, meterRegistry);

        ObjectProvider<FcmNotificationService> fcmProvider = mock(ObjectProvider.class);
        when(fcmProvider.getIfAvailable()).thenReturn(fcmService);

        trackingService = new TrackingService(
                redisTemplate, objectMapper, messagingTemplate, bookingRepository, workerRepository, workerService);
        trackingService.setExtendedDependencies(trackingMetrics, cbRegistry, null, fcmProvider, new DeviceStatusStore(redisTemplate));

        bookingId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        worker1UserId = UUID.randomUUID();
        worker1EntityId = UUID.randomUUID();
        worker2UserId = UUID.randomUUID();
        worker2EntityId = UUID.randomUUID();

        User customer = User.builder().userId(customerId).fullName("Customer").build();
        User w1User = User.builder().userId(worker1UserId).fullName("Worker One").build();
        Worker w1 = Worker.builder().workerId(worker1EntityId).user(w1User).build();

        booking = Booking.builder()
                .bookingId(bookingId)
                .user(customer)
                .worker(w1)
                .userLat(17.4500)
                .userLng(78.3800)
                .status(BookingStage.ON_THE_WAY)
                .build();
        when(bookingRepository.findById(bookingId)).thenReturn(Optional.of(booking));
    }

    @Test
    @DisplayName("Google Routes unavailable -> preserves last valid route and marks ETA unavailable/stale without hammering provider")
    void googleRoutesUnavailablePreservesLastValidRouteAndMarksEtaStale() throws Exception {
        BookingRouteContextLoader loader = mock(BookingRouteContextLoader.class);
        GoogleRoutesClient provider = mock(GoogleRoutesClient.class);
        long[] nowHolder = { 1_800_000_000_000L };
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId z) { return this; }
            @Override public long millis() { return nowHolder[0]; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowHolder[0]); }
        };

        TrackingResilienceConfig resCfg = new TrackingResilienceConfig();
        CircuitBreakerRegistry cbReg = resCfg.coreTrackingCircuitBreakerRegistry(50f, 20L, 60f, 10L, meterRegistry);
        RetryRegistry retryReg = resCfg.coreTrackingRetryRegistry(meterRegistry);

        BookingRouteService routeService = objectMapperRouteService(loader, provider, clock);
        routeService.setResilienceAndMetrics(cbReg, retryReg, trackingMetrics);

        when(loader.load(bookingId)).thenReturn(Optional.of(
                new RouteContext(bookingId, BookingStage.ON_THE_WAY, customerId, worker1UserId, worker1EntityId, 17.5014, 78.5390)));
        redisStore.put("tracking:booking:" + bookingId,
                "{\"bookingId\":\"" + bookingId + "\",\"lat\":17.4600,\"lng\":78.5100,\"timestamp\":" + nowHolder[0]
                        + ",\"serverTimestamp\":" + nowHolder[0] + ",\"trackingActive\":true}");

        String poly = PolylineCodec.encode(List.of(new double[]{17.4600, 78.5100}, new double[]{17.5014, 78.5390}));
        ComputedRoute goodRoute = new ComputedRoute(poly, 5100, 840, 790L);
        when(provider.computeRoute(anyDouble(), anyDouble(), anyDouble(), anyDouble())).thenReturn(goodRoute);

        // 1. Initial route succeeds
        BookingRouteResponse initial = routeService.getRoute(bookingId, customerId, false, RouteRefreshReason.INITIAL);
        assertThat(initial.found()).isTrue();
        assertThat(initial.polyline()).isEqualTo(poly);
        assertThat(initial.stale()).isNull();

        // 2. Worker moves 1.2 km after 30s, and Google Routes goes down (503/502)
        nowHolder[0] += 30_000L;
        redisStore.put("tracking:booking:" + bookingId,
                "{\"bookingId\":\"" + bookingId + "\",\"lat\":17.4710,\"lng\":78.5200,\"timestamp\":" + nowHolder[0]
                        + ",\"serverTimestamp\":" + nowHolder[0] + ",\"trackingActive\":true}");
        doThrow(new RoutingException(Code.ROUTING_PROVIDER_ERROR, "Google Routes 503", 20))
                .when(provider).computeRoute(anyDouble(), anyDouble(), anyDouble(), anyDouble());

        BookingRouteResponse fallback = routeService.getRoute(bookingId, customerId, false, RouteRefreshReason.PERIODIC);
        assertThat(fallback.found()).isTrue();
        assertThat(fallback.polyline()).as("last valid route polyline preserved").isEqualTo(poly);
        assertThat(fallback.stale()).isTrue();
        assertThat(fallback.etaAvailable()).isFalse();
        assertThat(fallback.etaStale()).isTrue();
        assertThat(meterRegistry.get("homeease.tracking.routes.stale_fallback").counter().count()).isEqualTo(1.0);

        // 3. Repeated customer call 5s later serves preserved route from negative-backoff cache without hammering Google
        clearInvocations(provider);
        nowHolder[0] += 5_000L;
        BookingRouteResponse duringBackoff = routeService.getRoute(bookingId, customerId, false, RouteRefreshReason.PERIODIC);
        assertThat(duringBackoff.stale()).isTrue();
        assertThat(duringBackoff.etaAvailable()).isFalse();
        verify(provider, never()).computeRoute(anyDouble(), anyDouble(), anyDouble(), anyDouble());
    }

    private BookingRouteService objectMapperRouteService(
            BookingRouteContextLoader loader, GoogleRoutesClient provider, Clock clock) throws Exception {
        var ctor = BookingRouteService.class.getDeclaredConstructor(
                BookingRouteContextLoader.class, RedisTemplate.class, ObjectMapper.class,
                GoogleRoutesClient.class, Clock.class, long.class, long.class, long.class, double.class, long.class, long.class);
        ctor.setAccessible(true);
        return ctor.newInstance(loader, redisTemplate, objectMapper, provider, clock, 20L, 8L, 60L, 60.0, 120L, 20L);
    }

    @Test
    @DisplayName("Redis temporarily unavailable -> retries and throws 503 TRACKING_PERSISTENCE_UNAVAILABLE without falsely acknowledging")
    void redisOutageRetriesAndNeverFalselyAcknowledgesStorage() {
        trackingService.createTrackingSession(booking);
        trackingService.startTravelling(bookingId, worker1UserId);
        clearInvocations(messagingTemplate);

        // Simulate Redis outage during coordinate write
        doThrow(new QueryTimeoutException("Redis write timed out"))
                .when(valueOps).set(startsWith(TrackingService.REDIS_HOMEEASE_LOCATION_PREFIX), anyString(), any());

        LocationUpdateRequest fix = LocationUpdateRequest.builder()
                .bookingId(bookingId.toString())
                .lat(17.4410).lng(78.3800).accuracy(6.0).timestamp(System.currentTimeMillis())
                .build();

        assertThatThrownBy(() -> trackingService.updateWorkerLocation(bookingId, worker1UserId, fix))
                .isInstanceOfSatisfying(TrackingApiException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE);
                    assertThat(ex.isRetryable()).isTrue();
                });

        // Verify 3 bounded attempts were made and NO false WebSocket broadcast occurred
        verify(valueOps, times(3)).set(startsWith(TrackingService.REDIS_HOMEEASE_LOCATION_PREFIX), anyString(), any());
        verify(messagingTemplate, never()).convertAndSend(eq("/topic/tracking/" + bookingId), any(Object.class));
    }

    @Test
    @DisplayName("Worker reassignment -> resets tracking state, rejects old worker updates, and accepts new worker cleanly")
    void workerReassignmentRejectsOldWorkerAndResetsTrackingState() {
        trackingService.createTrackingSession(booking);
        trackingService.startTravelling(bookingId, worker1UserId);

        long t0 = System.currentTimeMillis() - 10_000L;
        LocationUpdateResult r1 = trackingService.updateWorkerLocation(bookingId, worker1UserId,
                LocationUpdateRequest.builder().lat(17.4300).lng(78.3800).accuracy(5.0)
                        .clientSequence(7L).timestamp(t0).build());
        assertThat(r1.isSuccess()).isTrue();
        assertThat(r1.getSequenceNumber()).isEqualTo(1L);

        // Reassign booking from Worker 1 to Worker 2
        trackingService.resetForReassignment(bookingId);
        assertThat(redisStore.get(TrackingService.REDIS_BOOKING_PREFIX + bookingId)).isNull();
        assertThat(redisStore.get(TrackingService.REDIS_SESSION_PREFIX + bookingId)).isNull();

        User w2User = User.builder().userId(worker2UserId).fullName("Worker Two").build();
        Worker w2 = Worker.builder().workerId(worker2EntityId).user(w2User).build();
        booking.setWorker(w2);
        booking.setStatus(BookingStage.ON_THE_WAY);

        trackingService.createTrackingSession(booking);
        trackingService.startTravelling(bookingId, worker2UserId);

        // Old worker tries to send a GPS fix -> MUST be rejected with SecurityException!
        assertThatThrownBy(() -> trackingService.updateWorkerLocation(bookingId, worker1UserId,
                LocationUpdateRequest.builder().lat(17.4310).lng(78.3800).accuracy(5.0)
                        .clientSequence(8L).timestamp(t0 + 3_000L).build()))
                .isInstanceOf(SecurityException.class);

        // New worker sends clientSequence=1 -> MUST succeed and start clean at server sequence 1!
        LocationUpdateResult r2 = trackingService.updateWorkerLocation(bookingId, worker2UserId,
                LocationUpdateRequest.builder().lat(17.4450).lng(78.3800).accuracy(5.0)
                        .clientSequence(1L).timestamp(t0 + 4_000L).build());
        assertThat(r2.isSuccess()).isTrue();
        assertThat(r2.getSequenceNumber()).isEqualTo(1L);
    }

    @Test
    @DisplayName("Sequence, timestamp, and 50m accuracy validation reject bad/duplicate GPS fixes; adaptive cadence switches 5s -> 3s")
    void sequenceTimestampAccuracyAndAdaptiveCadence() {
        trackingService.createTrackingSession(booking);
        trackingService.startTravelling(bookingId, worker1UserId);
        long t0 = System.currentTimeMillis() - 75_000L;

        // 1. Accuracy > 50m rejected
        LocationUpdateResult poorAcc = trackingService.updateWorkerLocation(bookingId, worker1UserId,
                LocationUpdateRequest.builder().lat(17.4300).lng(78.3800).accuracy(65.0).timestamp(t0).build());
        assertThat(poorAcc.isSuccess()).isFalse();
        assertThat(poorAcc.getStatus()).isEqualTo("INVALID_ACCURACY");

        // 2. Valid far fix (> 500m from 17.4500, 78.3800) -> 5000ms normal upload cadence
        LocationUpdateResult far = trackingService.updateWorkerLocation(bookingId, worker1UserId,
                LocationUpdateRequest.builder().lat(17.4300).lng(78.3800).accuracy(8.0)
                        .clientSequence(1L).timestamp(t0).build());
        assertThat(far.isSuccess()).isTrue();
        assertThat(far.getRecommendedUploadIntervalMs()).isEqualTo(5000);

        // 3. Duplicate sequence rejected even with newer timestamp
        LocationUpdateResult dupSeq = trackingService.updateWorkerLocation(bookingId, worker1UserId,
                LocationUpdateRequest.builder().lat(17.4310).lng(78.3800).accuracy(8.0)
                        .clientSequence(1L).timestamp(t0 + 3_000L).build());
        assertThat(dupSeq.isSuccess()).isFalse();
        assertThat(dupSeq.getStatus()).isEqualTo("DUPLICATE_REJECTED");

        // 4. Backward timestamp rejected even with higher sequence
        LocationUpdateResult backTs = trackingService.updateWorkerLocation(bookingId, worker1UserId,
                LocationUpdateRequest.builder().lat(17.4310).lng(78.3800).accuracy(8.0)
                        .clientSequence(2L).timestamp(t0 - 1_000L).build());
        assertThat(backTs.isSuccess()).isFalse();
        assertThat(backTs.getStatus()).isEqualTo("DUPLICATE_REJECTED");

        // 5. Near destination (< 500m from 17.4500, 78.3800) -> 3000ms upload cadence
        // Step closer over 60s (~2km / 60s = 33.3 m/s < 55 m/s) so speed is plausible
        LocationUpdateResult near = trackingService.updateWorkerLocation(bookingId, worker1UserId,
                LocationUpdateRequest.builder().lat(17.4480).lng(78.3800).accuracy(8.0)
                        .clientSequence(2L).timestamp(t0 + 60_000L).build());
        assertThat(near.isSuccess()).isTrue();
        assertThat(near.getRecommendedUploadIntervalMs()).isEqualTo(3000);
    }

    @Test
    @DisplayName("GPS disabled -> notifies worker via WebSocket + FCM and broadcasts stale status to customer")
    void gpsDisabledNotifiesWorkerAndShowsStaleStatusToCustomer() {
        BookingFacts facts = new BookingFacts(
                bookingId, BookingStage.ON_THE_WAY, customerId, worker1UserId, worker1EntityId,
                "Worker One", "+919999999999", null, 4.9, 12, "Electrician", 17.4500, 78.3800);

        trackingService.onDeviceGpsStateReported(bookingId, DeviceGpsState.GPS_DISABLED, facts, worker1UserId);

        verify(fcmService).sendPushNotification(eq(worker1UserId), contains("Location Services"), anyString());
        verify(messagingTemplate).convertAndSend(eq("/topic/worker/" + worker1UserId + "/stream"), any(Map.class));
        verify(messagingTemplate).convertAndSend(eq("/topic/tracking/" + bookingId),
                argThat((Object ev) -> ev.toString().contains("TRACKING_STALE_WARNING") || ev instanceof com.homeease.backend.dto.TrackingDto.TrackingEventMessage msg && Boolean.TRUE.equals(msg.getStale())));
    }

    @Test
    @DisplayName("Core GPS Watchdog detects 9s missing update and 30s stale session")
    void coreWatchdogDetectsMissingUpdateAndStaleSession() {
        trackingService.createTrackingSession(booking);
        trackingService.startTravelling(bookingId, worker1UserId);
        long t0 = System.currentTimeMillis();
        trackingService.updateWorkerLocation(bookingId, worker1UserId,
                LocationUpdateRequest.builder().lat(17.4400).lng(78.3800).accuracy(6.0).timestamp(t0).build());
        clearInvocations(messagingTemplate);

        CoreGpsTrackingWatchdog watchdog = new CoreGpsTrackingWatchdog(
                trackingService, new LatestFixReader(redisTemplate, objectMapper), trackingMetrics, true, 9L, 30L);

        watchdog.scanAt(t0 + 10_000L);
        assertThat(meterRegistry.get("homeease.tracking.watchdog.missing_updates").counter().count()).isEqualTo(1.0);
        verify(messagingTemplate).convertAndSend(eq("/topic/worker/" + worker1UserId + "/tracking"), any(Map.class));

        watchdog.scanAt(t0 + 31_000L);
        assertThat(meterRegistry.get("homeease.tracking.watchdog.stale_warnings").counter().count()).isEqualTo(1.0);
        verify(messagingTemplate, atLeastOnce()).convertAndSend(eq("/topic/tracking/" + bookingId), any(Object.class));
    }

    @Test
    @DisplayName("Core GPS Watchdog skips scheduled scans when single-writer tracking service owns watchdog")
    void coreWatchdogSkipsScheduledScanUnderSingleWriter() {
        trackingService.createTrackingSession(booking);
        trackingService.startTravelling(bookingId, worker1UserId);
        long t0 = System.currentTimeMillis() - 40_000L;
        trackingService.updateWorkerLocation(bookingId, worker1UserId,
                LocationUpdateRequest.builder().lat(17.4400).lng(78.3800).accuracy(6.0).timestamp(t0).build());
        clearInvocations(messagingTemplate);

        CoreGpsTrackingWatchdog watchdog = new CoreGpsTrackingWatchdog(
                trackingService, new LatestFixReader(redisTemplate, objectMapper), trackingMetrics, true, 9L, 30L);
        org.springframework.test.util.ReflectionTestUtils.setField(watchdog, "singleWriterEnabled", true);

        watchdog.scanActiveSessions();
        verify(messagingTemplate, never()).convertAndSend(eq("/topic/tracking/" + bookingId), any(Object.class));
    }
}
