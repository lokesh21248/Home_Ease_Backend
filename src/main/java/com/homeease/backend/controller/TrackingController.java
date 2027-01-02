package com.homeease.backend.controller;

import com.homeease.backend.dto.BookingRouteResponse;
import com.homeease.backend.dto.TrackingDto.*;
import com.homeease.backend.dto.WorkerDto.LocationUpdateRequest;
import com.homeease.backend.exception.RoutingException;
import com.homeease.backend.exception.TrackingApiException;
import com.homeease.backend.routing.BookingRouteService;
import com.homeease.backend.routing.RouteRefreshReason;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.security.VerifiedCaller;
import com.homeease.backend.service.GeoService;
import com.homeease.backend.service.TrackingService;
import com.homeease.backend.tracking.DeviceStatusStore;
import com.homeease.backend.tracking.TrackingPhaseResolver.DeviceGpsState;
import com.homeease.backend.tracking.TrackingSnapshotService;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping({ "/api/v1/tracking", "/api/tracking" })
@CrossOrigin(origins = "*")
public class TrackingController {

    private static final Logger logger = LoggerFactory.getLogger(TrackingController.class);

    @org.springframework.beans.factory.annotation.Value("${homeease.tracking.reliability.single-writer-enabled:false}")
    private boolean singleWriterEnabled;

    private final TrackingService trackingService;
    private final JwtService jwtService;
    private final BookingRouteService bookingRouteService;
    private final TrackingSnapshotService snapshotService;
    private final DeviceStatusStore deviceStatusStore;

    @Autowired(required = false)
    private GeoService geoService;

    /** Standalone test wiring overload (route/basic controller tests). */
    public TrackingController(TrackingService trackingService, JwtService jwtService,
            BookingRouteService bookingRouteService) {
        this(trackingService, jwtService, bookingRouteService, null, null);
    }

    @Autowired
    public TrackingController(TrackingService trackingService, JwtService jwtService,
            BookingRouteService bookingRouteService, TrackingSnapshotService snapshotService,
            DeviceStatusStore deviceStatusStore) {
        this.trackingService = trackingService;
        this.jwtService = jwtService;
        this.bookingRouteService = bookingRouteService;
        this.snapshotService = snapshotService;
        this.deviceStatusStore = deviceStatusStore;
    }

    /**
     * Authoritative tracking snapshot for customer/partner tracking screens:
     * booking phase, live vs stale GPS flag, latest fix, destination, partner info, and doorstep PIN visibility.
     */
    @GetMapping("/{bookingId:[0-9a-fA-F\\-]{36}}")
    public ResponseEntity<Map<String, Object>> getTracking(@PathVariable("bookingId") UUID bookingId) {
        if (snapshotService == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(snapshotService.snapshot(bookingId, VerifiedCaller.current()));
    }

    /**
     * Durable GPS breadcrumbs from PostgreSQL, oldest first.
     */
    @GetMapping("/{bookingId:[0-9a-fA-F\\-]{36}}/history")
    public ResponseEntity<Map<String, Object>> getHistory(
            @PathVariable("bookingId") UUID bookingId,
            @RequestParam(value = "limit", defaultValue = "500") int limit) {
        if (snapshotService == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(snapshotService.history(bookingId, VerifiedCaller.current(), limit));
    }

    /**
     * Partner app reports permission/GPS device state (OK | PERMISSION_DENIED | GPS_DISABLED).
     */
    @PostMapping("/{bookingId:[0-9a-fA-F\\-]{36}}/device-status")
    public ResponseEntity<Map<String, Object>> reportDeviceStatus(
            @PathVariable("bookingId") UUID bookingId,
            @RequestBody(required = false) Map<String, Object> body) {
        if (snapshotService == null || deviceStatusStore == null) {
            return ResponseEntity.notFound().build();
        }
        VerifiedCaller caller = VerifiedCaller.current();
        var facts = snapshotService.requireAssignedWorker(bookingId, caller);
        if (facts != null && facts.bookingType() == com.homeease.backend.model.enums.BookingType.SCHEDULED) {
            throw new TrackingApiException(TrackingApiException.Code.INVALID_BOOKING_STATE,
                    "Live tracking is disabled for scheduled bookings.");
        }
        DeviceGpsState state;
        try {
            state = DeviceGpsState.valueOf(
                    String.valueOf(body == null ? null : body.get("state")).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("state must be one of OK, PERMISSION_DENIED, GPS_DISABLED");
        }
        if (state == DeviceGpsState.UNKNOWN) {
            throw new IllegalArgumentException("state must be one of OK, PERMISSION_DENIED, GPS_DISABLED");
        }
        deviceStatusStore.report(bookingId, state);
        if (trackingService != null) {
            trackingService.onDeviceGpsStateReported(bookingId, state, facts, caller.userId());
        }
        return ResponseEntity.ok(Map.of(
                "bookingId", bookingId,
                "deviceGpsState", state.name(),
                "stale", state != DeviceGpsState.OK));
    }

    /**
     * Starts tracking session when worker begins travelling.
     * POST /api/tracking/{bookingId}/start or POST
     * /api/v1/tracking/{bookingId}/start
     */
    @PostMapping("/{bookingId}/start")
    public ResponseEntity<TrackingSessionDto> startTracking(
            @PathVariable("bookingId") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        UUID workerUserId = resolveUserId(authHeader, headerUserId, queryUserId);
        TrackingSessionDto session = trackingService.startTravellingSession(bookingId, workerUserId);
        return ResponseEntity.ok(session);
    }

    /**
     * Ingests high-frequency live GPS updates from worker during travel.
     * Rejects updates when session is ARRIVED or STOPPED.
     * POST /api/tracking/{bookingId}/location or POST
     * /api/v1/tracking/partner/location
     */
    @PostMapping({ "/partner/location", "/update-location", "/{bookingId}/location" })
    public ResponseEntity<LocationUpdateResult> updateLiveLocation(
            @PathVariable(value = "bookingId", required = false) UUID pathBookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @Valid @RequestBody LocationUpdateRequest request) {

        if (singleWriterEnabled) {
            // In the AWS split-service setup this route must reach :8082 through Nginx.
            // Never acknowledge or overwrite the atomic GPS snapshot from the legacy core writer.
            return ResponseEntity.status(503).body(LocationUpdateResult.builder()
                    .success(false).status("TRACKING_TEMPORARILY_UNAVAILABLE").message("Use the tracking service.")
                    .build());
        }
        UUID workerUserId = resolveUserId(authHeader, headerUserId, queryUserId);
        UUID bookingId = pathBookingId;

        if (bookingId == null && request.getBookingId() != null && !request.getBookingId().isBlank()) {
            try {
                bookingId = UUID.fromString(request.getBookingId().trim());
            } catch (Exception ignored) {
            }
        }

        if (bookingId == null) {
            return ResponseEntity.badRequest().body(LocationUpdateResult.builder()
                    .success(false)
                    .status("ERROR")
                    .trackingActive(false)
                    .message("bookingId is required")
                    .build());
        }

        if (request.getTimestamp() == null || request.getTimestamp() <= 0) {
            return ResponseEntity.status(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY).body(LocationUpdateResult.builder()
                    .success(false)
                    .status("UNPROCESSABLE_ENTITY")
                    .trackingActive(false)
                    .message("Device timestamp is required to order and check fixes for replay")
                    .build());
        }

        LocationUpdateResult result = trackingService.updateWorkerLocation(bookingId, workerUserId, request);
        if (!result.isSuccess() && ("ARRIVED".equals(result.getStatus())
                || "STOPPED".equals(result.getStatus())
                || "SCHEDULED_NO_TRACKING".equals(result.getStatus()))) {
            return ResponseEntity.status(409).body(result);
        }
        if (!result.isSuccess() && "INVALID_ACCURACY".equals(result.getStatus())) {
            return ResponseEntity.unprocessableEntity().body(result);
        }
        if (!result.isSuccess() && "DUPLICATE_REJECTED".equals(result.getStatus())) {
            return ResponseEntity.status(409).body(result);
        }
        return ResponseEntity.ok(result);
    }

    @PostMapping({ "/partner/location/batch", "/{bookingId}/location/batch" })
    public ResponseEntity<Map<String, Object>> updateLiveLocationBatch(
            @PathVariable(value = "bookingId", required = false) UUID pathBookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestBody(required = false) Map<String, Object> body) {

        if (singleWriterEnabled) {
            return ResponseEntity.status(503).body(Map.of(
                    "success", false,
                    "status", "TRACKING_TEMPORARILY_UNAVAILABLE",
                    "message", "Use the tracking service."));
        }
        UUID workerUserId = resolveUserId(authHeader, headerUserId, queryUserId);
        if (body == null) {
            throw new IllegalArgumentException("Request body cannot be empty");
        }
        UUID bookingId = pathBookingId;
        if (bookingId == null && body.get("bookingId") != null) {
            bookingId = UUID.fromString(String.valueOf(body.get("bookingId")).trim());
        }
        if (bookingId == null) {
            throw new IllegalArgumentException("bookingId is required");
        }
        Object rawFixes = body.get("fixes") != null ? body.get("fixes") : body.get("locations");
        if (!(rawFixes instanceof java.util.List<?> rawList) || rawList.isEmpty()) {
            throw new IllegalArgumentException("fixes array is required");
        }
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        java.util.List<LocationUpdateRequest> fixes = rawList.stream()
                .map(item -> mapper.convertValue(item, LocationUpdateRequest.class))
                .toList();
        return ResponseEntity.ok(trackingService.updateWorkerLocationBatch(bookingId, workerUserId, fixes));
    }

    /**
     * Returns the latest position for a given bookingId.
     * Returns trackingActive = false when session is ARRIVED or STOPPED.
     * GET /api/tracking/{bookingId}/location or GET
     * /api/v1/tracking/latest/{bookingId}
     */
    @GetMapping({ "/latest/{bookingId}", "/{bookingId}/location" })
    public ResponseEntity<TrackingLocationResponse> getLatestLocation(
            @PathVariable("bookingId") UUID bookingId) {
        var facts = requireParticipantFacts(bookingId);
        if (facts != null && facts.bookingType() == com.homeease.backend.model.enums.BookingType.SCHEDULED) {
            return ResponseEntity.notFound().build();
        }
        if (singleWriterEnabled) return ResponseEntity.status(503).build();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(trackingService.getLatestLocation(bookingId));
    }

    /**
     * Explicitly stops tracking for a booking (e.g. upon arrival or job
     * completion).
     * POST /api/tracking/{bookingId}/stop or POST /api/v1/tracking/{bookingId}/stop
     */
    @PostMapping({ "/{bookingId}/stop", "/stop/{bookingId}" })
    public ResponseEntity<TrackingSessionDto> stopTracking(
            @PathVariable("bookingId") UUID bookingId,
            @RequestParam(value = "reason", defaultValue = "STOPPED") String reason) {
        if (snapshotService != null) {
            var facts = snapshotService.requireAssignedWorker(bookingId, VerifiedCaller.current());
            if (facts != null && facts.bookingType() == com.homeease.backend.model.enums.BookingType.SCHEDULED) {
                throw new TrackingApiException(TrackingApiException.Code.INVALID_BOOKING_STATE,
                        "Live tracking is disabled for scheduled bookings.");
            }
        }
        TrackingSessionDto session = trackingService.stopTracking(bookingId, reason);
        return ResponseEntity.ok(session);
    }

    /**
     * Calculates distance & estimated time of arrival between worker and customer.
     * Automatically returns 0 distance/ETA when ARRIVED.
     */
    @GetMapping("/distance")
    public ResponseEntity<TrackingDistanceResponse> getDistanceAndEta(
            @RequestParam("bookingId") UUID bookingId,
            @RequestParam("customerLat") double customerLat,
            @RequestParam("customerLng") double customerLng) {
        var facts = requireParticipantFacts(bookingId);
        if (facts != null && facts.bookingType() == com.homeease.backend.model.enums.BookingType.SCHEDULED) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(trackingService.getDistanceAndEta(bookingId, customerLat, customerLng));
    }

    /**
     * Coordinate-based road routing for single-container deployments without Nginx gateway splitting
     * /api/v1/tracking/route to the tracking microservice. Protected by /api/v1/tracking/** auth.
     */
    @GetMapping({ "/route", "/directions" })
    public ResponseEntity<Map<String, Object>> getCoordinateRoute(
            @RequestParam("startLat") double startLat,
            @RequestParam("startLng") double startLng,
            @RequestParam("destLat") double destLat,
            @RequestParam("destLng") double destLng) {
        if (geoService == null) {
            return ResponseEntity.notFound().build();
        }
        return GeoController.resolveDirectionsResponse(geoService, startLat, startLng, destLat, destLng);
    }

    /** POST variant of coordinate-based road routing for single-container deployments. */
    @PostMapping({ "/route", "/directions" })
    public ResponseEntity<Map<String, Object>> getCoordinateRoutePost(@RequestBody Map<String, Object> body) {
        if (geoService == null) {
            return ResponseEntity.notFound().build();
        }
        return GeoController.resolveDirectionsPostResponse(geoService, body);
    }

    /**
     * Road route from the assigned worker's latest GPS fix to the booking's
     * persisted service address.
     *
     * <p>
     * GET /api/v1/tracking/{bookingId}/route[?reason=INITIAL|PERIODIC|OFF_ROUTE]
     * </p>
     *
     * <p>
     * The request deliberately carries no coordinates. Identity comes from a
     * cryptographically verified
     * JWT only - the legacy "Bearer &lt;uuid&gt; / X-User-Id" fallback in
     * {@code JwtAuthenticationFilter} is
     * NOT honoured here, so knowing a participant's UUID is never enough to read a
     * route.
     * </p>
     */
    @GetMapping("/{bookingId}/route")
    public ResponseEntity<BookingRouteResponse> getBookingRoute(
            @PathVariable("bookingId") UUID bookingId,
            @RequestParam(value = "reason", required = false) String reason,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "allowStale", defaultValue = "false") boolean allowStale) {

        Map<String, Object> claims = jwtService.validateAndExtractClaims(authHeader);
        UUID callerId = claims == null ? null : verifiedUserId(claims);
        if (callerId == null) {
            throw new RoutingException(RoutingException.Code.JWT_REQUIRED, "A valid sign-in is required.");
        }
        boolean admin = "ADMIN".equalsIgnoreCase(String.valueOf(claims.get("role")));

        BookingRouteResponse response = allowStale
                ? bookingRouteService.getRoute(bookingId, callerId, admin, RouteRefreshReason.parse(reason), true)
                : bookingRouteService.getRoute(bookingId, callerId, admin, RouteRefreshReason.parse(reason));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    public ResponseEntity<BookingRouteResponse> getBookingRoute(UUID bookingId, String reason, String authHeader) {
        return getBookingRoute(bookingId, reason, authHeader, false);
    }

    private static UUID verifiedUserId(Map<String, Object> claims) {
        Object raw = claims.get("userId") != null ? claims.get("userId") : claims.get("sub");
        if (raw == null) {
            return null;
        }
        try {
            return UUID.fromString(raw.toString());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Retrieves the authoritative tracking session metadata for the booking.
     */
    @GetMapping("/session/{bookingId}")
    public ResponseEntity<TrackingSessionDto> getSession(
            @PathVariable("bookingId") UUID bookingId) {
        var facts = requireParticipantFacts(bookingId);
        if (facts != null && facts.bookingType() == com.homeease.backend.model.enums.BookingType.SCHEDULED) {
            return ResponseEntity.notFound().build();
        }
        TrackingSessionDto session = trackingService.getSession(bookingId);
        if (session == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(session);
    }

    /** The booking's customer, its assigned partner or an admin, on a signed token. Fails closed. */
    private void requireParticipant(UUID bookingId) {
        requireParticipantFacts(bookingId);
    }

    private com.homeease.backend.tracking.TrackingBookingLoader.BookingFacts requireParticipantFacts(UUID bookingId) {
        VerifiedCaller caller = VerifiedCaller.current();
        if (snapshotService == null) {
            throw new SecurityException("Tracking access cannot be checked.");
        }
        return snapshotService.requireParticipant(bookingId, caller);
    }

    private UUID resolveUserId(String authHeader, String headerUserId, UUID queryUserId) {
        return com.homeease.backend.security.SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
    }
}
