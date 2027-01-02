package com.homeease.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.config.TrackingResilienceConfig;
import com.homeease.backend.dto.TrackingDto.*;
import com.homeease.backend.dto.WorkerDto.LocationUpdateRequest;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.exception.TrackingApiException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.model.enums.TrackingSessionStatus;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.routing.BookingRouteService;
import com.homeease.backend.routing.GeoMath;
import com.homeease.backend.tracking.ArrivalDetectionService;
import com.homeease.backend.tracking.DeviceStatusStore;
import com.homeease.backend.tracking.GpsFix;
import com.homeease.backend.tracking.GpsKalmanFilter;
import com.homeease.backend.tracking.LocationHistoryRecorder;
import com.homeease.backend.tracking.RetryBackoffPolicy;
import com.homeease.backend.tracking.TrackingBookingLoader.BookingFacts;
import com.homeease.backend.tracking.TrackingMetrics;
import com.homeease.backend.tracking.TrackingPhaseResolver.DeviceGpsState;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class TrackingService {

    private static final Logger logger = LoggerFactory.getLogger(TrackingService.class);

    public static final String REDIS_SESSION_PREFIX = "tracking:session:";
    public static final String REDIS_BOOKING_PREFIX = "tracking:booking:";
    public static final String REDIS_ASSIGNMENT_PREFIX = "tracking:assignment:";
    public static final String REDIS_SEQ_PREFIX = "tracking:seq:";
    public static final String REDIS_DEVICE_PREFIX = "tracking:device:";
    public static final String REDIS_HOMEEASE_LOCATION_PREFIX = "homeease:tracking:";
    public static final String REDIS_HOMEEASE_LOCATION_SUFFIX = ":location";
    public static final String REDIS_HOMEEASE_ROUTE_SUFFIX = ":route";
    public static final String REDIS_CONTROL_CHANNEL = "tracking:control";

    private static final Duration SESSION_TTL = Duration.ofHours(4);
    private static final Duration LIVE_COORD_TTL = Duration.ofHours(2);
    private static final Duration ARRIVED_COORD_TTL = Duration.ofSeconds(120);
    private static final Duration HOMEEASE_LOCATION_TTL = Duration.ofSeconds(120);
    private static final int MAX_REDIS_PERSIST_ATTEMPTS = 3;
    private static final long[] REDIS_RETRY_SLEEP_MS = { 25L, 50L };

    // Per-booking state for Watchdog, monotonic sequences, and 2D Kalman smoothing
    private final ConcurrentHashMap<UUID, Long> sessionTickCounter = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> lastWorkerHeartbeatMap = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, AtomicLong> sequenceCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, GpsKalmanFilter> kalmanFilters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, TrackingSessionDto> activeWatchdogSessions = new ConcurrentHashMap<>();

    private LocationHistoryRecorder historyRecorder;
    private ArrivalDetectionService arrivalDetection;
    private TrackingMetrics trackingMetrics = TrackingMetrics.noop();
    private CircuitBreakerRegistry circuitBreakerRegistry;
    private ObjectProvider<BookingRouteService> routeServiceProvider;
    private ObjectProvider<FcmNotificationService> fcmServiceProvider;
    private DeviceStatusStore deviceStatusStore;

    @Autowired(required = false)
    public void setTrackingHooks(
            @Autowired(required = false) LocationHistoryRecorder historyRecorder,
            @Autowired(required = false) ArrivalDetectionService arrivalDetection) {
        this.historyRecorder = historyRecorder;
        this.arrivalDetection = arrivalDetection;
    }

    @Autowired(required = false)
    public void setExtendedDependencies(
            @Autowired(required = false) TrackingMetrics trackingMetrics,
            @Autowired(required = false) CircuitBreakerRegistry circuitBreakerRegistry,
            @Autowired(required = false) ObjectProvider<BookingRouteService> routeServiceProvider,
            @Autowired(required = false) ObjectProvider<FcmNotificationService> fcmServiceProvider,
            @Autowired(required = false) DeviceStatusStore deviceStatusStore) {
        if (trackingMetrics != null) {
            this.trackingMetrics = trackingMetrics;
        }
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.routeServiceProvider = routeServiceProvider;
        this.fcmServiceProvider = fcmServiceProvider;
        this.deviceStatusStore = deviceStatusStore;
    }

    @Value("${homeease.worker.presence.heartbeat-interval-seconds:15}")
    private int workerHeartbeatIntervalSeconds = 15;

    @Value("${homeease.tracking.max-accuracy-meters:50.0}")
    private double maxAccuracyMeters = 50.0;

    @Value("${homeease.tracking.kalman.enabled:true}")
    private boolean kalmanEnabled = true;

    @Value("${homeease.tracking.normal-upload-interval-ms:5000}")
    private int normalUploadIntervalMs = 5000;

    @Value("${homeease.tracking.near-destination-upload-interval-ms:3000}")
    private int nearDestinationUploadIntervalMs = 3000;

    @Value("${homeease.arrival.nearby-radius-meters:500}")
    private double nearbyRadiusMeters = 500.0;

    @Value("${homeease.tracking.freshness-target-seconds:10}")
    private long freshnessTargetSeconds = 10L;

    @Value("${homeease.tracking.live-window-seconds:30}")
    private long staleWarningSeconds = 30L;

    @Value("${homeease.tracking.rest-fallback-poll-ms:6000}")
    private int restFallbackPollMs = 6000;

    @Value("${homeease.tracking.marker-animation-min-ms:600}")
    private int markerAnimationMinMs = 600;

    @Value("${homeease.tracking.marker-animation-max-ms:1000}")
    private int markerAnimationMaxMs = 1000;

    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper objectMapper;
    private final SimpMessagingTemplate messagingTemplate;
    private final BookingRepository bookingRepository;
    private final WorkerRepository workerRepository;
    private final WorkerService workerService;

    @Autowired
    public TrackingService(
            RedisTemplate<String, String> redisTemplate,
            ObjectMapper objectMapper,
            SimpMessagingTemplate messagingTemplate,
            BookingRepository bookingRepository,
            WorkerRepository workerRepository,
            WorkerService workerService) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.objectMapper.findAndRegisterModules();
        this.messagingTemplate = messagingTemplate;
        this.bookingRepository = bookingRepository;
        this.workerRepository = workerRepository;
        this.workerService = workerService;
    }

    @PostConstruct
    void initMetrics() {
        trackingMetrics.bindActiveSessionsGauge(activeWatchdogSessions::size);
    }

    /**
     * Initializes or returns an existing tracking session when a booking is accepted.
     * If a previous session belonged to a reassigned worker or was STOPPED, resets cleanly for the new worker.
     */
    public TrackingSessionDto createTrackingSession(Booking booking) {
        if (booking == null)
            return null;
        if (booking.getBookingType() == BookingType.SCHEDULED) {
            logger.debug("Skipping tracking session creation for SCHEDULED booking {}", booking.getBookingId());
            return null;
        }
        UUID bookingId = booking.getBookingId();

        UUID workerUserId = (booking.getWorker() != null && booking.getWorker().getUser() != null)
                ? booking.getWorker().getUser().getUserId()
                : null;
        UUID customerUserId = (booking.getUser() != null) ? booking.getUser().getUserId() : null;

        TrackingSessionDto existing = getSession(bookingId);
        if (existing != null) {
            boolean sameWorker = Objects.equals(existing.getWorkerUserId(), workerUserId);
            boolean reusable = existing.getStatus() != TrackingSessionStatus.STOPPED && sameWorker;
            if (reusable) {
                return existing;
            }
            // Worker changed (reassignment) or previous session stopped: reset per-booking tracking state
            clearLocalTrackingState(bookingId);
        }

        TrackingSessionDto session = TrackingSessionDto.builder()
                .sessionId(UUID.randomUUID().toString())
                .bookingId(bookingId)
                .workerUserId(workerUserId)
                .customerUserId(customerUserId)
                .status(TrackingSessionStatus.CREATED)
                .trackingActive(false)
                .createdAt(Instant.now())
                .build();

        saveSession(session, SESSION_TTL);
        updateAssignmentKey(bookingId, "ACCEPTED", false);

        logger.info("Initialized tracking session {} for booking {}", session.getSessionId(), bookingId);
        return session;
    }

    public TrackingSessionDto startTravelling(UUID bookingId, UUID workerUserId) {
        Booking bookingCheck = bookingRepository.findById(bookingId).orElse(null);
        if (bookingCheck != null && bookingCheck.getBookingType() == BookingType.SCHEDULED) {
            throw new TrackingApiException(TrackingApiException.Code.INVALID_BOOKING_STATE,
                    "Live tracking is disabled for scheduled bookings.");
        }
        TrackingSessionDto session = getSession(bookingId);
        if (session == null) {
            if (bookingCheck != null) {
                session = createTrackingSession(bookingCheck);
            }
        }

        if (session == null) {
            throw new ResourceNotFoundException("Tracking session not found for booking: " + bookingId);
        }

        validateWorkerOwnership(session, workerUserId);
        ensureAssignmentIdentity(bookingId);

        session.setStatus(TrackingSessionStatus.ACTIVE);
        session.setTrackingActive(true);
        session.setStartedAt(Instant.now());
        session.setLastServerTimestamp(System.currentTimeMillis());
        saveSession(session, SESSION_TTL);
        updateAssignmentKey(bookingId, "ON_THE_WAY", true);
        activeWatchdogSessions.put(bookingId, session);

        TrackingEventMessage event = TrackingEventMessage.builder()
                .type("WORKER_ON_THE_WAY")
                .bookingId(bookingId.toString())
                .status("ON_THE_WAY")
                .trackingStatus(TrackingSessionStatus.ACTIVE.name())
                .trackingActive(true)
                .recommendedUploadIntervalMs(normalUploadIntervalMs)
                .recommendedPollIntervalMs(restFallbackPollMs)
                .message("Service partner is travelling to your location.")
                .timestamp(System.currentTimeMillis())
                .build();

        broadcastTrackingEvent(bookingId, session.getCustomerUserId(), event);
        logger.info("Tracking session {} for booking {} is now ACTIVE", session.getSessionId(), bookingId);
        return session;
    }

    /**
     * Replays a worker's persistent offline GPS buffer after cellular reconnection.
     * Sorts fixes by sequence and timestamp, records breadcrumbs, rejects duplicates/stale fixes,
     * and broadcasts only the newest accepted position.
     */
    public Map<String, Object> updateWorkerLocationBatch(UUID bookingId, UUID workerUserId,
            List<LocationUpdateRequest> fixes) {
        if (bookingId == null) {
            throw new IllegalArgumentException("bookingId is required");
        }
        if (fixes == null || fixes.isEmpty()) {
            throw new IllegalArgumentException("fixes batch cannot be empty");
        }
        if (fixes.size() > 120) {
            throw new IllegalArgumentException("fixes batch exceeds maximum of 120 buffered points");
        }
        Booking batchBooking = bookingRepository.findById(bookingId).orElse(null);
        if (batchBooking != null && batchBooking.getBookingType() == BookingType.SCHEDULED) {
            throw new TrackingApiException(TrackingApiException.Code.INVALID_BOOKING_STATE,
                    "Live tracking is disabled for scheduled bookings.");
        }

        List<LocationUpdateRequest> sorted = new ArrayList<>(fixes);
        sorted.removeIf(Objects::isNull);
        sorted.sort((a, b) -> {
            if (a.getClientSequence() != null && b.getClientSequence() != null
                    && !a.getClientSequence().equals(b.getClientSequence())) {
                return Long.compare(a.getClientSequence(), b.getClientSequence());
            }
            long tsA = a.getTimestamp() != null ? a.getTimestamp() : 0L;
            long tsB = b.getTimestamp() != null ? b.getTimestamp() : 0L;
            return Long.compare(tsA, tsB);
        });

        int accepted = 0;
        int rejected = 0;
        LocationUpdateResult lastAccepted = null;
        for (int i = 0; i < sorted.size(); i++) {
            boolean isFinal = (i == sorted.size() - 1);
            LocationUpdateResult res = updateWorkerLocationInternal(bookingId, workerUserId, sorted.get(i), isFinal);
            if (res.isSuccess() && res.getSequenceNumber() != null) {
                accepted++;
                lastAccepted = res;
            } else {
                rejected++;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bookingId", bookingId);
        out.put("receivedCount", fixes.size());
        out.put("acceptedCount", accepted);
        out.put("rejectedCount", rejected);
        out.put("latest", lastAccepted != null ? lastAccepted : getLatestLocation(bookingId));
        return out;
    }

    public LocationUpdateResult updateWorkerLocation(UUID bookingId, UUID workerUserId, LocationUpdateRequest req) {
        return updateWorkerLocationInternal(bookingId, workerUserId, req, true);
    }

    private LocationUpdateResult updateWorkerLocationInternal(UUID bookingId, UUID workerUserId,
            LocationUpdateRequest req, boolean broadcastWs) {
        long ingestStartMs = System.currentTimeMillis();
        if (req == null || !GeoMath.isUsableCoordinate(req.getLat(), req.getLng())) {
            trackingMetrics.recordRejected("invalid_coordinates");
            throw new TrackingApiException(TrackingApiException.Code.INVALID_GPS_FIX,
                    "Valid non-zero GPS coordinates within [-90..90, -180..180] are required.");
        }

        // Enforce maximum GPS accuracy radius = 50 metres
        if (req.getAccuracy() != null
                && (!Double.isFinite(req.getAccuracy()) || req.getAccuracy() < 0.0 || req.getAccuracy() > maxAccuracyMeters)) {
            trackingMetrics.recordRejected("accuracy_exceeded");
            return LocationUpdateResult.builder()
                    .success(false)
                    .status("INVALID_ACCURACY")
                    .trackingActive(true)
                    .message(String.format(Locale.US,
                            "GPS accuracy %.1fm is invalid or exceeds maximum allowed %.1fm",
                            req.getAccuracy(), maxAccuracyMeters))
                    .build();
        }

        TrackingSessionDto session = getSession(bookingId);
        Booking booking = bookingRepository.findById(bookingId).orElse(null);
        if (booking != null && booking.getBookingType() == BookingType.SCHEDULED) {
            return LocationUpdateResult.builder()
                    .success(false)
                    .status("SCHEDULED_NO_TRACKING")
                    .trackingActive(false)
                    .message("Live tracking is disabled for scheduled bookings.")
                    .build();
        }
        if (session == null) {
            if (booking != null && (booking.getStatus() == BookingStage.ON_THE_WAY
                    || booking.getStatus() == BookingStage.ACCEPTED)) {
                session = createTrackingSession(booking);
                session.setStatus(TrackingSessionStatus.ACTIVE);
                session.setTrackingActive(true);
                session.setStartedAt(Instant.now());
                saveSession(session, SESSION_TTL);
            }
        }

        if (session == null) {
            return LocationUpdateResult.builder()
                    .success(false)
                    .status("NOT_FOUND")
                    .trackingActive(false)
                    .message("No tracking session found for booking " + bookingId)
                    .build();
        }

        if (session.getStatus() == TrackingSessionStatus.ARRIVED
                || session.getStatus() == TrackingSessionStatus.STOPPED) {
            trackingMetrics.recordRejected("inactive");
            logger.warn("Rejected GPS upload for booking {}: tracking session is {}", bookingId, session.getStatus());
            return LocationUpdateResult.builder()
                    .success(false)
                    .status(session.getStatus().name())
                    .trackingActive(false)
                    .message("Tracking session is " + session.getStatus() + ". GPS uploads rejected.")
                    .build();
        }

        validateWorkerOwnership(session, workerUserId);

        long nowMs = System.currentTimeMillis();
        long coordTime = (req.getTimestamp() != null && req.getTimestamp() > 0)
                ? Math.min(req.getTimestamp(), nowMs + 5000L)
                : nowMs;

        // Stale timestamp validation (drop older than 2 minutes)
        if (nowMs - coordTime > 120_000L) {
            trackingMetrics.recordRejected("stale_timestamp");
            logger.debug("Dropped stale GPS frame (age {} ms) for booking {}", nowMs - coordTime, bookingId);
            return LocationUpdateResult.builder()
                    .success(true)
                    .status(session.getStatus().name())
                    .trackingActive(true)
                    .message("Stale coordinate ignored")
                    .build();
        }

        // Sequence validation: reject duplicate or backward client sequence numbers
        if (req.getClientSequence() != null && session.getLastClientSequence() != null
                && req.getClientSequence() <= session.getLastClientSequence()) {
            trackingMetrics.recordRejected("duplicate_sequence");
            logger.debug("Rejected duplicate/backward clientSequence {} (last={}) for booking {}",
                    req.getClientSequence(), session.getLastClientSequence(), bookingId);
            return LocationUpdateResult.builder()
                    .success(false)
                    .status("DUPLICATE_REJECTED")
                    .trackingActive(true)
                    .sequenceNumber(session.getLastSequenceNumber())
                    .message("Duplicate or out-of-order GPS sequence rejected")
                    .build();
        }

        // Timestamp monotonic ordering & teleportation guard: prevent duplicate and backward movement
        if (session.getLastTimestamp() != null && req.getTimestamp() != null) {
            if (coordTime <= session.getLastTimestamp()) {
                trackingMetrics.recordRejected("duplicate_timestamp");
                logger.debug("Rejected duplicate/backward GPS timestamp {} (last={}) for booking {}",
                        coordTime, session.getLastTimestamp(), bookingId);
                return LocationUpdateResult.builder()
                        .success(false)
                        .status("DUPLICATE_REJECTED")
                        .trackingActive(true)
                        .sequenceNumber(session.getLastSequenceNumber())
                        .message("Duplicate or older GPS timestamp rejected")
                        .build();
            }
            double prevRawLat = session.getLastRawLat() != null ? session.getLastRawLat()
                    : (session.getLastLat() != null ? session.getLastLat() : req.getLat());
            double prevRawLng = session.getLastRawLng() != null ? session.getLastRawLng()
                    : (session.getLastLng() != null ? session.getLastLng() : req.getLng());
            long dtMs = coordTime - session.getLastTimestamp();
            if (dtMs > 0 && dtMs < 300_000L) {
                double distMeters = GeoMath.haversineMeters(prevRawLat, prevRawLng, req.getLat(), req.getLng());
                double speedMps = distMeters / (dtMs / 1000.0);
                if (distMeters > 300.0 && speedMps > 55.0) {
                    trackingMetrics.recordRejected("teleport");
                    return LocationUpdateResult.builder()
                            .success(false)
                            .status("TELEPORT_REJECTED")
                            .trackingActive(true)
                            .sequenceNumber(session.getLastSequenceNumber())
                            .message("Impossible GPS jump rejected")
                            .build();
                }
            }
        }

        // Apply 2D Kalman Filter for noisy GPS fixes (when accuracy > 10m) to eliminate marker shaking
        double rawLat = req.getLat();
        double rawLng = req.getLng();
        double smoothedLat = rawLat;
        double smoothedLng = rawLng;
        double kalmanAdj = 0.0;
        if (kalmanEnabled) {
            GpsKalmanFilter filter = kalmanFilters.computeIfAbsent(bookingId, k -> new GpsKalmanFilter(5.0));
            // Use crisp measurement noise when GPS HDOP is tight (<=10m) so geofence transitions have zero lag,
            // and full variance when GPS is noisy (10..50m) to suppress marker shaking.
            Double effectiveSigma = (req.getAccuracy() != null && req.getAccuracy() > 10.0)
                    ? req.getAccuracy()
                    : 1.5;
            GpsKalmanFilter.FilteredFix filtered = filter.filter(rawLat, rawLng, effectiveSigma, coordTime);
            if (req.getAccuracy() != null && req.getAccuracy() > 10.0) {
                smoothedLat = filtered.lat();
                smoothedLng = filtered.lng();
                kalmanAdj = filtered.adjustmentMeters();
            }
        }

        // Monotonic server sequence number per booking
        AtomicLong seqCounter = sequenceCounters.computeIfAbsent(bookingId, k -> new AtomicLong(0L));
        long seqFloor = session.getLastSequenceNumber() != null ? session.getLastSequenceNumber() : 0L;
        seqCounter.updateAndGet(cur -> Math.max(cur, seqFloor));
        long seq = seqCounter.incrementAndGet();

        // Adaptive upload cadence (5s normal / 3s near destination) & marker animation (600-1000ms)
        if (booking == null) {
            booking = bookingRepository.findById(bookingId).orElse(null);
        }
        boolean nearDest = booking != null && GeoMath.isUsableCoordinate(booking.getUserLat(), booking.getUserLng())
                && GeoMath.haversineMeters(smoothedLat, smoothedLng, booking.getUserLat(), booking.getUserLng()) <= nearbyRadiusMeters;
        int recommendedUploadMs = nearDest ? nearDestinationUploadIntervalMs : normalUploadIntervalMs;
        int recommendedAnimMs = Math.max(markerAnimationMinMs,
                Math.min(markerAnimationMaxMs, nearDest ? 650 : 850));
        long fixAgeMs = Math.max(0L, nowMs - coordTime);
        boolean isFresh = fixAgeMs <= freshnessTargetSeconds * 1000L;
        boolean isStale = fixAgeMs > staleWarningSeconds * 1000L;

        Map<String, Object> coordMap = new LinkedHashMap<>();
        coordMap.put("bookingId", bookingId.toString());
        coordMap.put("workerId", session.getWorkerUserId() != null ? session.getWorkerUserId().toString()
                : (workerUserId != null ? workerUserId.toString() : null));
        coordMap.put("lat", smoothedLat);
        coordMap.put("lng", smoothedLng);
        coordMap.put("latitude", smoothedLat);
        coordMap.put("longitude", smoothedLng);
        coordMap.put("bearing", req.getBearing() != null ? req.getBearing() : 0.0);
        coordMap.put("heading", req.getBearing() != null ? req.getBearing() : 0.0);
        coordMap.put("speed", req.getSpeed() != null ? req.getSpeed() : 0.0);
        coordMap.put("accuracy", req.getAccuracy() != null ? req.getAccuracy() : 5.0);
        coordMap.put("timestamp", coordTime);
        coordMap.put("serverTimestamp", nowMs);
        coordMap.put("sequenceNumber", seq);
        if (req.getClientSequence() != null) {
            coordMap.put("clientSequence", req.getClientSequence());
        }
        coordMap.put("trackingActive", true);
        coordMap.put("fresh", isFresh);
        coordMap.put("stale", isStale);
        coordMap.put("recommendedUploadIntervalMs", recommendedUploadMs);
        coordMap.put("recommendedPollIntervalMs", restFallbackPollMs);
        coordMap.put("recommendedAnimationMs", recommendedAnimMs);
        coordMap.put("status", "ACTIVE");

        // Durable Redis storage with retry & circuit breaker: NEVER falsely acknowledge storage on Redis failure!
        long persistStartMs = System.currentTimeMillis();
        persistCoordinateToRedisOrThrow(bookingId, seq, coordMap);
        long persistLatencyMs = System.currentTimeMillis() - persistStartMs;

        // Update session metadata after durable Redis coordinate save
        session.setLastLat(smoothedLat);
        session.setLastLng(smoothedLng);
        session.setLastRawLat(rawLat);
        session.setLastRawLng(rawLng);
        if (req.getBearing() != null)
            session.setBearing(req.getBearing());
        if (req.getSpeed() != null)
            session.setSpeed(req.getSpeed());
        if (req.getAccuracy() != null)
            session.setAccuracy(req.getAccuracy());
        session.setLastTimestamp(coordTime);
        session.setLastServerTimestamp(nowMs);
        session.setLastSequenceNumber(seq);
        if (req.getClientSequence() != null) {
            session.setLastClientSequence(req.getClientSequence());
        }
        activeWatchdogSessions.put(bookingId, session);

        long ticks = sessionTickCounter.compute(bookingId, (k, v) -> v == null ? 1L : v + 1L);
        if (ticks == 1L || ticks % 10 == 0) {
            saveSession(session, SESSION_TTL);
        }

        if (deviceStatusStore != null) {
            deviceStatusStore.report(bookingId, DeviceGpsState.OK);
        }

        // Broadcast WORKER_LOCATION_UPDATED via WebSockets to customer app
        if (broadcastWs) {
            TrackingEventMessage event = TrackingEventMessage.builder()
                    .type("WORKER_LOCATION_UPDATED")
                    .bookingId(bookingId.toString())
                    .status("ON_THE_WAY")
                    .trackingStatus(TrackingSessionStatus.ACTIVE.name())
                    .trackingActive(true)
                    .lat(smoothedLat)
                    .lng(smoothedLng)
                    .bearing(req.getBearing() != null ? req.getBearing() : 0.0)
                    .speed(req.getSpeed() != null ? req.getSpeed() : 0.0)
                    .accuracy(req.getAccuracy() != null ? req.getAccuracy() : 5.0)
                    .timestamp(coordTime)
                    .sequenceNumber(seq)
                    .fresh(isFresh)
                    .stale(isStale)
                    .recommendedUploadIntervalMs(recommendedUploadMs)
                    .recommendedPollIntervalMs(restFallbackPollMs)
                    .recommendedAnimationMs(recommendedAnimMs)
                    .build();

            broadcastTrackingEvent(bookingId, session.getCustomerUserId(), event);
        }

        // Durable PostgreSQL breadcrumb & geofence-based automatic arrival
        GpsFix fix = new GpsFix(rawLat, rawLng, coordTime, req.getAccuracy(), req.getSpeed(), req.getBearing());
        if (historyRecorder != null) {
            historyRecorder.offer(bookingId, workerUserId, fix, nowMs);
        }
        if (arrivalDetection != null) {
            try {
                arrivalDetection.onFix(bookingId, fix);
            } catch (RuntimeException e) {
                logger.warn("Arrival detection failed for booking {}: {}", bookingId, e.getMessage());
            }
        }

        // Update worker general availability heartbeat (throttled)
        try {
            if (workerUserId != null) {
                Long lastHb = lastWorkerHeartbeatMap.get(workerUserId);
                if (lastHb == null || (nowMs - lastHb) >= workerHeartbeatIntervalSeconds * 1000L) {
                    lastWorkerHeartbeatMap.put(workerUserId, nowMs);
                    workerService.updateLiveLocation(workerUserId, smoothedLat, smoothedLng);
                }
            }
        } catch (Exception ignored) {
        }

        long e2eMs = System.currentTimeMillis() - ingestStartMs;
        trackingMetrics.recordAccepted(e2eMs, persistLatencyMs, fixAgeMs, kalmanAdj);

        return LocationUpdateResult.builder()
                .success(true)
                .status("ACTIVE")
                .trackingActive(true)
                .sequenceNumber(seq)
                .fresh(isFresh)
                .stale(isStale)
                .recommendedUploadIntervalMs(recommendedUploadMs)
                .recommendedPollIntervalMs(restFallbackPollMs)
                .recommendedAnimationMs(recommendedAnimMs)
                .message("Location updated successfully")
                .build();
    }

    private void persistCoordinateToRedisOrThrow(UUID bookingId, long seq, Map<String, Object> coordMap) {
        CircuitBreaker cb = circuitBreakerRegistry != null
                ? circuitBreakerRegistry.circuitBreaker(TrackingResilienceConfig.CB_REDIS_TRACKING)
                : null;
        if (cb != null && !cb.tryAcquirePermission()) {
            trackingMetrics.recordRedisFailure();
            throw new TrackingApiException(
                    TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE,
                    "Live location storage is temporarily unavailable; retain latest fix and retry.",
                    RetryBackoffPolicy.retryAfterSecondsWithJitter(1));
        }

        long startNanos = System.nanoTime();
        String jsonStr;
        try {
            jsonStr = objectMapper.writeValueAsString(coordMap);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to serialize GPS coordinate", e);
        }

        Exception lastEx = null;
        for (int attempt = 1; attempt <= MAX_REDIS_PERSIST_ATTEMPTS; attempt++) {
            try {
                redisTemplate.opsForValue().set(
                        REDIS_HOMEEASE_LOCATION_PREFIX + bookingId + REDIS_HOMEEASE_LOCATION_SUFFIX,
                        jsonStr,
                        HOMEEASE_LOCATION_TTL);
                redisTemplate.opsForValue().set(
                        REDIS_BOOKING_PREFIX + bookingId,
                        jsonStr,
                        LIVE_COORD_TTL);
                redisTemplate.opsForValue().set(
                        REDIS_SEQ_PREFIX + bookingId,
                        String.valueOf(seq),
                        LIVE_COORD_TTL);
                if (cb != null) {
                    cb.onSuccess(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
                }
                return;
            } catch (Exception e) {
                lastEx = e;
                trackingMetrics.recordRedisFailure();
                logger.warn("Redis live coordinate persist attempt {}/{} failed for booking {}: {}",
                        attempt, MAX_REDIS_PERSIST_ATTEMPTS, bookingId, e.getMessage());
                if (attempt < MAX_REDIS_PERSIST_ATTEMPTS) {
                    try {
                        Thread.sleep(REDIS_RETRY_SLEEP_MS[attempt - 1]);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        if (cb != null && lastEx != null) {
            cb.onError(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS, lastEx);
        }
        throw new TrackingApiException(
                TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE,
                "Live location storage is temporarily unavailable; retain latest fix and retry.",
                RetryBackoffPolicy.retryAfterSecondsWithJitter(1));
    }

    /**
     * Handles partner device GPS status changes (GPS_DISABLED | PERMISSION_DENIED | OK).
     * When GPS is disabled or permission denied: notifies worker immediately (WebSocket + FCM push)
     * and broadcasts stale status to the customer!
     */
    public void onDeviceGpsStateReported(UUID bookingId, DeviceGpsState state, BookingFacts facts, UUID reporterUserId) {
        if (bookingId == null || state == null || state == DeviceGpsState.OK || state == DeviceGpsState.UNKNOWN) {
            return;
        }
        if (facts != null && facts.bookingType() == BookingType.SCHEDULED) {
            return;
        }
        trackingMetrics.recordDeviceGpsDisabled();

        UUID workerUserId = facts != null && facts.workerUserId() != null ? facts.workerUserId() : reporterUserId;
        UUID workerEntityId = facts != null ? facts.workerEntityId() : null;
        UUID customerUserId = facts != null ? facts.customerUserId() : null;

        // 1. Notify worker to re-enable GPS (WebSocket + FCM push)
        String workerMsg = state == DeviceGpsState.PERMISSION_DENIED
                ? "Location permission is disabled. Please grant location permission so your customer can track your arrival."
                : "Your phone's GPS is turned off. Please enable Location Services immediately.";
        Map<String, Object> workerAlert = new LinkedHashMap<>();
        workerAlert.put("type", "GPS_DISABLED_ALERT");
        workerAlert.put("bookingId", bookingId.toString());
        workerAlert.put("deviceGpsState", state.name());
        workerAlert.put("actionRequired", "ENABLE_LOCATION_SERVICES");
        workerAlert.put("message", workerMsg);
        workerAlert.put("timestamp", System.currentTimeMillis());

        try {
            if (workerUserId != null) {
                messagingTemplate.convertAndSend("/topic/worker/" + workerUserId + "/stream", workerAlert);
                messagingTemplate.convertAndSend("/topic/worker/" + workerUserId + "/tracking", workerAlert);
            }
            if (workerEntityId != null) {
                messagingTemplate.convertAndSend("/topic/worker/" + workerEntityId + "/stream", workerAlert);
            }
        } catch (Exception ignored) {
        }

        if (workerUserId != null && fcmServiceProvider != null) {
            FcmNotificationService fcm = fcmServiceProvider.getIfAvailable();
            if (fcm != null) {
                try {
                    fcm.sendPushNotification(workerUserId, "Location Services Disabled", workerMsg);
                } catch (Exception ignored) {
                }
            }
        }

        // 2. Immediately broadcast stale / GPS-disabled status to customer
        TrackingEventMessage staleCustomerEvent = TrackingEventMessage.builder()
                .type("TRACKING_STALE_WARNING")
                .bookingId(bookingId.toString())
                .status("ON_THE_WAY")
                .trackingStatus("STALE")
                .trackingActive(true)
                .fresh(false)
                .stale(true)
                .deviceGpsState(state.name())
                .recommendedPollIntervalMs(restFallbackPollMs)
                .reason(state.name())
                .message("Partner GPS signal is unavailable (" + state.name() + "). Showing last known position.")
                .timestamp(System.currentTimeMillis())
                .build();
        broadcastTrackingEvent(bookingId, customerUserId, staleCustomerEvent);
    }

    /**
     * Resets all tracking state upon worker reassignment so the old worker's updates are rejected
     * immediately and the new worker begins with a clean session, sequence, route cache, and Kalman filter.
     */
    public void resetForReassignment(UUID bookingId) {
        if (bookingId == null) {
            return;
        }
        Booking booking = bookingRepository.findById(bookingId).orElse(null);
        if (booking != null && booking.getBookingType() == BookingType.SCHEDULED) {
            clearLocalTrackingState(bookingId);
            evictRouteCache(bookingId);
            deleteStrayTrackingKeysSilently(bookingId);
            return;
        }
        TrackingSessionDto previous = getSession(bookingId);
        UUID customerId = previous != null ? previous.getCustomerUserId() : null;

        clearLocalTrackingState(bookingId);
        evictRouteCache(bookingId);

        try {
            redisTemplate.delete(REDIS_SESSION_PREFIX + bookingId);
            redisTemplate.delete(REDIS_ASSIGNMENT_PREFIX + bookingId);
            redisTemplate.delete(REDIS_BOOKING_PREFIX + bookingId);
            redisTemplate.delete(REDIS_HOMEEASE_LOCATION_PREFIX + bookingId + REDIS_HOMEEASE_LOCATION_SUFFIX);
            redisTemplate.delete(REDIS_HOMEEASE_LOCATION_PREFIX + bookingId + REDIS_HOMEEASE_ROUTE_SUFFIX);
            redisTemplate.delete(REDIS_SEQ_PREFIX + bookingId);
            redisTemplate.delete(REDIS_DEVICE_PREFIX + bookingId);
        } catch (Exception e) {
            logger.warn("Could not clear Redis tracking keys on reassignment for booking {}: {}", bookingId, e.getMessage());
        }

        publishControlSignal(bookingId, "REASSIGNED", "PARTNER_REASSIGNED");

        TrackingEventMessage resetEvent = TrackingEventMessage.builder()
                .type("BOOKING_TRACKING_RESET")
                .bookingId(bookingId.toString())
                .status("SEARCHING")
                .trackingStatus("RESET")
                .trackingActive(false)
                .reason("PARTNER_REASSIGNED")
                .message("Partner reassigned; tracking will resume once a new partner starts travel.")
                .timestamp(System.currentTimeMillis())
                .build();
        broadcastTrackingEvent(bookingId, customerId, resetEvent);
    }

    public TrackingSessionDto handleArrival(UUID bookingId, UUID workerUserId) {
        Booking booking = bookingRepository.findById(bookingId).orElse(null);
        if (booking != null && booking.getBookingType() == BookingType.SCHEDULED) {
            clearLocalTrackingState(bookingId);
            evictRouteCache(bookingId);
            return null;
        }
        TrackingSessionDto session = getSession(bookingId);
        if (session == null) {
            if (booking != null) {
                session = createTrackingSession(booking);
            }
        }

        if (session != null && workerUserId != null) {
            validateWorkerOwnership(session, workerUserId);
        }

        if (session == null) {
            session = TrackingSessionDto.builder()
                    .sessionId(UUID.randomUUID().toString())
                    .bookingId(bookingId)
                    .workerUserId(workerUserId)
                    .build();
        }

        Instant arrivedAt = Instant.now();
        session.setStatus(TrackingSessionStatus.ARRIVED);
        session.setTrackingActive(false);
        session.setArrivedAt(arrivedAt);
        saveSession(session, SESSION_TTL);
        clearLocalTrackingState(bookingId);
        evictRouteCache(bookingId);

        updateAssignmentKey(bookingId, "ARRIVED", false);

        for (String coordKey : List.of(
                REDIS_BOOKING_PREFIX + bookingId,
                REDIS_HOMEEASE_LOCATION_PREFIX + bookingId + REDIS_HOMEEASE_LOCATION_SUFFIX)) {
            try {
                String coordJson = redisTemplate.opsForValue().get(coordKey);
                if (coordJson != null && !coordJson.isBlank()) {
                    Map<String, Object> map = objectMapper.readValue(coordJson, new TypeReference<>() {
                    });
                    map.put("trackingActive", false);
                    map.put("status", "ARRIVED");
                    redisTemplate.opsForValue().set(coordKey, objectMapper.writeValueAsString(map), ARRIVED_COORD_TTL);
                }
            } catch (Exception ignored) {
            }
        }

        publishControlSignal(bookingId, "ARRIVED", "WORKER_ARRIVED");

        TrackingEventMessage arrivedEvent = TrackingEventMessage.builder()
                .type("WORKER_ARRIVED")
                .bookingId(bookingId.toString())
                .status("ARRIVED")
                .trackingStatus(TrackingSessionStatus.ARRIVED.name())
                .trackingActive(false)
                .message("Your service partner has arrived at your location.")
                .timestamp(System.currentTimeMillis())
                .build();

        broadcastTrackingEvent(bookingId, session.getCustomerUserId(), arrivedEvent);

        TrackingEventMessage stoppedEvent = TrackingEventMessage.builder()
                .type("BOOKING_TRACKING_STOPPED")
                .bookingId(bookingId.toString())
                .status("ARRIVED")
                .trackingStatus(TrackingSessionStatus.ARRIVED.name())
                .trackingActive(false)
                .reason("WORKER_ARRIVED")
                .message("Live travel tracking has concluded upon partner arrival.")
                .timestamp(System.currentTimeMillis())
                .build();

        broadcastTrackingEvent(bookingId, session.getCustomerUserId(), stoppedEvent);

        logger.info("Tracking session for booking {} stopped upon ARRIVAL", bookingId);
        return session;
    }

    public TrackingSessionDto stopTracking(UUID bookingId, String reason) {
        Booking booking = bookingRepository.findById(bookingId).orElse(null);
        if (booking != null && booking.getBookingType() == BookingType.SCHEDULED) {
            clearLocalTrackingState(bookingId);
            evictRouteCache(bookingId);
            deleteStrayTrackingKeysSilently(bookingId);
            return null;
        }
        TrackingSessionDto session = getSession(bookingId);
        if (session == null) {
            session = TrackingSessionDto.builder()
                    .sessionId(UUID.randomUUID().toString())
                    .bookingId(bookingId)
                    .build();
        }

        session.setStatus(TrackingSessionStatus.STOPPED);
        session.setTrackingActive(false);
        session.setStoppedAt(Instant.now());
        session.setStopReason(reason);
        saveSession(session, Duration.ofMinutes(10));
        clearLocalTrackingState(bookingId);
        evictRouteCache(bookingId);

        updateAssignmentKey(bookingId, reason, false);

        try {
            redisTemplate.delete(REDIS_HOMEEASE_LOCATION_PREFIX + bookingId + REDIS_HOMEEASE_LOCATION_SUFFIX);
            redisTemplate.delete(REDIS_BOOKING_PREFIX + bookingId);
            redisTemplate.delete(REDIS_SEQ_PREFIX + bookingId);
            redisTemplate.delete(REDIS_DEVICE_PREFIX + bookingId);
        } catch (Exception ignored) {
        }

        publishControlSignal(bookingId, "STOP", reason);

        TrackingEventMessage stoppedEvent = TrackingEventMessage.builder()
                .type("BOOKING_TRACKING_STOPPED")
                .bookingId(bookingId.toString())
                .status(reason)
                .trackingStatus(TrackingSessionStatus.STOPPED.name())
                .trackingActive(false)
                .reason(reason)
                .message("Live tracking ended: " + reason)
                .timestamp(System.currentTimeMillis())
                .build();

        broadcastTrackingEvent(bookingId, session.getCustomerUserId(), stoppedEvent);

        logger.info("Tracking session for booking {} permanently STOPPED (reason: {})", bookingId, reason);
        return session;
    }

    private void clearLocalTrackingState(UUID bookingId) {
        sessionTickCounter.remove(bookingId);
        sequenceCounters.remove(bookingId);
        kalmanFilters.remove(bookingId);
        activeWatchdogSessions.remove(bookingId);
        if (historyRecorder != null) {
            historyRecorder.forget(bookingId);
        }
        if (arrivalDetection != null) {
            arrivalDetection.forget(bookingId);
        }
    }

    private void evictRouteCache(UUID bookingId) {
        if (routeServiceProvider != null) {
            BookingRouteService rs = routeServiceProvider.getIfAvailable();
            if (rs != null) {
                rs.evict(bookingId);
            }
        }
    }

    private void publishControlSignal(UUID bookingId, String action, String reason) {
        try {
            Map<String, Object> ctrl = new LinkedHashMap<>();
            ctrl.put("bookingId", bookingId.toString());
            ctrl.put("action", action);
            ctrl.put("reason", reason != null ? reason : action);
            ctrl.put("timestamp", System.currentTimeMillis());
            redisTemplate.convertAndSend(REDIS_CONTROL_CHANNEL, objectMapper.writeValueAsString(ctrl));
        } catch (Exception ignored) {
        }
    }

    public Map<UUID, TrackingSessionDto> snapshotWatchdogSessions() {
        return new HashMap<>(activeWatchdogSessions);
    }

    public SimpMessagingTemplate messagingTemplate() {
        return messagingTemplate;
    }

    public int restFallbackPollMs() {
        return restFallbackPollMs;
    }

    public TrackingSessionDto startTravellingSession(UUID bookingId, UUID workerUserId) {
        return startTravelling(bookingId, workerUserId);
    }

    public TrackingLocationResponse getLatestLocation(UUID bookingId) {
        Booking bookingCheck = bookingRepository.findById(bookingId).orElse(null);
        if (bookingCheck != null && bookingCheck.getBookingType() == BookingType.SCHEDULED) {
            return TrackingLocationResponse.builder()
                    .bookingId(bookingId.toString())
                    .trackingActive(false)
                    .status("SCHEDULED_NO_TRACKING")
                    .found(false)
                    .message("Live tracking is disabled for scheduled bookings.")
                    .build();
        }
        TrackingSessionDto session = getSession(bookingId);
        boolean isTrackingActive = session != null && Boolean.TRUE.equals(session.getTrackingActive());
        String currentStatus = session != null ? session.getStatus().name() : "UNKNOWN";
        long nowMs = System.currentTimeMillis();
        DeviceGpsState devState = deviceStatusStore != null ? deviceStatusStore.read(bookingId) : DeviceGpsState.UNKNOWN;

        try {
            String coordJson = redisTemplate.opsForValue()
                    .get(REDIS_HOMEEASE_LOCATION_PREFIX + bookingId + REDIS_HOMEEASE_LOCATION_SUFFIX);
            if (coordJson == null || coordJson.isBlank()) {
                coordJson = redisTemplate.opsForValue().get(REDIS_BOOKING_PREFIX + bookingId);
            }
            if (coordJson != null && !coordJson.isBlank()) {
                Map<String, Object> map = objectMapper.readValue(coordJson, new TypeReference<>() {
                });
                Double lat = map.get("lat") != null ? Double.parseDouble(String.valueOf(map.get("lat"))) : null;
                Double lng = map.get("lng") != null ? Double.parseDouble(String.valueOf(map.get("lng"))) : null;
                Double bearing = map.get("bearing") != null ? Double.parseDouble(String.valueOf(map.get("bearing")))
                        : 0.0;
                Double speed = map.get("speed") != null ? Double.parseDouble(String.valueOf(map.get("speed"))) : 0.0;
                Double accuracy = map.get("accuracy") != null ? Double.parseDouble(String.valueOf(map.get("accuracy")))
                        : 5.0;
                Long timestamp = map.get("timestamp") != null ? Long.parseLong(String.valueOf(map.get("timestamp")))
                        : nowMs;
                Long serverTs = map.get("serverTimestamp") != null
                        ? Long.parseLong(String.valueOf(map.get("serverTimestamp"))) : timestamp;
                Long seq = map.get("sequenceNumber") != null
                        ? Long.parseLong(String.valueOf(map.get("sequenceNumber"))) : null;

                long ageMs = Math.max(0L, nowMs - serverTs);
                boolean gpsOff = devState == DeviceGpsState.GPS_DISABLED || devState == DeviceGpsState.PERMISSION_DENIED;
                boolean isStale = ageMs > staleWarningSeconds * 1000L || (gpsOff && ageMs > 10_000L);
                boolean isFresh = !isStale && ageMs <= freshnessTargetSeconds * 1000L;

                return TrackingLocationResponse.builder()
                        .bookingId(bookingId.toString())
                        .lat(lat)
                        .lng(lng)
                        .latitude(lat)
                        .longitude(lng)
                        .bearing(bearing)
                        .heading(bearing)
                        .speed(speed)
                        .accuracy(accuracy)
                        .timestamp(timestamp)
                        .serverTimestamp(serverTs)
                        .sequenceNumber(seq)
                        .trackingActive(isTrackingActive)
                        .fresh(isFresh)
                        .stale(isStale)
                        .deviceGpsState(devState != DeviceGpsState.UNKNOWN ? devState.name() : null)
                        .recommendedPollIntervalMs(restFallbackPollMs)
                        .recommendedAnimationMs(850)
                        .status(currentStatus)
                        .found(true)
                        .build();
            }
        } catch (Exception e) {
            logger.warn("Redis coordinate retrieval failed for booking {}: {}", bookingId, e.getMessage());
        }

        if (session != null && session.getLastLat() != null && session.getLastLng() != null) {
            long ts = session.getLastTimestamp() != null ? session.getLastTimestamp() : nowMs;
            long ageMs = Math.max(0L, nowMs - ts);
            return TrackingLocationResponse.builder()
                    .bookingId(bookingId.toString())
                    .lat(session.getLastLat())
                    .lng(session.getLastLng())
                    .latitude(session.getLastLat())
                    .longitude(session.getLastLng())
                    .bearing(session.getBearing() != null ? session.getBearing() : 0.0)
                    .heading(session.getBearing() != null ? session.getBearing() : 0.0)
                    .speed(session.getSpeed() != null ? session.getSpeed() : 0.0)
                    .accuracy(session.getAccuracy() != null ? session.getAccuracy() : 5.0)
                    .timestamp(ts)
                    .sequenceNumber(session.getLastSequenceNumber())
                    .trackingActive(isTrackingActive)
                    .fresh(ageMs <= freshnessTargetSeconds * 1000L)
                    .stale(ageMs > staleWarningSeconds * 1000L)
                    .recommendedPollIntervalMs(restFallbackPollMs)
                    .recommendedAnimationMs(850)
                    .status(currentStatus)
                    .found(true)
                    .build();
        }

        return TrackingLocationResponse.builder()
                .bookingId(bookingId.toString())
                .trackingActive(false)
                .recommendedPollIntervalMs(restFallbackPollMs)
                .status(currentStatus)
                .found(false)
                .message("No live location available")
                .build();
    }

    public TrackingDistanceResponse getDistanceAndEta(UUID bookingId, double customerLat, double customerLng) {
        Booking bookingCheck = bookingRepository.findById(bookingId).orElse(null);
        if (bookingCheck != null && bookingCheck.getBookingType() == BookingType.SCHEDULED) {
            return TrackingDistanceResponse.builder()
                    .bookingId(bookingId.toString())
                    .found(false)
                    .trackingActive(false)
                    .build();
        }
        TrackingSessionDto session = getSession(bookingId);
        boolean isArrived = session != null && session.getStatus() == TrackingSessionStatus.ARRIVED;
        boolean isStopped = session != null && session.getStatus() == TrackingSessionStatus.STOPPED;

        if (isArrived || isStopped) {
            return TrackingDistanceResponse.builder()
                    .bookingId(bookingId.toString())
                    .distanceKm(0.0)
                    .distanceMeters(0L)
                    .etaMinutes(0)
                    .distanceText("0 m")
                    .etaText("Arrived")
                    .found(true)
                    .trackingActive(false)
                    .workerLocation(new LatLng(customerLat, customerLng))
                    .build();
        }

        TrackingLocationResponse loc = getLatestLocation(bookingId);
        if (loc.getLat() == null || loc.getLng() == null) {
            return TrackingDistanceResponse.builder()
                    .bookingId(bookingId.toString())
                    .found(false)
                    .trackingActive(false)
                    .build();
        }

        double straightLineKm = haversineKm(loc.getLat(), loc.getLng(), customerLat, customerLng);
        double roadDistKm = Math.round(straightLineKm * 1.3 * 10.0) / 10.0;
        long roadDistMeters = Math.round(roadDistKm * 1000.0);
        int etaMins = Math.max(1, (int) Math.ceil((roadDistKm / 22.0) * 60.0));

        String distText = roadDistKm >= 1.0 ? String.format(Locale.US, "%.1f km", roadDistKm) : (roadDistMeters + " m");
        String etaText = etaMins + " mins";

        return TrackingDistanceResponse.builder()
                .bookingId(bookingId.toString())
                .distanceKm(roadDistKm)
                .distanceMeters(roadDistMeters)
                .etaMinutes(etaMins)
                .distanceText(distText)
                .etaText(etaText)
                .found(true)
                .trackingActive(true)
                .fresh(loc.getFresh())
                .stale(loc.getStale())
                .workerLocation(new LatLng(loc.getLat(), loc.getLng()))
                .build();
    }

    public TrackingSessionDto getSession(UUID bookingId) {
        try {
            String json = redisTemplate.opsForValue().get(REDIS_SESSION_PREFIX + bookingId);
            if (json != null && !json.isBlank()) {
                return objectMapper.readValue(json, TrackingSessionDto.class);
            }
        } catch (Exception e) {
            logger.warn("Error reading tracking session for booking {}: {}", bookingId, e.getMessage());
        }
        return null;
    }

    private void saveSession(TrackingSessionDto session, Duration ttl) {
        try {
            String json = objectMapper.writeValueAsString(session);
            redisTemplate.opsForValue().set(REDIS_SESSION_PREFIX + session.getBookingId(), json, ttl);
        } catch (Exception e) {
            trackingMetrics.recordRedisFailure();
            logger.warn("Error saving tracking session for booking {}: {}", session.getBookingId(), e.getMessage());
            if (session.getStatus() == TrackingSessionStatus.ACTIVE) {
                throw new TrackingApiException(
                        TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE,
                        "Could not activate the tracking session in Redis.",
                        3);
            }
        }
    }

    void ensureAssignmentIdentity(UUID bookingId) {
        try {
            String existingJson = redisTemplate.opsForValue().get(REDIS_ASSIGNMENT_PREFIX + bookingId);
            Map<String, Object> map = new HashMap<>();
            if (existingJson != null && !existingJson.isBlank()) {
                map = objectMapper.readValue(existingJson, new TypeReference<Map<String, Object>>() {
                });
            }
            boolean hasCustomer = !String.valueOf(map.getOrDefault("customerId", "")).isBlank();
            boolean hasWorker = !String.valueOf(map.getOrDefault("userId", "")).isBlank()
                    || !String.valueOf(map.getOrDefault("workerId", "")).isBlank();
            if (hasCustomer && hasWorker) {
                return;
            }
            Booking booking = bookingRepository.findById(bookingId).orElse(null);
            if (booking == null || booking.getBookingType() == BookingType.SCHEDULED) {
                return;
            }
            if (!hasCustomer && booking.getUser() != null) {
                map.put("customerId", booking.getUser().getUserId().toString());
            }
            if (!hasWorker && booking.getWorker() != null) {
                map.put("workerId", booking.getWorker().getWorkerId().toString());
                if (booking.getWorker().getUser() != null) {
                    map.put("userId", booking.getWorker().getUser().getUserId().toString());
                }
            }
            if (GeoMath.isUsableCoordinate(booking.getUserLat(), booking.getUserLng())) {
                map.put("customerLat", booking.getUserLat());
                map.put("customerLng", booking.getUserLng());
            }
            map.put("bookingId", bookingId.toString());
            map.put("bookingType", booking.getBookingType() != null ? booking.getBookingType().name() : BookingType.INSTANT.name());
            redisTemplate.opsForValue().set(
                    REDIS_ASSIGNMENT_PREFIX + bookingId,
                    objectMapper.writeValueAsString(map),
                    SESSION_TTL);
            logger.info("Restored participant identity in tracking assignment for booking {}", bookingId);
        } catch (Exception e) {
            logger.warn("Could not restore tracking assignment identity for booking {}: {}", bookingId, e.getMessage());
        }
    }

    private void deleteStrayTrackingKeysSilently(UUID bookingId) {
        try {
            redisTemplate.delete(REDIS_SESSION_PREFIX + bookingId);
            redisTemplate.delete(REDIS_ASSIGNMENT_PREFIX + bookingId);
            redisTemplate.delete(REDIS_BOOKING_PREFIX + bookingId);
            redisTemplate.delete(REDIS_HOMEEASE_LOCATION_PREFIX + bookingId + REDIS_HOMEEASE_LOCATION_SUFFIX);
            redisTemplate.delete(REDIS_HOMEEASE_LOCATION_PREFIX + bookingId + REDIS_HOMEEASE_ROUTE_SUFFIX);
            redisTemplate.delete(REDIS_SEQ_PREFIX + bookingId);
            redisTemplate.delete(REDIS_DEVICE_PREFIX + bookingId);
        } catch (Exception ignored) {
        }
    }

    private void updateAssignmentKey(UUID bookingId, String status, boolean trackingActive) {
        try {
            String existingJson = redisTemplate.opsForValue().get(REDIS_ASSIGNMENT_PREFIX + bookingId);
            Map<String, Object> map = new HashMap<>();
            if (existingJson != null && !existingJson.isBlank()) {
                map = objectMapper.readValue(existingJson, new TypeReference<Map<String, Object>>() {
                });
            }
            map.put("bookingId", bookingId.toString());
            map.putIfAbsent("bookingType", BookingType.INSTANT.name());
            map.put("status", status);
            map.put("trackingActive", trackingActive);
            map.put("updatedAt", Instant.now().toString());
            redisTemplate.opsForValue().set(
                    REDIS_ASSIGNMENT_PREFIX + bookingId,
                    objectMapper.writeValueAsString(map),
                    SESSION_TTL);
        } catch (Exception e) {
            trackingMetrics.recordRedisFailure();
            logger.warn("Could not update tracking assignment for booking {}: {}", bookingId, e.getMessage());
            if ("ON_THE_WAY".equals(status)) {
                throw new TrackingApiException(
                        TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE,
                        "Could not activate tracking assignment in Redis.",
                        3);
            }
        }
    }

    public void broadcastTrackingEvent(UUID bookingId, UUID customerUserId, TrackingEventMessage event) {
        try {
            messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, event);
            messagingTemplate.convertAndSend("/topic/track/" + bookingId, event);
            messagingTemplate.convertAndSend("/topic/booking/" + bookingId, event);
            if (customerUserId != null) {
                messagingTemplate.convertAndSend("/topic/customer/" + customerUserId + "/booking", event);
            }
        } catch (Exception e) {
            logger.warn("WebSocket broadcast failed for booking {}: {}", bookingId, e.getMessage());
        }
    }

    private void validateWorkerOwnership(TrackingSessionDto session, UUID workerUserId) {
        if (workerUserId == null) {
            throw new SecurityException("Unauthorized: worker user id is required");
        }
        if (session.getWorkerUserId() == null) {
            return;
        }
        if (session.getWorkerUserId().equals(workerUserId)) {
            return;
        }
        if (workerRepository != null) {
            Optional<Worker> wOpt = workerRepository.findById(workerUserId)
                    .or(() -> workerRepository.findByUser_UserId(workerUserId));
            if (wOpt.isPresent()) {
                Worker w = wOpt.get();
                if (w.getWorkerId().equals(session.getWorkerUserId()) ||
                        (w.getUser() != null && w.getUser().getUserId().equals(session.getWorkerUserId()))) {
                    return;
                }
            }
        }
        throw new SecurityException("Unauthorized: Worker " + workerUserId
                + " does not own tracking session for booking " + session.getBookingId());
    }

    private double haversineKm(double lat1, double lon1, double lat2, double lon2) {
        final int R = 6371;
        double latDistance = Math.toRadians(lat2 - lat1);
        double lonDistance = Math.toRadians(lon2 - lon1);
        double a = Math.sin(latDistance / 2) * Math.sin(latDistance / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                        * Math.sin(lonDistance / 2) * Math.sin(lonDistance / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return R * c;
    }
}
