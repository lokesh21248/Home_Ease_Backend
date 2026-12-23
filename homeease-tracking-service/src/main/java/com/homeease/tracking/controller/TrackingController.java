package com.homeease.tracking.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.tracking.dto.LocationPayload;
import com.homeease.tracking.exception.RateLimitExceededException;
import com.homeease.tracking.exception.TrackingAuthorizationUnavailableException;
import com.homeease.tracking.exception.TrackingNotActiveException;
import com.homeease.tracking.exception.TrackingPersistenceUnavailableException;
import com.homeease.tracking.security.JwtTokenValidator;
import com.homeease.tracking.security.TrackingAccessGuard;
import com.homeease.tracking.service.LiveTrackingService;
import com.homeease.tracking.util.RetryBackoffPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping({ "/api/v1/tracking", "/api/tracking" })
@CrossOrigin(origins = "*")
public class TrackingController {

    private static final Logger logger = LoggerFactory.getLogger(TrackingController.class);

    @Value("${homeease.tracking.reliability.enabled:false}")
    private boolean reliabilityEnabled;

    private final LiveTrackingService trackingService;
    private final JwtTokenValidator jwtValidator;
    private final TrackingAccessGuard accessGuard;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public TrackingController(LiveTrackingService trackingService,
            JwtTokenValidator jwtValidator,
            TrackingAccessGuard accessGuard) {
        this.trackingService = trackingService;
        this.jwtValidator = jwtValidator;
        this.accessGuard = accessGuard;
    }

    // NOTE: POST /{bookingId}/start is NOT served here. Starting a trip is a booking state change (ACCEPTED ->
    // ON_THE_WAY) owned by the core service (POST /api/v1/tracking/{bookingId}/start or /bookings/{id}/on-the-way);
    // Nginx routes it there. The previous handler here returned "trackingActive: true" without doing anything.

    /**
     * REST Partner GPS Ingestion API (called by Partner App every 3-5 seconds):
     * POST /api/v1/tracking/partner/location, POST
     * /api/tracking/{bookingId}/location
     */
    @PostMapping({ "/partner/location", "/update-location", "/{bookingId}/location" })
    public ResponseEntity<?> updateLiveLocationREST(
            @PathVariable(value = "bookingId", required = false) String pathBookingId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestBody(required = false) LocationPayload payload) {

        // Identity ONLY from a verified JWT. Check auth before validating body so
        // unauthenticated calls with an empty body still receive 401 JWT_REQUIRED.
        // If an administrator is orchestrating or testing, allow acting on behalf of the assigned worker.
        var caller = accessGuard.requireVerifiedJwt(authHeader);

        if (payload == null) {
            return ResponseEntity.badRequest().body(Map.of(
                    "status", "ERROR",
                    "error", "Request body cannot be empty"));
        }

        if (pathBookingId != null && !pathBookingId.isBlank()) {
            payload.setBookingId(pathBookingId);
        }

        if (payload.getBookingId() == null || payload.getBookingId().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "status", "ERROR",
                    "error", "bookingId is required"));
        }

        String authenticatedUserId = (caller.isAdmin() && headerUserId != null && !headerUserId.isBlank())
                ? headerUserId.trim()
                : caller.userId();
        String scrubbedWorkerId = (authenticatedUserId != null && !authenticatedUserId.isBlank())
                ? authenticatedUserId.trim()
                : null;
        // Never trust client-supplied workerId/partnerId: always overwrite from verified JWT.
        payload.setWorkerId(scrubbedWorkerId);
        payload.setPartnerId(scrubbedWorkerId);

        try {
            LocationPayload saved = trackingService.processLocationUpdate(
                    payload.getBookingId(), payload, scrubbedWorkerId);

            return ResponseEntity.ok(Map.of(
                    "status", "SUCCESS",
                    "message", "Live tracking location updated and broadcasted to WebSocket topic",
                    "data", saved));
        } catch (IllegalArgumentException e) {
            logger.warn("Validation error in tracking update: {}", e.getMessage());
            return errorResponse(HttpStatus.BAD_REQUEST, "ERROR", "BAD_REQUEST", false, e.getMessage());
        } catch (SecurityException e) {
            logger.warn("Security violation in tracking update: {}", e.getMessage());
            return errorResponse(HttpStatus.FORBIDDEN, "ERROR", "FORBIDDEN", false, e.getMessage());
        } catch (TrackingNotActiveException e) {
            logger.info("Tracking not active for booking {} (status={}): {}", payload.getBookingId(), e.getBookingStatus(), e.getMessage());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "INACTIVE");
            body.put("code", "TRACKING_NOT_ACTIVE");
            body.put("trackingActive", false);
            body.put("bookingStatus", e.getBookingStatus());
            body.put("retryable", false);
            body.put("timestamp", Instant.now().toString());
            body.put("error", e.getMessage());
            body.put("message", e.getMessage());
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        } catch (IllegalStateException e) {
            logger.info("Tracking closed for booking {}: {}", payload.getBookingId(), e.getMessage());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "INACTIVE");
            body.put("code", "TRACKING_CLOSED");
            body.put("trackingActive", false);
            body.put("retryable", false);
            body.put("timestamp", Instant.now().toString());
            body.put("error", e.getMessage());
            body.put("message", e.getMessage());
            return ResponseEntity.status(HttpStatus.GONE).body(body);
        } catch (TrackingAuthorizationUnavailableException e) {
            logger.error("Tracking authorization unavailable for booking {}: {}", payload.getBookingId(), e.getMessage());
            return retryableServiceUnavailable("TRACKING_AUTH_UNAVAILABLE", e.getMessage());
        } catch (TrackingPersistenceUnavailableException e) {
            logger.error("Tracking Redis persistence unavailable for booking {}: {}", payload.getBookingId(), e.getMessage());
            return retryableServiceUnavailable("TRACKING_PERSISTENCE_UNAVAILABLE", e.getMessage());
        } catch (RateLimitExceededException e) {
            logger.warn("Rate limit throttled for booking {}: {}", payload.getBookingId(), e.getMessage());
            return errorResponse(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "RATE_LIMITED", true, e.getMessage());
        } catch (Exception e) {
            logger.error("Unexpected error in tracking update: {}", e.getMessage(), e);
            return errorResponse(HttpStatus.INTERNAL_SERVER_ERROR, "ERROR", "INTERNAL_ERROR", true,
                    "Internal server error processing live tracking update");
        }
    }

    @PostMapping({ "/partner/location/batch", "/{bookingId}/location/batch" })
    public ResponseEntity<?> uploadBufferedLocationsBatch(
            @PathVariable(value = "bookingId", required = false) String pathBookingId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestBody(required = false) Map<String, Object> body) {

        var caller = accessGuard.requireVerifiedJwt(authHeader);
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "error", "Request body cannot be empty"));
        }

        String bookingId = (pathBookingId != null && !pathBookingId.isBlank())
                ? pathBookingId.trim()
                : String.valueOf(body.getOrDefault("bookingId", "")).trim();
        if (bookingId.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "error", "bookingId is required"));
        }

        Object rawFixes = body.get("fixes") != null ? body.get("fixes") : body.get("locations");
        if (!(rawFixes instanceof List<?> rawList) || rawList.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("status", "ERROR", "error", "fixes array is required"));
        }

        List<LocationPayload> fixes = rawList.stream()
                .map(item -> objectMapper.convertValue(item, LocationPayload.class))
                .toList();

        String authenticatedUserId = (caller.isAdmin() && headerUserId != null && !headerUserId.isBlank())
                ? headerUserId.trim()
                : caller.userId();

        return ResponseEntity.ok(trackingService.processLocationBatch(bookingId, fixes, authenticatedUserId));
    }

    @PostMapping("/{bookingId}/device-status")
    public ResponseEntity<?> reportDeviceStatus(
            @PathVariable("bookingId") String bookingId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody(required = false) Map<String, Object> body) {
        var caller = accessGuard.requireVerifiedJwt(authHeader);
        String state = body == null ? null : String.valueOf(body.getOrDefault("state", ""));
        return ResponseEntity.ok(trackingService.reportDeviceGpsStatus(bookingId, state, caller.userId()));
    }

    private static ResponseEntity<Map<String, Object>> retryableServiceUnavailable(String code, String message) {
        int retryAfter = RetryBackoffPolicy.retryAfterSecondsWithJitter(1);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ERROR");
        body.put("code", code);
        body.put("retryable", true);
        body.put("retryAfterSeconds", retryAfter);
        body.put("retryBackoffSeconds", RetryBackoffPolicy.scheduleSeconds());
        body.put("timestamp", Instant.now().toString());
        body.put("error", message);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", String.valueOf(retryAfter))
                .body(body);
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(
            HttpStatus status, String bodyStatus, String code, boolean retryable, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", bodyStatus);
        body.put("code", code);
        body.put("retryable", retryable);
        body.put("timestamp", Instant.now().toString());
        body.put("error", message);
        return ResponseEntity.status(status).body(body);
    }

    /**
     * Fetch latest known worker location for a booking.
     * Requires a verified JWT belonging to the booking's customer, its assigned
     * worker, or an admin.
     * GET /api/tracking/{bookingId}/location or GET
     * /api/v1/tracking/latest/{bookingId}
     */
    @GetMapping({ "/latest/{bookingId}", "/{bookingId}/location" })
    public ResponseEntity<?> getLatestLocation(
            @PathVariable("bookingId") String bookingId,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        TrackingAccessGuard.Caller caller = accessGuard.requireParticipant(authHeader, bookingId);
        LocationPayload payload = reliabilityEnabled
                ? trackingService.getLatestLocation(bookingId, caller.userId(), caller.isAdmin())
                : trackingService.getLatestLocation(bookingId);
        if (payload == null) {
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of(
                            "found", false,
                            "bookingId", bookingId,
                            "recommendedPollIntervalMs", 6000,
                            "message", "No active location recorded yet for this booking"));
        }

        if (Boolean.FALSE.equals(payload.getTrackingActive())) {
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(Map.of(
                            "found", false,
                            "bookingId", bookingId,
                            "status", payload.getStatus() != null ? payload.getStatus() : "CLOSED",
                            "trackingActive", false,
                            "message", payload.getMessage() != null ? payload.getMessage() : "Live tracking is closed"));
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(payload);
    }

    /**
     * Explicit stop/close live tracking for a booking.
     * POST /api/tracking/{bookingId}/stop or POST /api/v1/tracking/stop/{bookingId}
     */
    @PostMapping({ "/stop/{bookingId}", "/close/{bookingId}", "/{bookingId}/stop" })
    public ResponseEntity<?> stopTracking(
            @PathVariable("bookingId") String bookingId,
            @RequestParam(value = "reason", defaultValue = "COMPLETED") String reason,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        accessGuard.requireAssignedWorker(authHeader, bookingId);
        trackingService.stopTracking(bookingId, reason);
        return ResponseEntity.ok(Map.of(
                "status", "SUCCESS",
                "bookingId", bookingId,
                "trackingActive", false,
                "message", "Live tracking stopped for booking " + bookingId));
    }

    /**
     * Calculate live distance and ETA between worker and customer.
     */
    @GetMapping("/distance")
    public ResponseEntity<Map<String, Object>> getDistanceAndEta(
            @RequestParam("bookingId") String bookingId,
            @RequestParam("customerLat") double customerLat,
            @RequestParam("customerLng") double customerLng,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {

        accessGuard.requireParticipant(authHeader, bookingId);
        // NOTE: distance/ETA here are straight-line (haversine) estimates, not road
        // data. Deprecated for display:
        // the customer app shows only provider route distance/duration from GET
        // /tracking/{bookingId}/route.
        Map<String, Object> distanceInfo = trackingService.calculateDistanceAndEta(bookingId, customerLat, customerLng);
        return ResponseEntity.ok(distanceInfo);
    }

    // REMOVED: GET /api/v1/tracking/{bookingId}/route. It took the destination from
    // client query parameters,
    // had no authorization, and read no persisted booking data. The authoritative
    // endpoint of the same path now
    // lives in the core service (booking-authorized, persisted destination) and
    // Nginx routes it there.

    /**
     * Coordinate-based road routing used by the WORKER app's own navigation screen.
     * GET /api/v1/tracking/route?startLat=..&startLng=..&destLat=..&destLng=..
     *
     * <p>
     * This proxies a paid provider call for arbitrary coordinates, so it is no
     * longer anonymous: a caller
     * identity is required and usage is capped per identity and globally. Customer
     * tracking must NOT use it.
     * </p>
     */
    @GetMapping({ "/route", "/directions" })
    public ResponseEntity<Map<String, Object>> getDirections(
            @RequestParam("startLat") double startLat,
            @RequestParam("startLng") double startLng,
            @RequestParam("destLat") double destLat,
            @RequestParam("destLng") double destLng,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        accessGuard.checkRoutePermit(accessGuard.requireRouteIdentity(authHeader, headerUserId));
        return ResponseEntity.ok(trackingService.getDrivingRoute(startLat, startLng, destLat, destLng));
    }

    /**
     * POST variant of the worker-navigation coordinate route. Same protections as
     * the GET variant.
     */
    @PostMapping({ "/route", "/directions" })
    public ResponseEntity<Map<String, Object>> getDirectionsPost(
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        accessGuard.checkRoutePermit(accessGuard.requireRouteIdentity(authHeader, headerUserId));
        double startLat = requiredNumber(body, "startLat");
        double startLng = requiredNumber(body, "startLng");
        double destLat = requiredNumber(body, "destLat");
        double destLng = requiredNumber(body, "destLng");
        return ResponseEntity.ok(trackingService.getDrivingRoute(startLat, startLng, destLat, destLng));
    }

    private static double requiredNumber(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw new IllegalArgumentException(key + " is required and must be a number");
        }
        return n.doubleValue();
    }

    /**
     * DSA 3: Fetch recent GPS breadcrumbs history (bounded to last 20 points).
     * GET /api/v1/tracking/history/{bookingId}
     */
    @GetMapping("/history/{bookingId}")
    public ResponseEntity<?> getTrackingHistory(
            @PathVariable("bookingId") String bookingId,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        accessGuard.requireParticipant(authHeader, bookingId);
        var history = trackingService.getRecentHistory(bookingId);
        return ResponseEntity.ok(Map.of(
                "bookingId", bookingId,
                "count", history.size(),
                "history", history));
    }

    /**
     * DSA 8: Nearest Available Worker Proximity Search using Redis GEO.
     * GET /api/v1/tracking/nearby?lat=17.4485&lng=78.3748&radiusKm=5.0&limit=10
     */
    @GetMapping("/nearby")
    public ResponseEntity<?> getNearbyWorkers(
            @RequestParam("lat") double lat,
            @RequestParam("lng") double lng,
            @RequestParam(value = "radiusKm", defaultValue = "5.0") double radiusKm,
            @RequestParam(value = "limit", defaultValue = "10") int limit,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        // Exposes every online worker's coordinates; was unauthenticated.
        accessGuard.requireAdmin(authHeader);
        var workers = trackingService.findNearestWorkers(lat, lng, radiusKm, limit);
        return ResponseEntity.ok(Map.of(
                "centerLat", lat,
                "centerLng", lng,
                "radiusKm", radiusKm,
                "count", workers.size(),
                "workers", workers));
    }

    /**
     * Real-Time Telemetry and Queue Health Stats.
     * GET /api/v1/tracking/stats
     */
    @GetMapping("/stats")
    public ResponseEntity<?> getTrackingStats(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        accessGuard.requireAdmin(authHeader);
        return ResponseEntity.ok(Map.of(
                "activeSessions", trackingService.getActiveSessionsCount(),
                "staleSessions", trackingService.getStaleSessionsCount(),
                "queueSize", trackingService.getEventQueueSize(),
                "processedEvents", trackingService.getProcessedEventsCount(),
                "droppedEvents", trackingService.getDroppedEventsCount()));
    }
}
