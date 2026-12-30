package com.homeease.backend.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.config.TrackingResilienceConfig;
import com.homeease.backend.dto.BookingRouteResponse;
import com.homeease.backend.dto.BookingRouteResponse.GeoPoint;
import com.homeease.backend.exception.RoutingException;
import com.homeease.backend.exception.RoutingException.Code;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.tracking.TrackingMetrics;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

@Service
public class BookingRouteService {

    private static final Logger log = LoggerFactory.getLogger(BookingRouteService.class);

    static final String LOCATION_KEY_PREFIX = "tracking:booking:";
    static final String ROUTE_PERSIST_PREFIX = "homeease:tracking:";
    static final String ROUTE_PERSIST_SUFFIX = ":route";
    static final Duration PERSISTED_ROUTE_TTL = Duration.ofHours(2);
    static final String PROVIDER = "google-routes-v2";
    private static final Set<BookingStage> TRAVEL_STAGES =
            EnumSet.of(BookingStage.ACCEPTED, BookingStage.CONFIRMED, BookingStage.ON_THE_WAY);
    private static final int MAX_CACHE_ENTRIES = 5000;
    private static final long FOLLOWER_WAIT_MS = 7_000L;
    private static final long MAX_NEGATIVE_BACKOFF_MS = 120_000L;
    private static final long LAST_GOOD_MAX_AGE_MS = 300_000L;

    private final BookingRouteContextLoader contextLoader;
    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper objectMapper;
    private final GoogleRoutesClient routesClient;
    private final Clock clock;
    private OsrmShadowPilot osrmPilot;

    @Autowired(required = false)
    void setOsrmPilot(OsrmShadowPilot pilot) {
        this.osrmPilot = pilot;
    }

    private final long minIntervalMs;
    private final long offRouteMinIntervalMs;
    private final long maxAgeMs;
    private final double reuseRadiusMeters;
    private final long locationStaleMs;
    private final long errorBackoffMs;

    @Value("${homeease.tracking.reliability.routes-enabled:false}")
    private boolean reliableRoutes;

    private CircuitBreakerRegistry circuitBreakerRegistry;
    private RetryRegistry retryRegistry;
    private TrackingMetrics trackingMetrics = TrackingMetrics.noop();

    private record CacheKey(UUID bookingId, UUID workerEntityId, UUID workerUserId) {
    }

    private CacheKey cacheKey(RouteContext ctx) {
        return new CacheKey(ctx.bookingId(), reliableRoutes ? ctx.workerEntityId() : null,
                reliableRoutes ? ctx.workerUserId() : null);
    }

    private final ConcurrentHashMap<CacheKey, CachedRoute> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<CacheKey, CompletableFuture<CachedRoute>> inFlight = new ConcurrentHashMap<>();

    @Autowired
    public BookingRouteService(
            BookingRouteContextLoader contextLoader,
            RedisTemplate<String, String> redisTemplate,
            ObjectMapper objectMapper,
            GoogleRoutesClient routesClient,
            @Value("${homeease.routes.min-interval-seconds:20}") long minIntervalSeconds,
            @Value("${homeease.routes.off-route-min-interval-seconds:8}") long offRouteMinIntervalSeconds,
            @Value("${homeease.routes.max-age-seconds:60}") long maxAgeSeconds,
            @Value("${homeease.routes.reuse-radius-meters:60}") double reuseRadiusMeters,
            @Value("${homeease.routes.location-stale-seconds:120}") long locationStaleSeconds,
            @Value("${homeease.routes.error-backoff-seconds:20}") long errorBackoffSeconds) {
        this(contextLoader, redisTemplate, objectMapper, routesClient, Clock.systemUTC(),
                minIntervalSeconds, offRouteMinIntervalSeconds, maxAgeSeconds, reuseRadiusMeters,
                locationStaleSeconds, errorBackoffSeconds);
    }

    BookingRouteService(BookingRouteContextLoader contextLoader,
                        RedisTemplate<String, String> redisTemplate,
                        ObjectMapper objectMapper,
                        GoogleRoutesClient routesClient,
                        Clock clock,
                        long minIntervalSeconds,
                        long offRouteMinIntervalSeconds,
                        long maxAgeSeconds,
                        double reuseRadiusMeters,
                        long locationStaleSeconds,
                        long errorBackoffSeconds) {
        this.contextLoader = contextLoader;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.routesClient = routesClient;
        this.clock = clock;
        this.minIntervalMs = minIntervalSeconds * 1000L;
        this.offRouteMinIntervalMs = offRouteMinIntervalSeconds * 1000L;
        this.maxAgeMs = maxAgeSeconds * 1000L;
        this.reuseRadiusMeters = reuseRadiusMeters;
        this.locationStaleMs = locationStaleSeconds * 1000L;
        this.errorBackoffMs = errorBackoffSeconds * 1000L;
    }

    @Autowired(required = false)
    public void setResilienceAndMetrics(
            @Autowired(required = false) CircuitBreakerRegistry circuitBreakerRegistry,
            @Autowired(required = false) RetryRegistry retryRegistry,
            @Autowired(required = false) TrackingMetrics trackingMetrics) {
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.retryRegistry = retryRegistry;
        if (trackingMetrics != null) {
            this.trackingMetrics = trackingMetrics;
        }
    }

    public void evict(UUID bookingId) {
        if (bookingId == null) {
            return;
        }
        cache.keySet().removeIf(key -> key.bookingId().equals(bookingId));
        try {
            redisTemplate.delete(ROUTE_PERSIST_PREFIX + bookingId + ROUTE_PERSIST_SUFFIX);
        } catch (RuntimeException ignored) {
        }
    }

    public BookingRouteResponse getRoute(UUID bookingId, UUID callerUserId, boolean callerIsAdmin,
                                         RouteRefreshReason reason) {
        return getRoute(bookingId, callerUserId, callerIsAdmin, reason, false);
    }

    public BookingRouteResponse getRoute(UUID bookingId, UUID callerUserId, boolean callerIsAdmin,
                                         RouteRefreshReason reason, boolean allowStale) {
        if (callerUserId == null) {
            throw new RoutingException(Code.JWT_REQUIRED, "A valid sign-in is required.");
        }
        RouteContext ctx = contextLoader.load(bookingId).orElseThrow(() ->
                new RoutingException(Code.BOOKING_NOT_FOUND, "Booking not found."));

        authorize(ctx, callerUserId, callerIsAdmin);

        if (ctx.bookingType() == BookingType.SCHEDULED) {
            evict(bookingId);
            throw new RoutingException(Code.TRACKING_NOT_ACTIVE,
                    "Live route tracking is disabled for scheduled bookings.");
        }
        if (ctx.status() == null || !TRAVEL_STAGES.contains(ctx.status())) {
            evict(bookingId);
            throw new RoutingException(Code.TRACKING_NOT_ACTIVE,
                    "Live route is only available while the partner is travelling (booking is "
                            + (ctx.status() == null ? "UNKNOWN" : ctx.status().name()) + ").");
        }
        if (!ctx.hasAssignedWorker()) {
            throw new RoutingException(Code.WORKER_NOT_ASSIGNED, "No partner is assigned to this booking yet.");
        }
        if (!GeoMath.isUsableCoordinate(ctx.destLat(), ctx.destLng())) {
            log.warn("Booking {} has no usable persisted destination coordinates (lat={}, lng={})",
                    bookingId, ctx.destLat(), ctx.destLng());
            throw new RoutingException(Code.DESTINATION_UNAVAILABLE,
                    "The service address for this booking has no map location.");
        }

        long now = clock.millis();
        WorkerFix fix = readWorkerFix(ctx, now);
        RouteRefreshReason effectiveReason = reason == null ? RouteRefreshReason.PERIODIC : reason;
        CachedRoute entry = resolve(ctx, fix, effectiveReason, now);
        if (reliableRoutes) {
            RouteContext latest = contextLoader.load(bookingId).orElseThrow(() ->
                    new RoutingException(Code.BOOKING_NOT_FOUND, "Booking not found."));
            authorize(latest, callerUserId, callerIsAdmin);
            if (!TRAVEL_STAGES.contains(latest.status()) || !cacheKey(latest).equals(cacheKey(ctx)) ||
                    !Objects.equals(latest.destLat(), ctx.destLat()) || !Objects.equals(latest.destLng(), ctx.destLng())) {
                throw new RoutingException(Code.WORKER_LOCATION_UNAVAILABLE, "Booking tracking changed.", 5);
            }
            if (entry.error != null && !allowStale) {
                int remaining = (int) Math.max(1, (entry.errorUntilMs - clock.millis() + 999) / 1000);
                throw new RoutingException(entry.error.getCode(), entry.error.getMessage(), remaining);
            }
        }
        return toResponse(ctx, entry, entry.fromCache);
    }

    private void authorize(RouteContext ctx, UUID callerUserId, boolean callerIsAdmin) {
        if (callerIsAdmin) {
            return;
        }
        boolean isCustomer = callerUserId.equals(ctx.customerUserId());
        boolean isAssignedWorker = callerUserId.equals(ctx.workerUserId())
                || callerUserId.equals(ctx.workerEntityId());
        if (!isCustomer && !isAssignedWorker) {
            log.warn("Route access denied: user {} is not a participant of booking {}", callerUserId, ctx.bookingId());
            throw new RoutingException(Code.NOT_BOOKING_PARTICIPANT,
                    "You are not allowed to view this booking's route.");
        }
    }

    private record WorkerFix(double lat, double lng, long timestampMs) {
    }

    private WorkerFix readWorkerFix(RouteContext ctx, long now) {
        UUID bookingId = ctx.bookingId();
        String json;
        try {
            json = redisTemplate.opsForValue().get(LOCATION_KEY_PREFIX + bookingId);
        } catch (RuntimeException e) {
            log.warn("Redis read failed while resolving worker location for booking {}: {}", bookingId, e.getMessage());
            throw new RoutingException(Code.WORKER_LOCATION_UNAVAILABLE,
                    "The partner's live location is temporarily unavailable.", 5, e);
        }
        if (json == null || json.isBlank()) {
            throw new RoutingException(Code.WORKER_LOCATION_UNAVAILABLE,
                    "Waiting for the partner's live location.", 5);
        }
        try {
            JsonNode n = objectMapper.readTree(json);
            if (reliableRoutes) {
                String worker = n.path("assignmentWorkerId").asText("");
                if (ctx.workerEntityId() == null || !ctx.workerEntityId().toString().equalsIgnoreCase(worker)) {
                    throw new RoutingException(Code.WORKER_LOCATION_UNAVAILABLE, "Waiting for the assigned partner's location.", 5);
                }
            }
            if (n.has("trackingActive") && !n.path("trackingActive").asBoolean(true)) {
                throw new RoutingException(Code.WORKER_LOCATION_UNAVAILABLE,
                        "Live tracking is not active for this booking.", 5);
            }
            // Marker smoothing must not shift the route origin, snapshot or arrival geofence.
            boolean measured = n.hasNonNull("rawLat") && n.hasNonNull("rawLng");
            Double lat = measured ? number(n, "rawLat", "rawLat") : number(n, "lat", "latitude");
            Double lng = measured ? number(n, "rawLng", "rawLng") : number(n, "lng", "longitude");
            if (!GeoMath.isUsableCoordinate(lat, lng)) {
                throw new RoutingException(Code.WORKER_LOCATION_UNAVAILABLE,
                        "The partner's reported location is not valid yet.", 5);
            }
            long ts = n.path("serverTimestamp").asLong(0L);
            if (ts <= 0) {
                ts = n.path("timestamp").asLong(0L);
            }
            if (ts <= 0) {
                throw new RoutingException(Code.WORKER_LOCATION_STALE,
                        "The partner's location has no timestamp and cannot be trusted.", 5);
            }
            long age = Math.max(0L, now - ts);
            if (age > locationStaleMs) {
                throw new RoutingException(Code.WORKER_LOCATION_STALE,
                        "The partner's last location update is " + (age / 1000) + "s old.", 5);
            }
            return new WorkerFix(lat, lng, ts);
        } catch (RoutingException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Unreadable worker location payload for booking {}: {}", bookingId, e.getClass().getSimpleName());
            throw new RoutingException(Code.WORKER_LOCATION_UNAVAILABLE,
                    "The partner's live location is temporarily unavailable.", 5, e);
        }
    }

    private static Double number(JsonNode n, String primary, String alternate) {
        JsonNode v = n.hasNonNull(primary) ? n.get(primary) : n.get(alternate);
        return v != null && v.isNumber() ? v.asDouble() : null;
    }

    private static final class CachedRoute {
        final ComputedRoute route;
        final double originLat;
        final double originLng;
        final long originRecordedAtMs;
        final double destLat;
        final double destLng;
        final long computedAtMs;
        final RoutingException error;
        final long errorUntilMs;
        boolean fromCache;

        CachedRoute(ComputedRoute route, double originLat, double originLng, long originRecordedAtMs,
                    double destLat, double destLng, long computedAtMs, RoutingException error, long errorUntilMs) {
            this.route = route;
            this.originLat = originLat;
            this.originLng = originLng;
            this.originRecordedAtMs = originRecordedAtMs;
            this.destLat = destLat;
            this.destLng = destLng;
            this.computedAtMs = computedAtMs;
            this.error = error;
            this.errorUntilMs = errorUntilMs;
        }

        boolean sameDestination(double lat, double lng) {
            return Math.abs(destLat - lat) < 1e-6 && Math.abs(destLng - lng) < 1e-6;
        }

        CachedRoute asCacheHit() {
            CachedRoute copy = new CachedRoute(route, originLat, originLng, originRecordedAtMs,
                    destLat, destLng, computedAtMs, error, errorUntilMs);
            copy.fromCache = true;
            return copy;
        }
    }

    private CachedRoute resolve(RouteContext ctx, WorkerFix fix, RouteRefreshReason reason, long now) {
        UUID id = ctx.bookingId();
        CacheKey key = cacheKey(ctx);
        CachedRoute existing = cache.get(key);
        if (existing == null && !reliableRoutes) {
            existing = loadPersistedRouteFromRedis(id, ctx.destLat(), ctx.destLng());
        }

        if (existing != null && existing.sameDestination(ctx.destLat(), ctx.destLng())) {
            if (existing.error != null && existing.errorUntilMs > now) {
                if (existing.route != null && (!reliableRoutes || usableLastGood(existing, ctx, now))) {
                    return existing.asCacheHit();
                }
                int remaining = (int) Math.max(1, (existing.errorUntilMs - now + 999) / 1000);
                throw new RoutingException(existing.error.getCode(), existing.error.getMessage(), remaining);
            }
            if (existing.error == null && existing.route != null && canReuse(existing, fix, reason, now)) {
                return existing.asCacheHit();
            }
        }

        CompletableFuture<CachedRoute> mine = new CompletableFuture<>();
        CompletableFuture<CachedRoute> leader = inFlight.putIfAbsent(key, mine);
        if (leader != null) {
            CachedRoute result = awaitLeader(leader);
            if (reliableRoutes && !result.sameDestination(ctx.destLat(), ctx.destLng())) {
                throw new RoutingException(Code.WORKER_LOCATION_UNAVAILABLE, "Booking route changed.", 5);
            }
            return result;
        }
        try {
            ComputedRoute computed = invokeProviderWithResilience(fix.lat(), fix.lng(), ctx.destLat(), ctx.destLng());
            CachedRoute fresh = new CachedRoute(computed, fix.lat(), fix.lng(), fix.timestampMs(),
                    ctx.destLat(), ctx.destLng(), clock.millis(), null, 0L);
            cache.put(key, fresh);
            persistValidRouteToRedis(id, fresh);
            evictIfNeeded(now);
            mine.complete(fresh);
            if (osrmPilot != null) {
                try {
                    osrmPilot.compareRoute(id, fix.lat(), fix.lng(), ctx.destLat(), ctx.destLng(), computed);
                } catch (RuntimeException ignored) {
                }
            }
            return fresh;
        } catch (RoutingException e) {
            long backoff = e.getRetryAfterSeconds() != null
                    ? Math.max(errorBackoffMs, e.getRetryAfterSeconds() * 1000L)
                    : errorBackoffMs;
            backoff = Math.min(backoff, MAX_NEGATIVE_BACKOFF_MS);
            long retryAt = clock.millis() + backoff;

            boolean preserveEligible = isDegradableProviderError(e.getCode())
                    && existing != null && existing.route != null
                    && existing.sameDestination(ctx.destLat(), ctx.destLng())
                    && (!reliableRoutes || usableLastGood(existing, ctx, now));
            if (preserveEligible) {
                trackingMetrics.recordRouteStaleFallback();
                log.warn("Google Routes unavailable ({}) for booking {}; preserving last valid route and marking ETA stale/unavailable",
                        e.getCode(), id);
                CachedRoute retained = new CachedRoute(existing.route, existing.originLat, existing.originLng,
                        existing.originRecordedAtMs, existing.destLat, existing.destLng, existing.computedAtMs, e, retryAt);
                cache.put(key, retained);
                mine.complete(retained.asCacheHit());
                return retained.asCacheHit();
            }

            cache.put(key, new CachedRoute(null, fix.lat(), fix.lng(), fix.timestampMs(),
                    ctx.destLat(), ctx.destLng(), clock.millis(), e, retryAt));
            mine.completeExceptionally(e);
            throw e;
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    private static boolean isDegradableProviderError(Code code) {
        return code == Code.ROUTING_PROVIDER_ERROR
                || code == Code.ROUTING_TIMEOUT
                || code == Code.ROUTING_RATE_LIMITED
                || code == Code.ROUTING_NOT_CONFIGURED;
    }

    private ComputedRoute invokeProviderWithResilience(double originLat, double originLng, double destLat, double destLng) {
        Supplier<ComputedRoute> call = () -> routesClient.computeRoute(originLat, originLng, destLat, destLng);
        if (retryRegistry != null) {
            Retry retry = retryRegistry.retry(TrackingResilienceConfig.RETRY_GOOGLE_ROUTES);
            call = Retry.decorateSupplier(retry, call);
        }
        if (circuitBreakerRegistry != null) {
            CircuitBreaker cb = circuitBreakerRegistry.circuitBreaker(TrackingResilienceConfig.CB_GOOGLE_ROUTES);
            call = CircuitBreaker.decorateSupplier(cb, call);
        }
        try {
            return call.get();
        } catch (CallNotPermittedException openEx) {
            throw new RoutingException(Code.ROUTING_PROVIDER_ERROR,
                    "The routing service is temporarily circuit-broken after repeated failures.", 20, openEx);
        }
    }

    private void persistValidRouteToRedis(UUID bookingId, CachedRoute fresh) {
        try {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("encodedPolyline", fresh.route.encodedPolyline());
            snapshot.put("distanceMeters", fresh.route.distanceMeters());
            snapshot.put("durationSeconds", fresh.route.durationSeconds());
            snapshot.put("staticDurationSeconds", fresh.route.staticDurationSeconds());
            snapshot.put("originLat", fresh.originLat);
            snapshot.put("originLng", fresh.originLng);
            snapshot.put("originRecordedAtMs", fresh.originRecordedAtMs);
            snapshot.put("destLat", fresh.destLat);
            snapshot.put("destLng", fresh.destLng);
            snapshot.put("computedAtMs", fresh.computedAtMs);
            redisTemplate.opsForValue().set(
                    ROUTE_PERSIST_PREFIX + bookingId + ROUTE_PERSIST_SUFFIX,
                    objectMapper.writeValueAsString(snapshot),
                    PERSISTED_ROUTE_TTL);
        } catch (Exception ignored) {
        }
    }

    private CachedRoute loadPersistedRouteFromRedis(UUID bookingId, double expectedDestLat, double expectedDestLng) {
        try {
            String raw = redisTemplate.opsForValue().get(ROUTE_PERSIST_PREFIX + bookingId + ROUTE_PERSIST_SUFFIX);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            JsonNode n = objectMapper.readTree(raw);
            String poly = n.path("encodedPolyline").asText("");
            if (poly.isEmpty()) {
                return null;
            }
            double dLat = n.path("destLat").asDouble(Double.NaN);
            double dLng = n.path("destLng").asDouble(Double.NaN);
            if (!Double.isFinite(dLat) || !Double.isFinite(dLng)
                    || Math.abs(dLat - expectedDestLat) >= 1e-6
                    || Math.abs(dLng - expectedDestLng) >= 1e-6) {
                return null;
            }
            Long staticDur = n.hasNonNull("staticDurationSeconds") ? n.path("staticDurationSeconds").asLong() : null;
            ComputedRoute route = new ComputedRoute(
                    poly,
                    n.path("distanceMeters").asLong(0L),
                    n.path("durationSeconds").asLong(0L),
                    staticDur,
                    List.of());
            return new CachedRoute(
                    route,
                    n.path("originLat").asDouble(),
                    n.path("originLng").asDouble(),
                    n.path("originRecordedAtMs").asLong(),
                    dLat,
                    dLng,
                    n.path("computedAtMs").asLong(),
                    null,
                    0L);
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean usableLastGood(CachedRoute cached, RouteContext context, long now) {
        return cached != null && cached.route != null && cached.sameDestination(context.destLat(), context.destLng())
                && now - cached.computedAtMs <= LAST_GOOD_MAX_AGE_MS;
    }

    private boolean canReuse(CachedRoute c, WorkerFix fix, RouteRefreshReason reason, long now) {
        long age = now - c.computedAtMs;
        long floor = reason == RouteRefreshReason.OFF_ROUTE ? offRouteMinIntervalMs : minIntervalMs;
        if (age < floor) {
            return true;
        }
        if (reason == RouteRefreshReason.OFF_ROUTE) {
            return false;
        }
        double movedMeters = GeoMath.haversineMeters(c.originLat, c.originLng, fix.lat(), fix.lng());
        return age < maxAgeMs && movedMeters < reuseRadiusMeters;
    }

    private CachedRoute awaitLeader(CompletableFuture<CachedRoute> leader) {
        try {
            return leader.get(FOLLOWER_WAIT_MS, TimeUnit.MILLISECONDS).asCacheHit();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RoutingException re) {
                throw re;
            }
            throw new RoutingException(Code.ROUTING_PROVIDER_ERROR,
                    "The routing service returned an unexpected error.", 15, e.getCause());
        } catch (TimeoutException e) {
            throw new RoutingException(Code.ROUTING_TIMEOUT, "The routing service did not respond in time.", 10, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RoutingException(Code.ROUTING_PROVIDER_ERROR, "Request interrupted.", 10, e);
        }
    }

    private void evictIfNeeded(long now) {
        if (cache.size() <= MAX_CACHE_ENTRIES) {
            return;
        }
        long cutoff = now - Math.max(maxAgeMs, minIntervalMs) * 3;
        cache.entrySet().removeIf(en -> en.getValue().computedAtMs < cutoff
                && (en.getValue().error == null || en.getValue().errorUntilMs < now));
    }

    private BookingRouteResponse toResponse(RouteContext ctx, CachedRoute c, boolean cached) {
        ComputedRoute r = c.route;
        int refreshSeconds = (int) Math.max(1, c.error == null
                ? minIntervalMs / 1000
                : (c.errorUntilMs - clock.millis() + 999) / 1000);
        if (c.error != null) {
            return new BookingRouteResponse(
                    ctx.bookingId(),
                    ctx.status().name(),
                    true,
                    PROVIDER,
                    r.encodedPolyline(),
                    "ENCODED_POLYLINE_1E5",
                    r.distanceMeters(),
                    r.durationSeconds(),
                    r.staticDurationSeconds(),
                    new GeoPoint(c.originLat, c.originLng, c.originRecordedAtMs),
                    new GeoPoint(ctx.destLat(), ctx.destLng(), null),
                    Instant.ofEpochMilli(c.computedAtMs),
                    c.computedAtMs,
                    true,
                    refreshSeconds,
                    r.steps(),
                    true,
                    false,
                    true,
                    "Google Routes is temporarily unavailable; preserving last valid route with stale/unavailable ETA.");
        }
        return new BookingRouteResponse(
                ctx.bookingId(),
                ctx.status().name(),
                true,
                PROVIDER,
                r.encodedPolyline(),
                "ENCODED_POLYLINE_1E5",
                r.distanceMeters(),
                r.durationSeconds(),
                r.staticDurationSeconds(),
                new GeoPoint(c.originLat, c.originLng, c.originRecordedAtMs),
                new GeoPoint(ctx.destLat(), ctx.destLng(), null),
                Instant.ofEpochMilli(c.computedAtMs),
                c.computedAtMs,
                cached,
                refreshSeconds,
                r.steps(),
                reliableRoutes ? Boolean.FALSE : null);
    }
}
