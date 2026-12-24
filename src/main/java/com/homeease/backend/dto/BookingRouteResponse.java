package com.homeease.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Response contract for {@code GET /api/v1/tracking/{bookingId}/route}.
 *
 * <p>Every numeric value is provider data (distance, duration, geometry) or a persisted/recorded coordinate.
 * Nothing here is estimated by the server. When Google Routes is temporarily unavailable after a valid route
 * was already computed for the booking, the last valid route is preserved with {@code stale=true},
 * {@code etaAvailable=false}, and {@code etaStale=true}.</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BookingRouteResponse(
        UUID bookingId,
        /** Booking status at the time of the call. */
        String status,
        boolean found,
        String provider,
        String polyline,
        String polylineEncoding,
        long distanceMeters,
        long durationSeconds,
        /** Duration without live traffic, when the provider supplies it. */
        Long staticDurationSeconds,
        /** The worker GPS fix the route was computed from. */
        GeoPoint origin,
        /** The booking's persisted service-address coordinates. */
        GeoPoint destination,
        Instant calculatedAt,
        long calculatedAtEpochMs,
        /** true when served from the per-booking cache (no provider call was made). */
        boolean cached,
        /** Hint: the earliest sensible time (seconds) for the client to ask for a periodic refresh. */
        int refreshAfterSeconds,
        /** Provider turn-by-turn steps (instruction text, manoeuvre, start point). Empty when not supplied. */
        List<com.homeease.backend.routing.ComputedRoute.RouteStep> steps,
        /** True when Google Routes is temporarily unavailable and a preserved last-valid route is returned. */
        Boolean stale,
        /** False when live ETA could not be refreshed from Google Routes and must be treated as unavailable/stale. */
        Boolean etaAvailable,
        /** True when the reported durationSeconds comes from an older preserved route rather than a fresh provider call. */
        Boolean etaStale,
        /** Human-readable explanation when serving a preserved route during a Google Routes outage. */
        String staleNotice) {

    public BookingRouteResponse(UUID bookingId, String status, boolean found, String provider, String polyline,
                                String polylineEncoding, long distanceMeters, long durationSeconds,
                                Long staticDurationSeconds, GeoPoint origin, GeoPoint destination,
                                Instant calculatedAt, long calculatedAtEpochMs, boolean cached,
                                int refreshAfterSeconds,
                                List<com.homeease.backend.routing.ComputedRoute.RouteStep> steps,
                                Boolean stale) {
        this(bookingId, status, found, provider, polyline, polylineEncoding, distanceMeters, durationSeconds,
                staticDurationSeconds, origin, destination, calculatedAt, calculatedAtEpochMs, cached,
                refreshAfterSeconds, steps, stale,
                Boolean.TRUE.equals(stale) ? Boolean.FALSE : null,
                Boolean.TRUE.equals(stale) ? Boolean.TRUE : null,
                Boolean.TRUE.equals(stale)
                        ? "Google Routes is temporarily unavailable; preserving last valid route with stale/unavailable ETA."
                        : null);
    }

    public BookingRouteResponse(UUID bookingId, String status, boolean found, String provider, String polyline,
                                String polylineEncoding, long distanceMeters, long durationSeconds,
                                Long staticDurationSeconds, GeoPoint origin, GeoPoint destination,
                                Instant calculatedAt, long calculatedAtEpochMs, boolean cached,
                                int refreshAfterSeconds,
                                List<com.homeease.backend.routing.ComputedRoute.RouteStep> steps) {
        this(bookingId, status, found, provider, polyline, polylineEncoding, distanceMeters, durationSeconds,
                staticDurationSeconds, origin, destination, calculatedAt, calculatedAtEpochMs, cached,
                refreshAfterSeconds, steps, null, null, null, null);
    }

    public BookingRouteResponse(UUID bookingId, String status, boolean found, String provider, String polyline,
                                String polylineEncoding, long distanceMeters, long durationSeconds,
                                Long staticDurationSeconds, GeoPoint origin, GeoPoint destination,
                                Instant calculatedAt, long calculatedAtEpochMs, boolean cached,
                                int refreshAfterSeconds) {
        this(bookingId, status, found, provider, polyline, polylineEncoding, distanceMeters, durationSeconds,
                staticDurationSeconds, origin, destination, calculatedAt, calculatedAtEpochMs, cached,
                refreshAfterSeconds, List.of(), null, null, null, null);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record GeoPoint(double lat, double lng, Long recordedAtEpochMs) {
    }
}
