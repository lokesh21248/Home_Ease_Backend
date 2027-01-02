package com.homeease.tracking.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.tracking.config.TrackingResilienceConfig;
import com.homeease.tracking.dto.LocationPayload;
import com.homeease.tracking.exception.RateLimitExceededException;
import com.homeease.tracking.exception.TrackingAuthorizationUnavailableException;
import com.homeease.tracking.exception.TrackingNotActiveException;
import com.homeease.tracking.exception.TrackingPersistenceUnavailableException;
import com.homeease.tracking.metrics.TrackingMetrics;
import com.homeease.tracking.util.GeohashUtils;
import com.homeease.tracking.util.GpsKalmanFilter;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

@Service
public class LiveTrackingService {

    private static final Logger logger = LoggerFactory.getLogger(LiveTrackingService.class);

    public static final String CONTROL_CHANNEL = "tracking:control";
    private static final String DEVICE_STATUS_PREFIX = "tracking:device:";
    private static final Duration DEVICE_STATUS_TTL = Duration.ofSeconds(180);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final SimpMessagingTemplate messagingTemplate;
    private final RestTemplate restTemplate;

    private TrackingMetrics trackingMetrics = TrackingMetrics.noop();
    private CircuitBreakerRegistry circuitBreakerRegistry;
    private RetryRegistry retryRegistry;

    @Value("${homeease.google.maps.api-key:}")
    private String googleMapsApiKey;

    @Value("${homeease.tracking.require-assignment:true}")
    private boolean requireAssignment = true;

    @Value("${homeease.tracking.reliability.enabled:false}")
    private boolean reliabilityEnabled;

    // The assignment comparison, timestamp/sequence check and all three writes share one Redis operation.
    static final DefaultRedisScript<Long> FENCED_SAVE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return -1 end
            local previous = redis.call('GET', KEYS[2])
            if previous == ARGV[2] then return 1 end
            local seq = redis.call('GET', KEYS[4])
            if seq and tonumber(seq) >= tonumber(ARGV[3]) then return -2 end
            if previous then
              local ok, old = pcall(cjson.decode, previous)
              local incoming = cjson.decode(ARGV[2])
              if ok and type(old) == 'table' and old.assignmentWorkerId == incoming.assignmentWorkerId and
                 old.assignmentVersion == incoming.assignmentVersion then
                if tonumber(old.timestamp or 0) >= tonumber(incoming.timestamp) then return -2 end
                if type(old.clientSequence) == 'number' and type(incoming.clientSequence) == 'number' and
                   old.clientSequence >= incoming.clientSequence then return -2 end
              end
            end
            redis.call('SET', KEYS[2], ARGV[2], 'EX', 7200)
            redis.call('SET', KEYS[3], ARGV[2], 'EX', 120)
            redis.call('SET', KEYS[4], ARGV[3], 'EX', 7200)
            -- Keep a bounded, booking-scoped audit trail separate from active_workers_geo.
            -- The score is the server-validated client timestamp; member includes sequence to remain unique.
            redis.call('ZADD', KEYS[5], tonumber(cjson.decode(ARGV[2]).timestamp), ARGV[3] .. ':' .. ARGV[2])
            redis.call('ZREMRANGEBYRANK', KEYS[5], 0, -21)
            redis.call('EXPIRE', KEYS[5], 7200)
            return 1
            """, Long.class);

    @Value("${homeease.worker.presence.enforce:false}")
    private boolean enforcePresence = false;

    @Value("${homeease.tracking.rate-limit.window-seconds:60}")
    private int windowSeconds = 60;

    @Value("${homeease.tracking.rate-limit.max-updates:30}")
    private int maxUpdates = 30;

    @Value("${homeease.tracking.rate-limit.movement-threshold-meters:15.0}")
    private double movementThresholdMeters = 15.0;

    @Value("${homeease.tracking.rate-limit.hard-max-updates-per-minute:60}")
    private int hardMaxUpdatesPerMinute = 60;

    private final ConcurrentMap<String, Deque<Long>> partnerHardWindows = new ConcurrentHashMap<>();

    @Value("${homeease.tracking.max-accuracy-meters:50.0}")
    private double maxAccuracyMeters = 50.0;

    @Value("${homeease.tracking.kalman.enabled:true}")
    private boolean kalmanEnabled = true;

    @Value("${homeease.tracking.normal-upload-interval-ms:5000}")
    private int normalUploadIntervalMs = 5000;

    @Value("${homeease.tracking.near-destination-upload-interval-ms:3000}")
    private int nearDestinationUploadIntervalMs = 3000;

    @Value("${homeease.tracking.nearby-radius-meters:500.0}")
    private double nearbyRadiusMeters = 500.0;

    @Value("${homeease.tracking.freshness-target-seconds:10}")
    private long freshnessTargetSeconds = 10L;

    @Value("${homeease.tracking.stale-warning-seconds:30}")
    private long staleWarningSeconds = 30L;

    @Value("${homeease.tracking.rest-fallback-poll-ms:6000}")
    private int restFallbackPollMs = 6000;

    @Value("${homeease.tracking.marker-animation-min-ms:600}")
    private int markerAnimationMinMs = 600;

    @Value("${homeease.tracking.marker-animation-max-ms:1000}")
    private int markerAnimationMaxMs = 1000;

    private static final double STATIONARY_NOISE_THRESHOLD_METERS = 1.5;
    private static final Duration TRACKING_TTL = Duration.ofHours(2);
    private static final String GEO_WORKERS_KEY = "active_workers_geo";
    private static final int MAX_HISTORY_ENTRIES = 20;
    private static final int MAX_L1_CAPACITY = 5000;

    private final ConcurrentMap<String, LocationPayload> activeLocationsMap = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> locationLastAccessMap = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, AtomicLong> sequenceCounters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> lastClientSequences = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GpsKalmanFilter> kalmanFilters = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Deque<LocationPayload>> locationHistoryMap = new ConcurrentHashMap<>();

    private final Map<String, Long> deduplicationCache = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > 2000;
                }
            });

    public record TrackingTask(String bookingId, LocationPayload payload, String effectiveWorkerId) {
    }

    public record GeoWriteTask(String key, String bookingId, String effectiveWorkerId,
            double lat, double lng, long sequenceNumber, long createdAtMs) {
    }

    private record GeoRetryTask(GeoWriteTask task, long scheduledAtMs, int attempt)
            implements Comparable<GeoRetryTask> {
        @Override
        public int compareTo(GeoRetryTask o) {
            return Long.compare(this.scheduledAtMs, o.scheduledAtMs);
        }
    }

    private record AssignmentCheckResult(String assignmentJson, String assignedWorkerId, String assignmentVersion,
            Double customerLat, Double customerLng) {
    }

    private static final int MAX_DURABLE_PERSIST_ATTEMPTS = 3;
    private static final long[] DURABLE_RETRY_BACKOFF_MS = { 25L, 50L };
    private static final Set<String> TERMINAL_BOOKING_STATUSES = Set.of(
            "COMPLETED", "CANCELLED", "CANCELED", "ARRIVED", "IN_PROGRESS", "EXPIRED", "REJECTED", "FAILED");

    private final ConcurrentMap<String, Object> bookingLocks = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, GeoWriteTask> pendingGeoWrites = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> lastPersistedGeoSeq = new ConcurrentHashMap<>();
    private final Set<String> queuedGeoKeys = ConcurrentHashMap.newKeySet();
    private final BlockingQueue<String> geoSignalQueue = new ArrayBlockingQueue<>(5000);
    private final PriorityQueue<GeoRetryTask> geoRetryQueue = new PriorityQueue<>();
    private final AtomicLong droppedEventsCount = new AtomicLong(0L);
    private final AtomicLong processedEventsCount = new AtomicLong(0L);

    private final ExecutorService queueExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "LiveTracking-GeoWorker");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean running = true;

    private final ConcurrentMap<String, Set<String>> spatialGeohashIndex = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Deque<Long>> partnerRateLimitWindows = new ConcurrentHashMap<>();

    private static class RouteCacheEntry {
        final Map<String, Object> data;
        final long computedAtMs;
        final long expiresAt;

        RouteCacheEntry(Map<String, Object> data, long ttlMillis) {
            this.data = data;
            this.computedAtMs = System.currentTimeMillis();
            this.expiresAt = this.computedAtMs + ttlMillis;
        }

        boolean isExpired() {
            return System.currentTimeMillis() > expiresAt;
        }
    }

    private final Map<String, RouteCacheEntry> routeCache = Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, RouteCacheEntry> eldest) {
                    return size() > 100;
                }
            });

    public LiveTrackingService(StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            SimpMessagingTemplate messagingTemplate) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.messagingTemplate = messagingTemplate;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(4500);
        this.restTemplate = new RestTemplate(factory);
    }

    @Autowired(required = false)
    public void setObservabilityAndResilience(
            @Autowired(required = false) TrackingMetrics trackingMetrics,
            @Autowired(required = false) CircuitBreakerRegistry circuitBreakerRegistry,
            @Autowired(required = false) RetryRegistry retryRegistry) {
        if (trackingMetrics != null) {
            this.trackingMetrics = trackingMetrics;
        }
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.retryRegistry = retryRegistry;
    }

    @PostConstruct
    public void init() {
        queueExecutor.submit(this::processQueuedGeoEvents);
        trackingMetrics.bindSessionGauges(
                this::getActiveSessionsCount,
                this::getStaleSessionsCount,
                this::getEventQueueSize);
        logger.info(
                "LiveTrackingService initialized: Kalman smoothing, sequence+timestamp validation, Resilience4j, Prometheus metrics, durable Redis write-before-publish");
    }

    @PreDestroy
    public void shutdown() {
        running = false;
        queueExecutor.shutdown();
        try {
            if (!queueExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                queueExecutor.shutdownNow();
            }
        } catch (InterruptedException ignored) {
            queueExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        logger.info("LiveTrackingService gracefully shut down async GEO worker");
    }

    private void persistLatestLocationDurable(String bookingId, long seq, String serializedJson, String assignmentJson) {
        CircuitBreaker cb = circuitBreakerRegistry != null
                ? circuitBreakerRegistry.circuitBreaker(TrackingResilienceConfig.CB_REDIS_PERSISTENCE)
                : null;
        if (cb != null && !cb.tryAcquirePermission()) {
            trackingMetrics.recordRedisFailure();
            throw new TrackingPersistenceUnavailableException(
                    "Redis persistence circuit breaker is OPEN for booking " + bookingId, null);
        }

        long startNanos = System.nanoTime();
        Exception lastError = null;
        String trackingKey = "tracking:booking:" + bookingId;
        String sharedLocationKey = "homeease:tracking:" + bookingId + ":location";
        String seqKey = "tracking:seq:" + bookingId;

        for (int attempt = 1; attempt <= MAX_DURABLE_PERSIST_ATTEMPTS; attempt++) {
            try {
                if (reliabilityEnabled) {
                    Long result = redisTemplate.execute(FENCED_SAVE,
                            List.of("tracking:assignment:" + bookingId, trackingKey, sharedLocationKey, seqKey,
                                    "tracking:history:" + bookingId),
                            assignmentJson, serializedJson, String.valueOf(seq));
                    if (Long.valueOf(-1).equals(result)) {
                        throw new TrackingAuthorizationUnavailableException("Assignment changed; retry authorization", null);
                    }
                    if (Long.valueOf(-2).equals(result)) {
                        throw new TrackingPersistenceUnavailableException("Newer tracking state exists; retry latest fix", null);
                    }
                    if (!Long.valueOf(1).equals(result)) {
                        throw new IllegalStateException("Redis save not confirmed");
                    }
                    if (cb != null) {
                        cb.onSuccess(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
                    }
                    return;
                }
                redisTemplate.opsForValue().set(trackingKey, serializedJson, TRACKING_TTL);
                redisTemplate.opsForValue().set(sharedLocationKey, serializedJson, Duration.ofSeconds(120));
                redisTemplate.opsForValue().set(seqKey, String.valueOf(seq), TRACKING_TTL);
                // Best-effort bounded history; latest-location persistence remains authoritative.
                try {
                    String historyKey = "tracking:history:" + bookingId;
                    redisTemplate.opsForZSet().add(historyKey,
                            seq + ":" + serializedJson,
                            payloadTimestampFromJson(serializedJson));
                    redisTemplate.opsForZSet().removeRange(historyKey, 0, -21);
                    redisTemplate.expire(historyKey, TRACKING_TTL);
                } catch (Exception historyError) {
                    logger.warn("[TRACKING_DIAG] stage=HISTORY_PERSIST_WARN bookingId={} seq={} error={}",
                            bookingId, seq, historyError.getMessage());
                }
                if (cb != null) {
                    cb.onSuccess(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
                }
                return;
            } catch (TrackingAuthorizationUnavailableException | TrackingPersistenceUnavailableException e) {
                if (cb != null) cb.releasePermission();
                throw e;
            } catch (Exception e) {
                lastError = e;
                trackingMetrics.recordRedisFailure();
                logger.warn("[TRACKING_DIAG] stage=REDIS_PERSIST_RETRY bookingId={} seq={} attempt={}/{} error={}",
                        bookingId, seq, attempt, MAX_DURABLE_PERSIST_ATTEMPTS, e.getMessage());
                if (attempt < MAX_DURABLE_PERSIST_ATTEMPTS) {
                    try {
                        Thread.sleep(DURABLE_RETRY_BACKOFF_MS[attempt - 1]);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        if (cb != null) {
                            cb.onError(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS, ie);
                        }
                        throw new TrackingPersistenceUnavailableException(
                                "Interrupted while persisting GPS location for booking " + bookingId, ie);
                    }
                }
            }
        }

        if (cb != null && lastError != null) {
            cb.onError(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS, lastError);
        }
        throw new TrackingPersistenceUnavailableException(
                "Unable to durably persist GPS location in Redis for booking " + bookingId, lastError);
    }

    private double payloadTimestampFromJson(String serializedJson) {
        try {
            JsonNode node = objectMapper.readTree(serializedJson);
            return node.path("timestamp").asDouble(System.currentTimeMillis());
        } catch (Exception ignored) {
            return System.currentTimeMillis();
        }
    }

    private void enqueueCoalescedGeoWrite(String bookingId, String effectiveWorkerId, LocationPayload payload) {
        if (effectiveWorkerId == null || effectiveWorkerId.isBlank()
                || payload.getLat() == null || payload.getLng() == null) {
            return;
        }
        long seq = payload.getSequenceNumber() != null ? payload.getSequenceNumber() : 0L;
        String key = effectiveWorkerId.trim();
        GeoWriteTask candidate = new GeoWriteTask(
                key, bookingId, effectiveWorkerId.trim(),
                payload.getLat(), payload.getLng(), seq, System.currentTimeMillis());

        GeoWriteTask activeTask = pendingGeoWrites.compute(key, (k, existing) -> {
            if (existing == null) {
                return candidate;
            }
            if (Objects.equals(existing.bookingId(), bookingId)) {
                return seq >= existing.sequenceNumber() ? candidate : existing;
            }
            return candidate.createdAtMs() >= existing.createdAtMs() ? candidate : existing;
        });

        if (activeTask == candidate && queuedGeoKeys.add(key) && !geoSignalQueue.offer(key)) {
            queuedGeoKeys.remove(key);
            droppedEventsCount.incrementAndGet();
            logger.warn("[TRACKING_DIAG] stage=GEO_BACKPRESSURE bookingId={} note=latest_fix_coalesced", bookingId);
        }
    }

    private void processQueuedGeoEvents() {
        while (running) {
            try {
                processPendingGeoRetries();

                String key = geoSignalQueue.poll(200, TimeUnit.MILLISECONDS);
                if (key != null) {
                    queuedGeoKeys.remove(key);
                    GeoWriteTask task = pendingGeoWrites.remove(key);
                    if (task != null && !persistGeoOnly(task)) {
                        scheduleGeoRetry(task, 1);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                logger.warn("[TRACKING_DIAG] stage=GEO_WORKER_ERROR error={}", e.getMessage());
            }
        }
    }

    private void scheduleGeoRetry(GeoWriteTask task, int attempt) {
        if (attempt > 3) {
            droppedEventsCount.incrementAndGet();
            logger.warn("[TRACKING_DIAG] stage=GEO_RETRY_EXHAUSTED bookingId={} seq={}",
                    task.bookingId(), task.sequenceNumber());
            return;
        }
        GeoWriteTask newerPending = pendingGeoWrites.get(task.key());
        if (newerPending != null && Objects.equals(newerPending.bookingId(), task.bookingId())
                && newerPending.sequenceNumber() > task.sequenceNumber()) {
            return;
        }
        long backoffMs = (long) (500 * Math.pow(2, attempt - 1));
        long scheduledAt = System.currentTimeMillis() + backoffMs;
        synchronized (geoRetryQueue) {
            if (geoRetryQueue.size() < 1000) {
                geoRetryQueue.offer(new GeoRetryTask(task, scheduledAt, attempt));
            } else {
                droppedEventsCount.incrementAndGet();
                logger.warn("[TRACKING_DIAG] stage=GEO_RETRY_QUEUE_FULL bookingId={}", task.bookingId());
            }
        }
    }

    private void processPendingGeoRetries() {
        long now = System.currentTimeMillis();
        synchronized (geoRetryQueue) {
            while (!geoRetryQueue.isEmpty() && geoRetryQueue.peek().scheduledAtMs() <= now) {
                GeoRetryTask retry = geoRetryQueue.poll();
                if (!persistGeoOnly(retry.task())) {
                    scheduleGeoRetry(retry.task(), retry.attempt() + 1);
                }
            }
        }
    }

    private boolean persistGeoOnly(GeoWriteTask task) {
        try {
            GeoWriteTask newerPending = pendingGeoWrites.get(task.key());
            if (newerPending != null && Objects.equals(newerPending.bookingId(), task.bookingId())
                    && newerPending.sequenceNumber() > task.sequenceNumber()) {
                return true;
            }
            Long lastSeq = lastPersistedGeoSeq.get(task.key());
            if (lastSeq != null && task.sequenceNumber() > 0 && task.sequenceNumber() < lastSeq) {
                return true;
            }
            redisTemplate.opsForGeo().add(GEO_WORKERS_KEY,
                    new Point(task.lng(), task.lat()),
                    task.effectiveWorkerId());
            if (task.sequenceNumber() > 0) {
                lastPersistedGeoSeq.put(task.key(), task.sequenceNumber());
            }
            return true;
        } catch (Exception e) {
            trackingMetrics.recordRedisFailure();
            logger.warn("[TRACKING_DIAG] stage=GEO_PERSIST_FAIL bookingId={} seq={} error={}",
                    task.bookingId(), task.sequenceNumber(), e.getMessage());
            return false;
        }
    }

    private String getEffectiveGoogleMapsKey() {
        if (googleMapsApiKey != null && !googleMapsApiKey.isBlank()) {
            return googleMapsApiKey.trim();
        }
        String envKey = System.getenv("GOOGLE_MAPS_API_KEY");
        if (envKey != null && !envKey.isBlank()) {
            return envKey.trim();
        }
        String routesEnvKey = System.getenv("GOOGLE_ROUTES_API_KEY");
        if (routesEnvKey != null && !routesEnvKey.isBlank()) {
            return routesEnvKey.trim();
        }
        return "";
    }

    private static String sanitizeError(Throwable e) {
        if (e == null || e.getMessage() == null || e.getMessage().isBlank()) {
            return e == null ? "unknown" : e.getClass().getSimpleName();
        }
        return e.getMessage().replaceAll("(?i)([?&]key=)[^&\\s\"']+", "$1<redacted>");
    }

    public LocationPayload processLocationUpdate(String bookingId, LocationPayload payload) {
        return processLocationUpdate(bookingId, payload, null);
    }

    public LocationPayload processLocationUpdateDirect(String bookingId, LocationPayload payload,
            String authenticatedUserId) {
        return processLocationUpdate(bookingId, payload, authenticatedUserId);
    }

    private AssignmentCheckResult validateAssignmentAndResolveDestination(String bookingId, String authenticatedUserId) {
        String assignmentKey = "tracking:assignment:" + bookingId;
        String assignmentJson;
        try {
            assignmentJson = redisTemplate.opsForValue().get(assignmentKey);
            if (assignmentJson != null && !assignmentJson.isBlank()) {
                JsonNode assignmentNode = objectMapper.readTree(assignmentJson);
                if (assignmentNode == null || !assignmentNode.isObject()) {
                    trackingMetrics.recordRejected("unauthorized");
                    throw new SecurityException("Invalid booking assignment metadata for booking " + bookingId);
                }

                String assignedUserId = assignmentNode.path("userId").asText("").trim();
                String assignedWorkerId = assignmentNode.path("workerId").asText("").trim();
                if (assignedUserId.isBlank() && assignedWorkerId.isBlank()) {
                    trackingMetrics.recordRejected("unauthorized");
                    logger.warn("[TRACKING_DIAG] stage=ASSIGNMENT_NO_WORKER bookingId={}", bookingId);
                    throw new SecurityException(
                            "Invalid booking assignment metadata: missing worker identity for booking " + bookingId);
                }

                if (authenticatedUserId == null || authenticatedUserId.isBlank()) {
                    trackingMetrics.recordRejected("unauthorized");
                    throw new SecurityException(
                            "Authentication required: unauthenticated location update rejected for assigned booking "
                                    + bookingId);
                }
                String callerId = authenticatedUserId.trim();
                boolean isAssigned = (!assignedUserId.isBlank() && assignedUserId.equalsIgnoreCase(callerId))
                        || (!assignedWorkerId.isBlank() && assignedWorkerId.equalsIgnoreCase(callerId));
                if (!isAssigned) {
                    trackingMetrics.recordRejected("unauthorized");
                    logger.warn("[TRACKING_DIAG] stage=ASSIGNMENT_WRONG_WORKER bookingId={} caller={}", bookingId,
                            callerId);
                    throw new SecurityException("Authenticated user is not assigned to booking " + bookingId);
                }

                if ("SCHEDULED".equalsIgnoreCase(assignmentNode.path("bookingType").asText(""))) {
                    evictBookingState(bookingId);
                    trackingMetrics.recordRejected("inactive");
                    logger.info("[TRACKING_DIAG] stage=SCHEDULED_NO_TRACKING bookingId={}", bookingId);
                    throw new TrackingNotActiveException("SCHEDULED_NO_TRACKING",
                            "Live tracking is disabled for scheduled bookings.");
                }

                String bookingStatus = assignmentNode.path("status").asText("").trim();
                String normalizedStatus = bookingStatus.toUpperCase(Locale.ROOT);
                boolean trackingActiveFlag = assignmentNode.has("trackingActive")
                        ? assignmentNode.path("trackingActive").asBoolean(true)
                        : true;

                if (TERMINAL_BOOKING_STATUSES.contains(normalizedStatus)) {
                    evictBookingState(bookingId);
                    trackingMetrics.recordRejected("inactive");
                    logger.info("[TRACKING_DIAG] stage=BOOKING_TERMINAL bookingId={} status={}", bookingId,
                            normalizedStatus);
                    throw new IllegalStateException(
                            "Live tracking has ended: booking " + bookingId + " is " + normalizedStatus);
                }

                if (!"ON_THE_WAY".equals(normalizedStatus) || !trackingActiveFlag) {
                    if (!trackingActiveFlag && normalizedStatus.isBlank()) {
                        evictBookingState(bookingId);
                        trackingMetrics.recordRejected("inactive");
                        throw new IllegalStateException(
                                "Live tracking has ended: booking " + bookingId + " is INACTIVE");
                    }
                    String statusLabel = normalizedStatus.isBlank() ? "UNKNOWN" : normalizedStatus;
                    trackingMetrics.recordRejected("inactive");
                    logger.info("[TRACKING_DIAG] stage=BOOKING_NOT_ON_THE_WAY bookingId={} status={} trackingActive={}",
                            bookingId, statusLabel, trackingActiveFlag);
                    throw new TrackingNotActiveException(statusLabel,
                            "Live tracking requires ON_THE_WAY status for booking " + bookingId
                                    + " (status=" + statusLabel + ", trackingActive=" + trackingActiveFlag + ")");
                }

                Double custLat = assignmentNode.path("customerLat").isNumber()
                        ? assignmentNode.path("customerLat").asDouble() : null;
                Double custLng = assignmentNode.path("customerLng").isNumber()
                        ? assignmentNode.path("customerLng").asDouble() : null;
                return new AssignmentCheckResult(assignmentJson, assignedWorkerId, assignmentVersion(assignmentNode),
                        custLat, custLng);
            } else if (requireAssignment || reliabilityEnabled) {
                trackingMetrics.recordRejected("unauthorized");
                logger.warn("[TRACKING_DIAG] stage=ASSIGNMENT_MISSING bookingId={}", bookingId);
                throw new SecurityException("No active assignment for booking " + bookingId
                        + ": location update rejected");
            }
            return new AssignmentCheckResult(null, null, null, null, null);
        } catch (IllegalArgumentException | IllegalStateException | SecurityException
                | TrackingAuthorizationUnavailableException e) {
            throw e;
        } catch (JsonProcessingException e) {
            trackingMetrics.recordRejected("unauthorized");
            logger.warn("[TRACKING_DIAG] stage=ASSIGNMENT_PARSE_FAIL bookingId={} error={}", bookingId, e.getMessage());
            throw new SecurityException("Invalid booking assignment metadata for booking " + bookingId);
        } catch (Exception e) {
            trackingMetrics.recordRedisFailure();
            logger.error("[TRACKING_DIAG] stage=ASSIGNMENT_REDIS_FAIL bookingId={} error={}", bookingId,
                    e.getMessage());
            throw new TrackingAuthorizationUnavailableException(
                    "Unable to validate booking assignment in Redis for booking " + bookingId, e);
        }
    }

    public Map<String, Object> processLocationBatch(String bookingId, List<LocationPayload> fixes,
            String authenticatedUserId) {
        if (bookingId == null || bookingId.isBlank()) {
            throw new IllegalArgumentException("bookingId cannot be blank");
        }
        if (fixes == null || fixes.isEmpty()) {
            throw new IllegalArgumentException("fixes batch cannot be empty");
        }
        if (fixes.size() > 120) {
            throw new IllegalArgumentException("fixes batch size exceeds maximum of 120 buffered points");
        }

        validateAssignmentAndResolveDestination(bookingId, authenticatedUserId);

        List<LocationPayload> sorted = new ArrayList<>(fixes);
        sorted.removeIf(Objects::isNull);
        sorted.sort((a, b) -> {
            Long seqA = extractInboundClientSequence(a);
            Long seqB = extractInboundClientSequence(b);
            if (seqA != null && seqB != null && !seqA.equals(seqB)) {
                return Long.compare(seqA, seqB);
            }
            long tsA = a.getTimestamp() != null ? a.getTimestamp() : 0L;
            long tsB = b.getTimestamp() != null ? b.getTimestamp() : 0L;
            return Long.compare(tsA, tsB);
        });

        int accepted = 0;
        int rejected = 0;
        LocationPayload latestSaved = null;

        for (int i = 0; i < sorted.size(); i++) {
            LocationPayload candidate = sorted.get(i);
            candidate.setBookingId(bookingId);
            candidate.setWorkerId(authenticatedUserId);
            candidate.setPartnerId(authenticatedUserId);
            boolean isFinal = (i == sorted.size() - 1);
            try {
                Long prevSeq = activeLocationsMap.containsKey(bookingId)
                        ? activeLocationsMap.get(bookingId).getSequenceNumber()
                        : null;
                LocationPayload out = processLocationUpdateInternal(bookingId, candidate, authenticatedUserId, isFinal);
                if (out != null && !Objects.equals(prevSeq, out.getSequenceNumber())) {
                    accepted++;
                    latestSaved = out;
                } else {
                    rejected++;
                }
            } catch (IllegalArgumentException | RateLimitExceededException ex) {
                rejected++;
            }
        }

        if (latestSaved != null && sorted.size() > 1) {
            LocationPayload lastAttempt = sorted.get(sorted.size() - 1);
            if (!Objects.equals(latestSaved.getTimestamp(), lastAttempt.getTimestamp())) {
                broadcastLocationFrame(bookingId, latestSaved, latestSaved.getSequenceNumber(), 0L, System.currentTimeMillis());
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "SUCCESS");
        result.put("bookingId", bookingId);
        result.put("receivedCount", fixes.size());
        result.put("acceptedCount", accepted);
        result.put("rejectedCount", rejected);
        result.put("latest", latestSaved != null ? latestSaved : getLatestLocation(bookingId));
        return result;
    }

    public LocationPayload processLocationUpdate(String bookingId, LocationPayload payload,
            String authenticatedUserId) {
        return processLocationUpdateInternal(bookingId, payload, authenticatedUserId, true);
    }

    private static Long extractInboundClientSequence(LocationPayload payload) {
        if (payload == null) {
            return null;
        }
        if (payload.getClientSequence() != null) {
            return payload.getClientSequence();
        }
        return payload.getSequenceNumber();
    }

    private LocationPayload processLocationUpdateInternal(String bookingId, LocationPayload payload,
            String authenticatedUserId, boolean broadcast) {
        if (payload == null) {
            throw new IllegalArgumentException("Payload cannot be null");
        }

        if (bookingId == null || bookingId.isBlank()) {
            throw new IllegalArgumentException("bookingId cannot be blank");
        }

        Long inboundClientSeq = extractInboundClientSequence(payload);
        if (inboundClientSeq != null && (inboundClientSeq <= 0 || inboundClientSeq > 9007199254740991L)) {
            throw new IllegalArgumentException("Invalid GPS client sequence");
        }
        payload.setClientSequence(inboundClientSeq);
        // Only server-validated input may supply raw coordinates for route and arrival calculations.
        payload.setRawLat(null);
        payload.setRawLng(null);
        payload.setBookingId(bookingId);

        long receiptMs = System.currentTimeMillis();
        payload.setServerTimestamp(receiptMs);

        Double rawLatObj = payload.getLat();
        Double rawLngObj = payload.getLng();
        if (rawLatObj == null || rawLngObj == null ||
                Double.isNaN(rawLatObj) || Double.isInfinite(rawLatObj) ||
                Double.isNaN(rawLngObj) || Double.isInfinite(rawLngObj) ||
                rawLatObj < -90.0 || rawLatObj > 90.0 ||
                rawLngObj < -180.0 || rawLngObj > 180.0) {
            trackingMetrics.recordRejected("invalid_coordinates");
            throw new IllegalArgumentException(String.format(
                    "Invalid GPS coordinates: lat=%s, lng=%s (Must be between -90..90 and -180..180)",
                    rawLatObj, rawLngObj));
        }
        final double rawLat = rawLatObj;
        final double rawLng = rawLngObj;

        if (payload.getAccuracy() != null
                && (payload.getAccuracy() < 0.0 || payload.getAccuracy() > maxAccuracyMeters)) {
            trackingMetrics.recordRejected("accuracy_exceeded");
            logger.warn(
                    "[tracking] Rejected invalid/poor-accuracy GPS fix for booking {}: accuracy={}m (threshold={}m)",
                    bookingId, payload.getAccuracy(), maxAccuracyMeters);
            throw new IllegalArgumentException(String.format(
                    "GPS accuracy %.1fm is invalid or exceeds maximum allowed %.1fm — fix rejected",
                    payload.getAccuracy(), maxAccuracyMeters));
        }

        if (payload.getBearing() != null) {
            double b = payload.getBearing();
            if (Double.isNaN(b) || Double.isInfinite(b)) {
                payload.setBearing(0.0);
            } else {
                b = b % 360.0;
                if (b < 0.0)
                    b += 360.0;
                payload.setBearing(Math.round(b * 10.0) / 10.0);
            }
        }

        if (payload.getSpeed() != null) {
            double s = payload.getSpeed();
            if (Double.isNaN(s) || Double.isInfinite(s) || s < 0.0) {
                payload.setSpeed(0.0);
            } else if (s > 45.0) {
                logger.warn("[tracking] High speed fix reported for booking {}: {} m/s ({} km/h)",
                        bookingId, s, Math.round(s * 3.6));
            }
        }

        String effectiveWorkerId;
        if (authenticatedUserId != null && !authenticatedUserId.isBlank()) {
            effectiveWorkerId = authenticatedUserId.trim();
            payload.setWorkerId(effectiveWorkerId);
            payload.setPartnerId(effectiveWorkerId);
        } else {
            effectiveWorkerId = payload.getEffectiveId();
        }

        payload.setAssignmentWorkerId(null);
        payload.setAssignmentVersion(null);
        AssignmentCheckResult assignmentInfo = validateAssignmentAndResolveDestination(bookingId, authenticatedUserId);
        if (reliabilityEnabled) {
            payload.setAssignmentWorkerId(assignmentInfo.assignedWorkerId());
            payload.setAssignmentVersion(assignmentInfo.assignmentVersion());
        }

        String assignmentKey = "tracking:assignment:" + bookingId;
        String assignmentJson = assignmentInfo.assignmentJson();

        Object bookingLock = bookingLocks.computeIfAbsent(bookingId, k -> new Object());
        LocationPayload broadcastPayload;
        long seq;

        synchronized (bookingLock) {
            long now = System.currentTimeMillis();
            if (reliabilityEnabled && (payload.getTimestamp() == null || payload.getTimestamp() <= 0 ||
                    payload.getTimestamp() > now + 5_000 || payload.getTimestamp() < now - 30_000)) {
                trackingMetrics.recordRejected("stale_timestamp");
                throw new IllegalArgumentException("A recent, genuine device timestamp is required");
            }
            long clientTimestamp = payload.getTimestamp() != null ? payload.getTimestamp() : now;
            long effectiveTimestamp = Math.min(clientTimestamp, now + 5000);
            payload.setTimestamp(effectiveTimestamp);

            LocationPayload latestExisting = reliabilityEnabled
                    ? readFencedSnapshot(bookingId, assignmentJson)
                    : loadLatestLocationFromCacheOrRedis(bookingId);
            LocationPayload local = activeLocationsMap.get(bookingId);
            boolean resetFilter = reliabilityEnabled && (latestExisting == null || local == null
                    || !Objects.equals(local.getAssignmentVersion(), payload.getAssignmentVersion())
                    || !Objects.equals(local.getAssignmentWorkerId(), payload.getAssignmentWorkerId())
                    || !Objects.equals(local.getSequenceNumber(), latestExisting.getSequenceNumber()));
            if (inboundClientSeq != null) {
                // A new assignment must never inherit the previous device's sequence floor.
                Long prevClientSeq = reliabilityEnabled ? null : lastClientSequences.get(bookingId);
                if (prevClientSeq == null && latestExisting != null) {
                    prevClientSeq = latestExisting.getClientSequence();
                }
                if (prevClientSeq != null && inboundClientSeq <= prevClientSeq) {
                    trackingMetrics.recordRejected("client_sequence");
                    logger.warn("[TRACKING_DIAG] stage=CLIENT_SEQ_REJECT bookingId={} incomingClientSeq={} lastClientSeq={}",
                            bookingId, inboundClientSeq, prevClientSeq);
                    if (reliabilityEnabled) {
                        throw new IllegalArgumentException("Duplicate or out-of-order GPS sequence");
                    }
                    LocationPayload cached = loadLatestLocationFromCacheOrRedis(bookingId);
                    return cached != null ? cached : payload;
                }
            }

            String dedupFingerprint = String.format(Locale.US, "%s:%.6f:%.6f:%d", bookingId, rawLat, rawLng,
                    effectiveTimestamp);
            Long prevSeen;
            synchronized (deduplicationCache) {
                prevSeen = deduplicationCache.get(dedupFingerprint);
            }
            if (!reliabilityEnabled && prevSeen != null && (now - prevSeen) < 60_000) {
                trackingMetrics.recordRejected("duplicate");
                logger.debug("[TRACKING_DIAG] stage=DEDUP_DROP bookingId={}", bookingId);
                LocationPayload cached = activeLocationsMap.get(bookingId);
                return cached != null ? cached : payload;
            }

            double prevRawLat = latestExisting != null
                    ? (latestExisting.getRawLat() != null ? latestExisting.getRawLat() : latestExisting.getLat())
                    : rawLat;
            double prevRawLng = latestExisting != null
                    ? (latestExisting.getRawLng() != null ? latestExisting.getRawLng() : latestExisting.getLng())
                    : rawLng;

            if (latestExisting != null && latestExisting.getTimestamp() != null) {
                if (effectiveTimestamp <= latestExisting.getTimestamp()) {
                    trackingMetrics.recordRejected("out_of_order");
                    logger.warn("[TRACKING_DIAG] stage=STALE_TS_REJECT bookingId={} incomingTs={} cachedTs={}",
                            bookingId, effectiveTimestamp, latestExisting.getTimestamp());
                    if (reliabilityEnabled) {
                        throw new IllegalArgumentException("Duplicate or out-of-order GPS fix");
                    }
                    return latestExisting;
                }

                long dtMs = effectiveTimestamp - latestExisting.getTimestamp();
                if (dtMs > 0 && dtMs < 300_000) {
                    double distanceMeters = haversine(prevRawLat, prevRawLng, rawLat, rawLng) * 1000.0;
                    double speedMps = distanceMeters / (dtMs / 1000.0);
                    if (distanceMeters > 300.0 && speedMps > 55.0) {
                        trackingMetrics.recordRejected("teleport");
                        logger.warn("[TRACKING_DIAG] stage=TELEPORT_REJECT bookingId={} movedMeters={} dtMs={} kmh={}",
                                bookingId, Math.round(distanceMeters), dtMs, Math.round(speedMps * 3.6));
                        if (reliabilityEnabled) {
                            throw new IllegalArgumentException("Implausible GPS movement");
                        }
                        return latestExisting;
                    }
                }

                double movedDistMeters = haversine(prevRawLat, prevRawLng, rawLat, rawLng) * 1000.0;
                boolean bearingSame = Objects.equals(latestExisting.getBearing(), payload.getBearing());
                if (!reliabilityEnabled && movedDistMeters < STATIONARY_NOISE_THRESHOLD_METERS && bearingSame &&
                        (effectiveTimestamp - latestExisting.getTimestamp() < 3000)) {
                    latestExisting.setTimestamp(effectiveTimestamp);
                    activeLocationsMap.put(bookingId, latestExisting);
                    locationLastAccessMap.put(bookingId, now);
                    trackingMetrics.recordRejected("stationary");
                    logger.debug("[TRACKING_DIAG] stage=STATIONARY_SUPPRESS bookingId={}", bookingId);
                    return latestExisting;
                }
            }

            String rateLimitKey = (effectiveWorkerId != null && !effectiveWorkerId.isBlank()) ? effectiveWorkerId
                    : bookingId;
            checkSlidingWindowRateLimit(rateLimitKey, rawLat, rawLng, latestExisting, prevRawLat, prevRawLng);

            double finalLat = rawLat;
            double finalLng = rawLng;
            double kalmanAdjustmentMeters = 0.0;
            if (kalmanEnabled) {
                if (resetFilter) kalmanFilters.remove(bookingId);
                GpsKalmanFilter filter = kalmanFilters.computeIfAbsent(bookingId, k -> new GpsKalmanFilter());
                GpsKalmanFilter.FilteredFix smoothed = filter.filter(rawLat, rawLng, payload.getAccuracy(), effectiveTimestamp);
                finalLat = smoothed.lat();
                finalLng = smoothed.lng();
                kalmanAdjustmentMeters = smoothed.adjustmentMeters();
                payload.setRawLat(rawLat);
                payload.setRawLng(rawLng);
            }
            payload.setLat(finalLat);
            payload.setLng(finalLng);

            payload.setDistanceKm(null);
            payload.setEtaMinutes(null);
            payload.setTrackingActive(true);
            payload.setStatus("TRACKING");

            long fixAgeMs = Math.max(0L, now - effectiveTimestamp);
            payload.setFresh(fixAgeMs <= freshnessTargetSeconds * 1000L);
            payload.setStale(fixAgeMs > staleWarningSeconds * 1000L);
            boolean nearDestination = assignmentInfo.customerLat() != null && assignmentInfo.customerLng() != null
                    && (haversine(rawLat, rawLng, assignmentInfo.customerLat(), assignmentInfo.customerLng()) * 1000.0) <= nearbyRadiusMeters;
            int uploadCadenceMs = nearDestination ? nearDestinationUploadIntervalMs : normalUploadIntervalMs;
            payload.setRecommendedUploadIntervalMs(uploadCadenceMs);
            payload.setRecommendedPollIntervalMs(restFallbackPollMs);
            payload.setRecommendedAnimationMs(computeRecommendedAnimationMs(nearDestination, payload.getSpeed()));

            String geohash = GeohashUtils.encode(finalLat, finalLng, 7);
            payload.setGeohash(geohash);

            AtomicLong counter = sequenceCounters.computeIfAbsent(bookingId, k -> new AtomicLong(0L));
            long floor = 0L;
            if (latestExisting != null && latestExisting.getSequenceNumber() != null) {
                floor = Math.max(floor, latestExisting.getSequenceNumber());
            }
            try {
                String redisSeqRaw = redisTemplate.opsForValue().get("tracking:seq:" + bookingId);
                if (redisSeqRaw != null && !redisSeqRaw.isBlank()) {
                    floor = Math.max(floor, Long.parseLong(redisSeqRaw.trim()));
                }
            } catch (Exception ignored) {
            }
            final long seqFloor = floor;
            counter.updateAndGet(cur -> Math.max(cur, seqFloor));
            seq = counter.incrementAndGet();
            payload.setSequenceNumber(seq);

            String serializedPayload;
            try {
                serializedPayload = objectMapper.writeValueAsString(payload);
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException("Failed to serialize GPS payload", e);
            }

            long persistStartMs = System.currentTimeMillis();
            try {
                persistLatestLocationDurable(bookingId, seq, serializedPayload, assignmentJson);
            } catch (RuntimeException failure) {
                // An uncommitted or reassigned point must not affect the next displayed position.
                kalmanFilters.remove(bookingId);
                throw failure;
            }
            long persistLatencyMs = System.currentTimeMillis() - persistStartMs;

            synchronized (deduplicationCache) {
                deduplicationCache.put(dedupFingerprint, now);
            }
            if (inboundClientSeq != null) {
                lastClientSequences.put(bookingId, inboundClientSeq);
            }

            payload.setDeviceGpsState("OK");

            spatialGeohashIndex.computeIfAbsent(geohash, k -> ConcurrentHashMap.newKeySet()).add(bookingId);
            if (latestExisting != null && latestExisting.getGeohash() != null
                    && !latestExisting.getGeohash().equals(geohash)) {
                Set<String> oldBucket = spatialGeohashIndex.get(latestExisting.getGeohash());
                if (oldBucket != null) {
                    oldBucket.remove(bookingId);
                    if (oldBucket.isEmpty()) {
                        spatialGeohashIndex.remove(latestExisting.getGeohash());
                    }
                }
            }

            activeLocationsMap.put(bookingId, payload);
            locationLastAccessMap.put(bookingId, now);

            Deque<LocationPayload> history = locationHistoryMap.computeIfAbsent(bookingId,
                    k -> new ConcurrentLinkedDeque<>());
            history.addLast(payload);
            while (history.size() > MAX_HISTORY_ENTRIES) {
                history.pollFirst();
            }

            if (activeLocationsMap.size() > MAX_L1_CAPACITY) {
                pruneStaleL1Entries(now);
            }

            processedEventsCount.incrementAndGet();
            broadcastPayload = payload;

            long e2eLatencyMs = System.currentTimeMillis() - receiptMs;
            trackingMetrics.recordAccepted(e2eLatencyMs, persistLatencyMs, fixAgeMs, kalmanAdjustmentMeters);

            if (reliabilityEnabled) {
                try {
                    if (!Objects.equals(assignmentJson, redisTemplate.opsForValue().get(assignmentKey))) {
                        return broadcastPayload;
                    }
                } catch (Exception e) {
                    return broadcastPayload;
                }
            }

            if (broadcast) {
                broadcastLocationFrame(bookingId, broadcastPayload, seq, persistLatencyMs, receiptMs);
            }

            enqueueCoalescedGeoWrite(bookingId, effectiveWorkerId, broadcastPayload);
        }

        return broadcastPayload;
    }

    private int computeRecommendedAnimationMs(boolean nearDestination, Double speedMps) {
        int raw = nearDestination ? 650 : 850;
        if (speedMps != null && speedMps > 12.0) {
            raw = 650;
        } else if (speedMps != null && speedMps < 2.0) {
            raw = 900;
        }
        return Math.max(markerAnimationMinMs, Math.min(markerAnimationMaxMs, raw));
    }

    private void broadcastLocationFrame(String bookingId, LocationPayload broadcastPayload, long seq,
            long persistLatencyMs, long receiptMs) {
        long broadcastStartMs = System.currentTimeMillis();
        try {
            messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, broadcastPayload);
            messagingTemplate.convertAndSend("/topic/track/" + bookingId, broadcastPayload);
            messagingTemplate.convertAndSend("/topic/tracking/booking/" + bookingId, broadcastPayload);

            try {
                Map<String, Object> bridgeMsg = new HashMap<>();
                bridgeMsg.put("destination", "/topic/tracking/" + bookingId);
                bridgeMsg.put("bookingId", bookingId);
                bridgeMsg.put("payload", broadcastPayload);
                redisTemplate.convertAndSend("ws:broadcast:tracking", objectMapper.writeValueAsString(bridgeMsg));
            } catch (Exception redisEx) {
                logger.warn("[TRACKING_DIAG] stage=PUBSUB_RELAY_WARN bookingId={} seq={} error={}",
                        bookingId, seq, redisEx.getMessage());
            }

            long broadcastLatencyMs = System.currentTimeMillis() - broadcastStartMs;
            long e2eLatencyMs = System.currentTimeMillis() - receiptMs;
            logger.debug(
                    "[TRACKING_DIAG] stage=PERSIST_AND_BROADCAST bookingId={} seq={} persistMs={} broadcastMs={} e2eMs={}",
                    bookingId, seq, persistLatencyMs, broadcastLatencyMs, e2eLatencyMs);
        } catch (Exception e) {
            logger.warn("[TRACKING_DIAG] stage=STOMP_BROADCAST_WARN bookingId={} seq={} error={}",
                    bookingId, seq, e.getMessage());
        }
    }

    public Map<String, Object> reportDeviceGpsStatus(String bookingId, String rawState, String authenticatedUserId) {
        if (bookingId == null || bookingId.isBlank()) {
            throw new IllegalArgumentException("bookingId is required");
        }
        String normalized = rawState == null ? "" : rawState.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("OK", "GPS_DISABLED", "PERMISSION_DENIED").contains(normalized)) {
            throw new IllegalArgumentException("state must be one of OK, PERMISSION_DENIED, GPS_DISABLED");
        }

        validateAssignmentAndResolveDestination(bookingId, authenticatedUserId);

        try {
            redisTemplate.opsForValue().set(DEVICE_STATUS_PREFIX + bookingId, normalized, DEVICE_STATUS_TTL);
        } catch (Exception e) {
            trackingMetrics.recordRedisFailure();
            throw new TrackingPersistenceUnavailableException(
                    "Unable to persist device GPS status for booking " + bookingId, e);
        }

        if (!"OK".equals(normalized)) {
            trackingMetrics.recordDeviceGpsDisabled();

            if (authenticatedUserId != null && !authenticatedUserId.isBlank()) {
                Map<String, Object> workerAlert = new LinkedHashMap<>();
                workerAlert.put("type", "GPS_DISABLED_ALERT");
                workerAlert.put("bookingId", bookingId);
                workerAlert.put("deviceGpsState", normalized);
                workerAlert.put("actionRequired", "ENABLE_LOCATION_SERVICES");
                workerAlert.put("message", "PERMISSION_DENIED".equals(normalized)
                        ? "Location permission is denied. Enable location access so the customer can see your arrival."
                        : "Device GPS is turned off. Please enable Location Services immediately.");
                workerAlert.put("timestamp", System.currentTimeMillis());
                try {
                    messagingTemplate.convertAndSend("/topic/worker/" + authenticatedUserId.trim() + "/tracking", workerAlert);
                    messagingTemplate.convertAndSend("/topic/worker/" + authenticatedUserId.trim() + "/stream", workerAlert);
                } catch (Exception ignored) {
                }
            }

            LocationPayload current = loadLatestLocationFromCacheOrRedis(bookingId);
            LocationPayload staleFrame = LocationPayload.builder()
                    .bookingId(bookingId)
                    .workerId(authenticatedUserId)
                    .partnerId(authenticatedUserId)
                    .lat(current != null ? current.getLat() : null)
                    .lng(current != null ? current.getLng() : null)
                    .bearing(current != null ? current.getBearing() : null)
                    .timestamp(current != null ? current.getTimestamp() : System.currentTimeMillis())
                    .serverTimestamp(System.currentTimeMillis())
                    .sequenceNumber(current != null ? current.getSequenceNumber() : null)
                    .trackingActive(true)
                    .status("STALE")
                    .fresh(false)
                    .stale(true)
                    .deviceGpsState(normalized)
                    .recommendedPollIntervalMs(restFallbackPollMs)
                    .message("Partner location signal unavailable (" + normalized + ")")
                    .build();
            if (current != null) {
                current.setStale(true);
                current.setFresh(false);
                current.setDeviceGpsState(normalized);
                current.setStatus("STALE");
                activeLocationsMap.put(bookingId, current);
            }
            try {
                messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, staleFrame);
                messagingTemplate.convertAndSend("/topic/track/" + bookingId, staleFrame);
                messagingTemplate.convertAndSend("/topic/tracking/booking/" + bookingId, staleFrame);
            } catch (Exception ignored) {
            }
        }

        return Map.of(
                "bookingId", bookingId,
                "deviceGpsState", normalized,
                "stale", !"OK".equals(normalized));
    }

    public void handleControlSignal(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return;
        }
        try {
            JsonNode node = objectMapper.readTree(rawJson);
            String bookingId = node.path("bookingId").asText("").trim();
            String action = node.path("action").asText("").trim().toUpperCase(Locale.ROOT);
            String reason = node.path("reason").asText("STOPPED").trim();
            if (bookingId.isEmpty() || action.isEmpty()) {
                return;
            }
            switch (action) {
                case "REASSIGNED", "RESET" -> resetForReassignment(bookingId);
                case "STOP", "CANCELLED", "ARRIVED", "COMPLETED" -> stopTracking(bookingId, reason);
                default -> logger.debug("Ignored unknown tracking control action {} for booking {}", action, bookingId);
            }
        } catch (Exception e) {
            logger.warn("Failed to parse tracking control signal: {}", e.getClass().getSimpleName());
        }
    }

    public void resetForReassignment(String bookingId) {
        if (bookingId == null || bookingId.isBlank()) {
            return;
        }
        evictBookingState(bookingId);
        bookingLocks.remove(bookingId);

        LocationPayload resetEvent = LocationPayload.builder()
                .bookingId(bookingId)
                .trackingActive(false)
                .status("REASSIGNING")
                .message("Partner reassigned; resetting live tracking state")
                .serverTimestamp(System.currentTimeMillis())
                .build();
        try {
            messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, resetEvent);
            messagingTemplate.convertAndSend("/topic/track/" + bookingId, resetEvent);
            messagingTemplate.convertAndSend("/topic/tracking/booking/" + bookingId, resetEvent);
        } catch (Exception ignored) {
        }
    }

    private void evictBookingState(String bookingId) {
        LocationPayload removed = activeLocationsMap.remove(bookingId);
        if (removed != null && removed.getGeohash() != null) {
            Set<String> bucket = spatialGeohashIndex.get(removed.getGeohash());
            if (bucket != null) {
                bucket.remove(bookingId);
                if (bucket.isEmpty()) {
                    spatialGeohashIndex.remove(removed.getGeohash());
                }
            }
        }
        locationLastAccessMap.remove(bookingId);
        locationHistoryMap.remove(bookingId);
        sequenceCounters.remove(bookingId);
        lastClientSequences.remove(bookingId);
        kalmanFilters.remove(bookingId);
    }

    private void pruneStaleL1Entries(long now) {
        long cutoff = now - TRACKING_TTL.toMillis();
        locationLastAccessMap.entrySet().removeIf(entry -> {
            if (entry.getValue() < cutoff) {
                String bId = entry.getKey();
                activeLocationsMap.remove(bId);
                locationHistoryMap.remove(bId);
                sequenceCounters.remove(bId);
                lastClientSequences.remove(bId);
                kalmanFilters.remove(bId);
                return true;
            }
            return false;
        });
    }

    private void checkSlidingWindowRateLimit(String rateLimitKey, double rawLat, double rawLng,
            LocationPayload previous, double prevRawLat, double prevRawLng) {
        long nowHard = System.currentTimeMillis();
        Deque<Long> hard = partnerHardWindows.computeIfAbsent(rateLimitKey, k -> new ConcurrentLinkedDeque<>());
        synchronized (hard) {
            while (!hard.isEmpty() && hard.peekFirst() < nowHard - 60_000L) {
                hard.pollFirst();
            }
            if (hard.size() >= hardMaxUpdatesPerMinute) {
                trackingMetrics.recordRejected("rate_limited");
                throw new RateLimitExceededException(String.format(
                        "GPS update hard limit exceeded for partner %s: %d updates per minute", rateLimitKey,
                        hardMaxUpdatesPerMinute));
            }
            hard.addLast(nowHard);
        }

        if (previous != null && previous.getLat() != null && previous.getLng() != null) {
            double distanceMovedMeters = haversine(prevRawLat, prevRawLng, rawLat, rawLng) * 1000.0;
            if (distanceMovedMeters >= movementThresholdMeters) {
                return;
            }
        }

        long now = System.currentTimeMillis();
        long windowStart = now - (windowSeconds * 1000L);

        Deque<Long> window = partnerRateLimitWindows.computeIfAbsent(rateLimitKey, k -> new ConcurrentLinkedDeque<>());
        synchronized (window) {
            while (!window.isEmpty() && window.peekFirst() < windowStart) {
                window.pollFirst();
            }

            if (window.size() >= maxUpdates) {
                trackingMetrics.recordRejected("rate_limited");
                throw new RateLimitExceededException(String.format(
                        "GPS update rate limit exceeded for partner %s: %d updates within %ds window",
                        rateLimitKey, maxUpdates, windowSeconds));
            }

            window.addLast(now);
        }
    }

    private static String assignmentVersion(JsonNode assignment) {
        return assignment.path("updatedAt").asText(assignment.path("acceptedAt").asText(""));
    }

    private LocationPayload readFencedSnapshot(String bookingId, String assignmentJson) {
        try {
            List<String> state = redisTemplate.opsForValue().multiGet(
                    List.of("tracking:assignment:" + bookingId, "tracking:booking:" + bookingId));
            if (state == null || state.size() != 2 || !Objects.equals(state.get(0), assignmentJson)) {
                throw new TrackingAuthorizationUnavailableException("Assignment changed; retry authorization", null);
            }
            if (state.get(1) == null) return null;
            JsonNode assignment = objectMapper.readTree(assignmentJson);
            LocationPayload fix = objectMapper.readValue(state.get(1), LocationPayload.class);
            if (!Objects.equals(bookingId, fix.getBookingId())) return null;
            String assignedWorker = assignment.path("workerId").asText("");
            String assignedUser = assignment.path("userId").asText("");
            if ((!assignedUser.equalsIgnoreCase(fix.getEffectiveId()) &&
                    !assignedWorker.equalsIgnoreCase(fix.getEffectiveId())) ||
                    !Objects.equals(assignedWorker, fix.getAssignmentWorkerId()) ||
                    !Objects.equals(assignmentVersion(assignment), fix.getAssignmentVersion())) return null;
            return enrichFreshness(bookingId, fix);
        } catch (TrackingAuthorizationUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new TrackingPersistenceUnavailableException("Unable to read authoritative tracking snapshot", e);
        }
    }

    public LocationPayload getLatestLocation(String bookingId) {
        return getLatestLocation(bookingId, null, false);
    }

    public LocationPayload getLatestLocation(String bookingId, String callerId, boolean admin) {
        if (bookingId == null || bookingId.isBlank()) {
            return null;
        }

        String assignmentKey = "tracking:assignment:" + bookingId;
        try {
            String assignmentJson = redisTemplate.opsForValue().get(assignmentKey);
            if (assignmentJson != null && !assignmentJson.isBlank()) {
                JsonNode assignmentNode = objectMapper.readTree(assignmentJson);
                if (reliabilityEnabled && callerId != null && !admin &&
                        !callerId.equalsIgnoreCase(assignmentNode.path("customerId").asText("")) &&
                        !callerId.equalsIgnoreCase(assignmentNode.path("userId").asText("")) &&
                        !callerId.equalsIgnoreCase(assignmentNode.path("workerId").asText(""))) {
                    throw new SecurityException("Caller is no longer assigned to this booking");
                }
                if ("SCHEDULED".equalsIgnoreCase(assignmentNode.path("bookingType").asText(""))) {
                    evictBookingState(bookingId);
                    return LocationPayload.builder()
                            .bookingId(bookingId)
                            .trackingActive(false)
                            .status("SCHEDULED_NO_TRACKING")
                            .message("Live tracking is disabled for scheduled bookings.")
                            .build();
                }
                String status = assignmentNode.path("status").asText("").trim();
                String normalizedStatus = status.toUpperCase(Locale.ROOT);
                boolean trackingActive = assignmentNode.has("trackingActive")
                        ? assignmentNode.path("trackingActive").asBoolean(true)
                        : true;
                if (TERMINAL_BOOKING_STATUSES.contains(normalizedStatus) || !trackingActive) {
                    evictBookingState(bookingId);
                    return LocationPayload.builder()
                            .bookingId(bookingId)
                            .trackingActive(false)
                            .status(!status.isBlank() ? status : "CLOSED")
                            .message("Tracking ended: booking status is " + (!status.isBlank() ? status : "INACTIVE"))
                            .build();
                }
                if (reliabilityEnabled) {
                    return "ON_THE_WAY".equals(normalizedStatus) ? readFencedSnapshot(bookingId, assignmentJson) : null;
                }
            } else if (reliabilityEnabled) {
                return null;
            }
        } catch (SecurityException | TrackingAuthorizationUnavailableException | TrackingPersistenceUnavailableException e) {
            throw e;
        } catch (Exception e) {
            if (reliabilityEnabled) {
                throw new TrackingAuthorizationUnavailableException("Unable to read assignment", e);
            }
            logger.warn("Could not check assignment state in getLatestLocation for booking {}: {}", bookingId,
                    e.getMessage());
        }

        return enrichFreshness(bookingId, loadLatestLocationFromCacheOrRedis(bookingId));
    }

    private LocationPayload enrichFreshness(String bookingId, LocationPayload latest) {
        if (latest != null && Boolean.TRUE.equals(latest.getTrackingActive())) {
            long now = System.currentTimeMillis();
            long refTs = latest.getServerTimestamp() != null && latest.getServerTimestamp() > 0
                    ? latest.getServerTimestamp()
                    : (latest.getTimestamp() != null ? latest.getTimestamp() : now);
            long ageMs = Math.max(0L, now - refTs);
            String deviceState = readDeviceStatus(bookingId);
            boolean gpsOff = "GPS_DISABLED".equals(deviceState) || "PERMISSION_DENIED".equals(deviceState);
            boolean isStale = ageMs > (staleWarningSeconds * 1000L) || (gpsOff && ageMs > 10_000L);
            latest.setFresh(!isStale && ageMs <= (freshnessTargetSeconds * 1000L));
            latest.setStale(isStale);
            if (deviceState != null) {
                latest.setDeviceGpsState(deviceState);
            }
            if (latest.getRecommendedPollIntervalMs() == null) {
                latest.setRecommendedPollIntervalMs(restFallbackPollMs);
            }
            if (latest.getRecommendedAnimationMs() == null) {
                latest.setRecommendedAnimationMs(computeRecommendedAnimationMs(false, latest.getSpeed()));
            }
        }
        return latest;
    }

    private String readDeviceStatus(String bookingId) {
        try {
            return redisTemplate.opsForValue().get(DEVICE_STATUS_PREFIX + bookingId);
        } catch (Exception ignored) {
            return null;
        }
    }

    private LocationPayload loadLatestLocationFromCacheOrRedis(String bookingId) {
        LocationPayload cached = activeLocationsMap.get(bookingId);
        if (cached != null) {
            Long lastAccess = locationLastAccessMap.get(bookingId);
            if (lastAccess != null && (System.currentTimeMillis() - lastAccess) < TRACKING_TTL.toMillis()) {
                locationLastAccessMap.put(bookingId, System.currentTimeMillis());
                return cached;
            } else {
                activeLocationsMap.remove(bookingId);
                locationLastAccessMap.remove(bookingId);
            }
        }

        try {
            String raw = redisTemplate.opsForValue().get("homeease:tracking:" + bookingId + ":location");
            if (raw == null || raw.isBlank()) {
                raw = redisTemplate.opsForValue().get("tracking:booking:" + bookingId);
            }
            if (raw != null && !raw.isBlank()) {
                String trimmed = raw.trim();
                LocationPayload payload = null;
                if (trimmed.startsWith("{")) {
                    payload = objectMapper.readValue(trimmed, LocationPayload.class);
                } else if (trimmed.contains(",")) {
                    String[] parts = trimmed.split(",");
                    if (parts.length >= 2) {
                        payload = LocationPayload.builder()
                                .bookingId(bookingId)
                                .lat(Double.parseDouble(parts[0].trim()))
                                .lng(Double.parseDouble(parts[1].trim()))
                                .timestamp(System.currentTimeMillis())
                                .trackingActive(true)
                                .status("TRACKING")
                                .build();
                    }
                }

                if (payload != null) {
                    activeLocationsMap.put(bookingId, payload);
                    locationLastAccessMap.put(bookingId, System.currentTimeMillis());
                    return payload;
                }
            }
        } catch (Exception e) {
            trackingMetrics.recordRedisFailure();
            logger.error("Error reading live location from Redis for booking {}: {}", bookingId, e.getMessage());
        }
        return null;
    }

    Map<String, LocationPayload> snapshotActiveSessions() {
        return new HashMap<>(activeLocationsMap);
    }

    SimpMessagingTemplate messagingTemplate() {
        return messagingTemplate;
    }

    StringRedisTemplate redisTemplate() {
        return redisTemplate;
    }

    ObjectMapper objectMapper() {
        return objectMapper;
    }

    int restFallbackPollMs() {
        return restFallbackPollMs;
    }

    public List<LocationPayload> getRecentHistory(String bookingId) {
        if (bookingId == null || bookingId.isBlank()) {
            return Collections.emptyList();
        }
        Deque<LocationPayload> history = locationHistoryMap.get(bookingId);
        if (history == null) {
            return Collections.emptyList();
        }
        return new ArrayList<>(history);
    }

    public List<Map<String, Object>> findNearestWorkers(double lat, double lng, double radiusKm, int limit) {
        List<Map<String, Object>> results = new ArrayList<>();
        try {
            Circle circle = new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS));
            RedisGeoCommands.GeoRadiusCommandArgs args = RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs()
                    .includeDistance()
                    .includeCoordinates()
                    .sortAscending()
                    .limit(limit > 0 ? limit : 10);

            GeoResults<RedisGeoCommands.GeoLocation<String>> geoResults = redisTemplate.opsForGeo()
                    .radius(GEO_WORKERS_KEY, circle, args);
            if (geoResults != null) {
                Set<String> alive = null;
                if (enforcePresence) {
                    List<String> names = new ArrayList<>();
                    for (var r : geoResults) {
                        names.add(r.getContent().getName());
                    }
                    alive = new HashSet<>();
                    if (!names.isEmpty()) {
                        List<String> keys = new ArrayList<>(names.size());
                        for (String n : names) {
                            keys.add("worker:heartbeat:" + n);
                        }
                        List<String> values = redisTemplate.opsForValue().multiGet(keys);
                        for (int i = 0; values != null && i < values.size() && i < names.size(); i++) {
                            if (values.get(i) != null) {
                                alive.add(names.get(i));
                            }
                        }
                    }
                }
                for (var geoResult : geoResults) {
                    if (alive != null && !alive.contains(geoResult.getContent().getName())) {
                        continue;
                    }
                    Map<String, Object> item = new HashMap<>();
                    item.put("workerId", geoResult.getContent().getName());
                    item.put("distanceKm", Math.round(geoResult.getDistance().getValue() * 100.0) / 100.0);
                    if (geoResult.getContent().getPoint() != null) {
                        item.put("lat", geoResult.getContent().getPoint().getY());
                        item.put("lng", geoResult.getContent().getPoint().getX());
                    }
                    results.add(item);
                }
            }
        } catch (Exception e) {
            trackingMetrics.recordRedisFailure();
            logger.warn("Redis GEO proximity query failed: {}", e.getMessage());
        }
        return results;
    }

    public Map<String, Object> calculateDistanceAndEta(String bookingId, double customerLat, double customerLng) {
        Map<String, Object> response = new HashMap<>();
        LocationPayload workerLoc = getLatestLocation(bookingId);

        if (workerLoc == null || workerLoc.getLat() == null || workerLoc.getLng() == null) {
            response.put("found", false);
            response.put("bookingId", bookingId);
            response.put("message", "Worker live location not yet available");
            return response;
        }

        if (Boolean.FALSE.equals(workerLoc.getTrackingActive())) {
            response.put("found", false);
            response.put("bookingId", bookingId);
            response.put("status", workerLoc.getStatus());
            response.put("message", "Booking tracking is closed (" + workerLoc.getStatus() + ")");
            return response;
        }

        double distanceKm = haversine(workerLoc.getLat(), workerLoc.getLng(), customerLat, customerLng);
        int etaMinutes = Math.max(1, (int) Math.round((distanceKm / 25.0) * 60.0) + 2);

        long now = System.currentTimeMillis();
        long refTs = workerLoc.getTimestamp() != null ? workerLoc.getTimestamp() : now;
        long ageMs = Math.max(0L, now - refTs);
        boolean isStale = ageMs > (staleWarningSeconds * 1000L);
        boolean isFresh = ageMs <= (freshnessTargetSeconds * 1000L);

        response.put("found", true);
        response.put("bookingId", bookingId);
        response.put("workerId", workerLoc.getWorkerId());
        response.put("workerLat", workerLoc.getLat());
        response.put("workerLng", workerLoc.getLng());
        response.put("bearing", workerLoc.getBearing() != null ? workerLoc.getBearing() : 0.0);
        response.put("customerLat", customerLat);
        response.put("customerLng", customerLng);
        response.put("distanceKm", Math.round(distanceKm * 100.0) / 100.0);
        response.put("etaMinutes", etaMinutes);
        response.put("lastUpdated", workerLoc.getTimestamp());
        response.put("trackingActive", true);
        response.put("isFresh", isFresh);
        response.put("isStale", isStale);
        response.put("ageSeconds", ageMs / 1000);
        response.put("recommendedPollIntervalMs", restFallbackPollMs);
        if (isStale) {
            response.put("staleNotice", "Location signal has not updated for over " + staleWarningSeconds + " seconds");
        }

        return response;
    }

    public void stopTracking(String bookingId, String reason) {
        if (bookingId == null || bookingId.isBlank())
            return;
        if (reliabilityEnabled) {
            try {
                String raw = redisTemplate.opsForValue().get("tracking:assignment:" + bookingId);
                if (raw == null) return;
                JsonNode assignment = objectMapper.readTree(raw);
                if (assignment.path("trackingActive").asBoolean(true)) {
                    throw new TrackingNotActiveException(assignment.path("status").asText("UNKNOWN"),
                            "Finish travel through the booking lifecycle before stopping tracking.");
                }
                evictBookingState(bookingId);
                return;
            } catch (TrackingNotActiveException e) {
                throw e;
            } catch (Exception e) {
                throw new TrackingAuthorizationUnavailableException("Cannot verify tracking closure", e);
            }
        }
        evictBookingState(bookingId);
        bookingLocks.remove(bookingId);

        try {
            redisTemplate.delete("homeease:tracking:" + bookingId + ":location");
            redisTemplate.delete("tracking:booking:" + bookingId);
            redisTemplate.delete("tracking:seq:" + bookingId);
            redisTemplate.delete(DEVICE_STATUS_PREFIX + bookingId);
        } catch (Exception ignored) {
        }

        LocationPayload closed = LocationPayload.builder()
                .bookingId(bookingId)
                .trackingActive(false)
                .status(reason != null ? reason : "STOPPED")
                .message("Live tracking stopped: " + reason)
                .build();

        try {
            messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, closed);
            messagingTemplate.convertAndSend("/topic/track/" + bookingId, closed);
            messagingTemplate.convertAndSend("/topic/tracking/booking/" + bookingId, closed);

            try {
                Map<String, Object> bridgeMsg = new HashMap<>();
                bridgeMsg.put("destination", "/topic/tracking/" + bookingId);
                bridgeMsg.put("bookingId", bookingId);
                bridgeMsg.put("payload", closed);
                redisTemplate.convertAndSend("ws:broadcast:tracking", objectMapper.writeValueAsString(bridgeMsg));
            } catch (Exception ignored) {
            }
        } catch (Exception ignored) {
        }
    }

    public Map<String, Object> getDrivingRoute(double startLat, double startLng, double destLat, double destLng) {
        if (Double.isNaN(startLat) || Double.isNaN(startLng) || Double.isNaN(destLat) || Double.isNaN(destLng) ||
                startLat < -90.0 || startLat > 90.0 || destLat < -90.0 || destLat > 90.0 ||
                startLng < -180.0 || startLng > 180.0 || destLng < -180.0 || destLng > 180.0) {
            return Map.of(
                    "found", false,
                    "provider", "google",
                    "message", "Invalid coordinate bounds provided for routing");
        }

        String cacheKey = String.format(Locale.US, "%.3f,%.3f->%.3f,%.3f", startLat, startLng, destLat, destLng);
        RouteCacheEntry cached = routeCache.get(cacheKey);
        if (cached != null && !cached.isExpired()) {
            logger.debug("Returning cached driving route for key {}", cacheKey);
            return cached.data;
        }

        String googleKey = getEffectiveGoogleMapsKey();
        if (googleKey.isBlank()) {
            if (cached != null) {
                return markPreservedRouteStale(cached);
            }
            logger.warn("Road routing skipped: GOOGLE_MAPS_API_KEY is not configured");
            return Map.of("found", false, "provider", "google", "message", "Google Maps API key not configured");
        }

        Supplier<Map<String, Object>> supplier = () -> fetchRouteFromGoogle(startLat, startLng, destLat, destLng, googleKey);
        if (retryRegistry != null) {
            Retry retry = retryRegistry.retry(TrackingResilienceConfig.RETRY_GOOGLE_ROUTES);
            supplier = Retry.decorateSupplier(retry, supplier);
        }
        if (circuitBreakerRegistry != null) {
            CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(TrackingResilienceConfig.CB_GOOGLE_ROUTES);
            supplier = CircuitBreaker.decorateSupplier(cb, supplier);
        }

        try {
            Map<String, Object> fresh = supplier.get();
            if (fresh != null && Boolean.TRUE.equals(fresh.get("found"))) {
                fresh.put("stale", false);
                fresh.put("etaAvailable", true);
                fresh.put("etaStale", false);
                routeCache.put(cacheKey, new RouteCacheEntry(fresh, 300_000L));
                return fresh;
            }
        } catch (CallNotPermittedException cbOpen) {
            logger.warn("Google Routes circuit breaker OPEN in tracking service");
        } catch (Exception ex) {
            logger.warn("Google Routes failed in tracking service: {}", sanitizeError(ex));
        }

        if (cached != null && Boolean.TRUE.equals(cached.data.get("found"))) {
            return markPreservedRouteStale(cached);
        }

        return Map.of("found", false, "provider", "google", "etaAvailable", false,
                "message", "Routing service temporarily unavailable and no cached route to preserve");
    }

    private Map<String, Object> markPreservedRouteStale(RouteCacheEntry preserved) {
        trackingMetrics.recordRouteStaleFallback();
        Map<String, Object> degraded = new LinkedHashMap<>(preserved.data);
        degraded.put("cached", true);
        degraded.put("stale", true);
        degraded.put("etaAvailable", false);
        degraded.put("etaStale", true);
        degraded.put("preservedCalculatedAtMs", preserved.computedAtMs);
        degraded.put("staleNotice", "Google Routes temporarily unavailable; showing last valid route with stale ETA");
        return degraded;
    }

    private Map<String, Object> fetchRouteFromGoogle(double startLat, double startLng, double destLat, double destLng,
            String googleKey) {
        Map<String, Object> routesV2 = getGoogleRoutesV2(startLat, startLng, destLat, destLng, googleKey);
        if (routesV2 != null && Boolean.TRUE.equals(routesV2.get("found"))) {
            return routesV2;
        }
        Map<String, Object> googleRes = getGoogleRoadRoute(startLat, startLng, destLat, destLng, googleKey);
        if (googleRes != null && Boolean.TRUE.equals(googleRes.get("found"))) {
            return googleRes;
        }
        throw new IllegalStateException("Google Routes returned no valid route");
    }

    private Map<String, Object> getGoogleRoutesV2(double startLat, double startLng, double destLat, double destLng,
            String key) {
        try {
            String url = "https://routes.googleapis.com/directions/v2:computeRoutes";

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("X-Goog-Api-Key", key);
            headers.set("X-Goog-FieldMask",
                    "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline,routes.legs");

            Map<String, Object> originLatLng = Map.of("latitude", startLat, "longitude", startLng);
            Map<String, Object> originLocation = Map.of("latLng", originLatLng);
            Map<String, Object> origin = Map.of("location", originLocation);

            Map<String, Object> destLatLng = Map.of("latitude", destLat, "longitude", destLng);
            Map<String, Object> destLocation = Map.of("latLng", destLatLng);
            Map<String, Object> dest = Map.of("location", destLocation);

            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("origin", origin);
            requestBody.put("destination", dest);
            requestBody.put("travelMode", "DRIVE");
            requestBody.put("routingPreference", "TRAFFIC_AWARE");

            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);

            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                JsonNode root = objectMapper.readTree(response.getBody());
                JsonNode routes = root.path("routes");
                if (routes.isArray() && routes.size() > 0) {
                    JsonNode firstRoute = routes.get(0);
                    double distanceMeters = firstRoute.path("distanceMeters").asDouble(0.0);
                    String durationStr = firstRoute.path("duration").asText("");
                    double durationSeconds = 0.0;
                    if (durationStr.endsWith("s")) {
                        try {
                            durationSeconds = Double.parseDouble(durationStr.substring(0, durationStr.length() - 1));
                        } catch (Exception ignored) {
                        }
                    }

                    String encodedPolyline = firstRoute.path("polyline").path("encodedPolyline").asText("");
                    List<List<Double>> leafletCoordinates = decodePolyline(encodedPolyline);
                    List<List<Double>> geoJsonCoordinates = new ArrayList<>();
                    for (List<Double> pt : leafletCoordinates) {
                        geoJsonCoordinates.add(Arrays.asList(pt.get(1), pt.get(0)));
                    }

                    Map<String, Object> result = new HashMap<>();
                    result.put("provider", "google");
                    result.put("found", true);
                    result.put("coordinates", geoJsonCoordinates);
                    result.put("leafletCoordinates", leafletCoordinates);
                    result.put("distanceMeters", Math.round(distanceMeters));
                    result.put("durationSeconds", Math.round(durationSeconds));
                    result.put("distanceText", distanceMeters < 1000
                            ? Math.round(distanceMeters) + " m"
                            : String.format(Locale.US, "%.1f km", distanceMeters / 1000.0));
                    int mins = Math.max(1, (int) Math.round(durationSeconds / 60.0));
                    result.put("durationText", mins < 60
                            ? mins + " min" + (mins == 1 ? "" : "s")
                            : (mins / 60) + "h " + (mins % 60) + "m");
                    result.put("polyline", encodedPolyline);
                    result.put("directions", root);

                    return result;
                }
            }
        } catch (HttpStatusCodeException e) {
            logger.warn("Google Routes API v2 compute HTTP {} in tracking service", e.getStatusCode().value());
        } catch (Exception e) {
            logger.warn("Google Routes API v2 compute failed in tracking service: {}", sanitizeError(e));
        }
        return Collections.emptyMap();
    }

    private Map<String, Object> getGoogleRoadRoute(double startLat, double startLng, double destLat, double destLng,
            String key) {
        try {
            URI uri = UriComponentsBuilder.fromHttpUrl("https://maps.googleapis.com/maps/api/directions/json")
                    .queryParam("origin", startLat + "," + startLng)
                    .queryParam("destination", destLat + "," + destLng)
                    .queryParam("mode", "driving")
                    .queryParam("key", key)
                    .build()
                    .toUri();

            ResponseEntity<String> response = restTemplate.getForEntity(uri, String.class);
            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                JsonNode root = objectMapper.readTree(response.getBody());
                String status = root.path("status").asText("");
                if ("OK".equalsIgnoreCase(status)) {
                    JsonNode routes = root.path("routes");
                    if (routes.isArray() && routes.size() > 0) {
                        JsonNode firstRoute = routes.get(0);
                        JsonNode leg = firstRoute.path("legs").get(0);

                        double distanceMeters = leg.path("distance").path("value").asDouble(0.0);
                        double durationSeconds = leg.path("duration").path("value").asDouble(0.0);
                        String encodedPolyline = firstRoute.path("overview_polyline").path("points").asText("");

                        List<List<Double>> leafletCoordinates = decodePolyline(encodedPolyline);
                        List<List<Double>> geoJsonCoordinates = new ArrayList<>();
                        for (List<Double> pt : leafletCoordinates) {
                            geoJsonCoordinates.add(Arrays.asList(pt.get(1), pt.get(0)));
                        }

                        Map<String, Object> result = new HashMap<>();
                        result.put("provider", "google");
                        result.put("found", true);
                        result.put("coordinates", geoJsonCoordinates);
                        result.put("leafletCoordinates", leafletCoordinates);
                        result.put("distanceMeters", Math.round(distanceMeters));
                        result.put("durationSeconds", Math.round(durationSeconds));
                        result.put("distanceText", leg.path("distance").path("text").asText(distanceMeters < 1000
                                ? Math.round(distanceMeters) + " m"
                                : String.format(Locale.US, "%.1f km", distanceMeters / 1000.0)));
                        int mins = Math.max(1, (int) Math.round(durationSeconds / 60.0));
                        result.put("durationText", leg.path("duration").path("text").asText(mins < 60
                                ? mins + " min" + (mins == 1 ? "" : "s")
                                : (mins / 60) + "h " + (mins % 60) + "m"));
                        result.put("polyline", encodedPolyline);
                        result.put("directions", root);

                        return result;
                    }
                }
            }
        } catch (HttpStatusCodeException e) {
            logger.warn("Google Directions API HTTP {} in tracking service", e.getStatusCode().value());
        } catch (Exception e) {
            logger.warn("Google Directions API failed in tracking service: {}", sanitizeError(e));
        }
        return Collections.emptyMap();
    }

    private static List<List<Double>> decodePolyline(String encoded) {
        List<List<Double>> poly = new ArrayList<>();
        if (encoded == null || encoded.isBlank()) {
            return poly;
        }

        int index = 0, len = encoded.length();
        int lat = 0, lng = 0;

        while (index < len) {
            int b, shift = 0, result = 0;
            do {
                b = encoded.charAt(index++) - 63;
                result |= (b & 0x1f) << shift;
                shift += 5;
            } while (b >= 0x20);
            int dlat = ((result & 1) != 0 ? ~(result >> 1) : (result >> 1));
            lat += dlat;

            shift = 0;
            result = 0;
            do {
                b = encoded.charAt(index++) - 63;
                result |= (b & 0x1f) << shift;
                shift += 5;
            } while (b >= 0x20);
            int dlng = ((result & 1) != 0 ? ~(result >> 1) : (result >> 1));
            lng += dlng;

            double latitude = (double) lat / 1E5;
            double longitude = (double) lng / 1E5;
            poly.add(Arrays.asList(latitude, longitude));
        }
        return poly;
    }

    public double haversine(double lat1, double lon1, double lat2, double lon2) {
        final int R = 6371;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
                Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
                        Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return R * c;
    }

    public long getProcessedEventsCount() {
        return processedEventsCount.get();
    }

    public long getDroppedEventsCount() {
        return droppedEventsCount.get();
    }

    public int getEventQueueSize() {
        return geoSignalQueue.size() + pendingGeoWrites.size();
    }

    public int getActiveSessionsCount() {
        return activeLocationsMap.size();
    }

    public int getStaleSessionsCount() {
        long now = System.currentTimeMillis();
        long thresholdMs = staleWarningSeconds * 1000L;
        int count = 0;
        for (LocationPayload p : activeLocationsMap.values()) {
            if (p != null && Boolean.TRUE.equals(p.getTrackingActive())) {
                long ref = p.getServerTimestamp() != null ? p.getServerTimestamp()
                        : (p.getTimestamp() != null ? p.getTimestamp() : now);
                if (now - ref > thresholdMs) {
                    count++;
                }
            }
        }
        return count;
    }
}
