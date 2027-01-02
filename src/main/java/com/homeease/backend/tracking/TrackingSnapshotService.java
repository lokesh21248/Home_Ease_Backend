package com.homeease.backend.tracking;

import com.homeease.backend.exception.TrackingApiException;
import com.homeease.backend.exception.TrackingApiException.Code;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.repository.BookingLocationHistoryRepository;
import com.homeease.backend.routing.GeoMath;
import com.homeease.backend.security.VerifiedCaller;
import com.homeease.backend.service.BookingOtpService;
import com.homeease.backend.tracking.LatestFixReader.LatestFix;
import com.homeease.backend.tracking.TrackingBookingLoader.BookingFacts;
import com.homeease.backend.tracking.TrackingPhaseResolver.DeviceGpsState;
import com.homeease.backend.tracking.TrackingPhaseResolver.Resolution;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Builds the authoritative live-tracking view for {@code GET /api/{v1/}tracking/{bookingId}} and the PostgreSQL
 * history for {@code GET .../history}. Authorization: the booking's customer, its assigned partner, or an admin,
 * identified by a verified JWT only.
 *
 * <p>What is deliberately NOT here: a road distance or ETA. Those come only from the provider-backed route endpoint
 * ({@code GET .../route}); this view reports the straight-line distance labelled as such, never as an ETA.</p>
 */
@Service
public class TrackingSnapshotService {

    /** Stages where the partner's live position may be shown at all. */
    private static final Set<BookingStage> POSITION_VISIBLE =
            EnumSet.of(BookingStage.ACCEPTED, BookingStage.CONFIRMED, BookingStage.ON_THE_WAY);

    @org.springframework.beans.factory.annotation.Value("${homeease.tracking.reliability.single-writer-enabled:false}")
    private boolean fencedSnapshot;

    private final TrackingBookingLoader loader;
    private final LatestFixReader fixReader;
    private final DeviceStatusStore deviceStatus;
    private final BookingOtpService otpService;
    private final BookingLocationHistoryRepository historyRepository;
    private final TrackingPhaseResolver resolver;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public TrackingSnapshotService(TrackingBookingLoader loader, LatestFixReader fixReader, DeviceStatusStore deviceStatus,
                                   BookingOtpService otpService, BookingLocationHistoryRepository historyRepository,
                                   ArrivalDetectionService arrivalDetection,
                                   @org.springframework.beans.factory.annotation.Value("${homeease.tracking.live-window-seconds:30}") long liveWindowSeconds) {
        this(loader, fixReader, deviceStatus, otpService, historyRepository,
                new TrackingPhaseResolver(liveWindowSeconds * 1000L, arrivalDetection.geofenceConfig().nearbyRadiusM()),
                Clock.systemUTC());
    }

    TrackingSnapshotService(TrackingBookingLoader loader, LatestFixReader fixReader, DeviceStatusStore deviceStatus,
                            BookingOtpService otpService, BookingLocationHistoryRepository historyRepository,
                            TrackingPhaseResolver resolver, Clock clock) {
        this.loader = loader;
        this.fixReader = fixReader;
        this.deviceStatus = deviceStatus;
        this.otpService = otpService;
        this.historyRepository = historyRepository;
        this.resolver = resolver;
        this.clock = clock;
    }

    /** Loads the booking and checks the caller is a participant. */
    public BookingFacts requireParticipant(UUID bookingId, VerifiedCaller caller) {
        BookingFacts f = loader.load(bookingId)
                .orElseThrow(() -> new TrackingApiException(Code.BOOKING_NOT_FOUND, "Booking not found."));
        if (!caller.isAdmin() && !f.isCustomer(caller.userId()) && !f.isAssignedWorker(caller.userId())) {
            throw new TrackingApiException(Code.NOT_BOOKING_PARTICIPANT, "You are not allowed to track this booking.");
        }
        return f;
    }

    /** Loads the booking and checks the caller is its assigned partner (or an admin). */
    public BookingFacts requireAssignedWorker(UUID bookingId, VerifiedCaller caller) {
        BookingFacts f = requireParticipant(bookingId, caller);
        if (!caller.isAdmin() && !f.isAssignedWorker(caller.userId())) {
            throw new TrackingApiException(Code.ROLE_NOT_ALLOWED, "Only the assigned service partner can do this.");
        }
        return f;
    }

    public Map<String, Object> snapshot(UUID bookingId, VerifiedCaller caller) {
        BookingFacts f = requireParticipant(bookingId, caller);
        long now = clock.millis();
        boolean isScheduled = f.bookingType() == BookingType.SCHEDULED;

        // Scheduled bookings never initialize or expose live GPS tracking.
        Optional<LatestFix> fix = (!isScheduled && POSITION_VISIBLE.contains(f.stage()))
                ? (fencedSnapshot ? fixReader.readFenced(bookingId, f.workerEntityId()) : fixReader.read(bookingId))
                : Optional.empty();
        fix = fix.filter(LatestFix::trackingActive);
        DeviceGpsState device = (!isScheduled && f.stage() == BookingStage.ON_THE_WAY)
                ? deviceStatus.read(bookingId) : DeviceGpsState.UNKNOWN;

        boolean destUsable = GeoMath.isUsableCoordinate(f.destLat(), f.destLng());
        Double straightLine = (!isScheduled && fix.isPresent() && destUsable)
                ? GeoMath.haversineMeters(fix.get().lat(), fix.get().lng(), f.destLat(), f.destLng())
                : null;

        Resolution r = resolver.resolve(new TrackingPhaseResolver.Input(
                f.stage(), fix.map(LatestFix::receivedAtMs).orElse(null), straightLine, device, now));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bookingId", bookingId);
        body.put("bookingType", f.bookingType() == null ? null : f.bookingType().name());
        body.put("bookingStatus", f.stage() == null ? null : f.stage().name());
        body.put("trackingDisabled", isScheduled);
        if (isScheduled) {
            body.put("trackingDisabledReason", "SCHEDULED_BOOKING");
        }
        TrackingPhase effectivePhase = (isScheduled && (r.phase() == TrackingPhase.PARTNER_EN_ROUTE
                || r.phase() == TrackingPhase.PARTNER_NEARBY
                || r.phase() == TrackingPhase.LOCATION_UNAVAILABLE
                || r.phase() == TrackingPhase.GPS_PERMISSION_DENIED
                || r.phase() == TrackingPhase.TRACKING_INTERRUPTED))
                ? TrackingPhase.PARTNER_ASSIGNED
                : r.phase();
        boolean effectiveLive = !isScheduled && r.live();
        body.put("phase", effectivePhase.name());
        body.put("live", effectiveLive);
        boolean travelling = !isScheduled && f.stage() == BookingStage.ON_THE_WAY;
        boolean fresh = effectiveLive && r.lastFixAgeMs() != null && r.lastFixAgeMs() <= 10_000L;
        boolean stale = travelling && !effectiveLive;
        body.put("fresh", fresh);
        body.put("stale", stale);
        body.put("freshnessTargetSeconds", 10);
        body.put("liveWindowSeconds", resolver.liveWindowMs() / 1000);
        body.put("staleWarningSeconds", resolver.liveWindowMs() / 1000);
        body.put("lastUpdateAt", fix.map(x -> Instant.ofEpochMilli(x.receivedAtMs()).toString()).orElse(null));
        body.put("lastUpdateAgeSeconds", r.lastFixAgeMs() == null ? null : r.lastFixAgeMs() / 1000);
        body.put("deviceGpsState", device.name());
        body.put("recommendedPollIntervalMs", isScheduled ? null : 6000);
        body.put("recommendedUploadIntervalMs", isScheduled ? null : (r.phase() == TrackingPhase.PARTNER_NEARBY ? 3000 : 5000));
        body.put("recommendedAnimationMs", isScheduled ? null : (r.phase() == TrackingPhase.PARTNER_NEARBY ? 650 : 850));
        body.put("retryBackoffSeconds", RetryBackoffPolicy.scheduleSeconds());

        if (fix.isPresent()) {
            LatestFix x = fix.get();
            Map<String, Object> loc = new LinkedHashMap<>();
            loc.put("lat", x.lat());
            loc.put("lng", x.lng());
            loc.put("heading", x.headingDeg());
            loc.put("speedMps", x.speedMps());
            loc.put("accuracyM", x.accuracyM());
            if (x.sequenceNumber() != null) {
                loc.put("sequenceNumber", x.sequenceNumber());
            }
            loc.put("recordedAtEpochMs", x.deviceTimestampMs());
            loc.put("receivedAtEpochMs", x.receivedAtMs());
            body.put("workerLocation", loc);
        } else {
            body.put("workerLocation", null);
        }
        body.put("destination", destUsable ? Map.of("lat", f.destLat(), "lng", f.destLng()) : null);
        body.put("straightLineDistanceMeters", straightLine == null ? null : Math.round(straightLine));

        Map<String, Object> worker = new LinkedHashMap<>();
        worker.put("name", f.workerName());
        worker.put("avatarUrl", f.workerAvatarUrl());
        worker.put("rating", f.workerRating());
        worker.put("ratingCount", f.workerRatingCount());
        worker.put("serviceCategory", f.serviceName());
        boolean customerView = f.isCustomer(caller.userId()) || caller.isAdmin();
        if (customerView) {
            worker.put("phone", f.workerPhone());
        }
        body.put("worker", f.workerEntityId() == null ? null : worker);

        if (customerView) {
            boolean arrived = f.stage() == BookingStage.ARRIVED;
            Optional<Instant> locked = arrived ? otpService.lockedUntil(bookingId) : Optional.empty();
            body.put("pinAvailable", arrived && locked.isEmpty());
            body.put("pinLockedUntil", locked.map(Instant::toString).orElse(null));
        }
        body.put("serverTime", Instant.ofEpochMilli(now).toString());
        return body;
    }

    public Map<String, Object> history(UUID bookingId, VerifiedCaller caller, int limit) {
        BookingFacts f = requireParticipant(bookingId, caller);
        int bounded = Math.max(1, Math.min(limit, 2_000));
        if (f.bookingType() == BookingType.SCHEDULED) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("bookingId", bookingId);
            body.put("bookingType", BookingType.SCHEDULED.name());
            body.put("trackingDisabled", true);
            body.put("trackingDisabledReason", "SCHEDULED_BOOKING");
            body.put("count", 0);
            body.put("limit", bounded);
            body.put("source", "disabled");
            body.put("points", List.of());
            return body;
        }
        List<Map<String, Object>> points = historyRepository.findForBooking(bookingId, PageRequest.of(0, bounded))
                .stream()
                .map(h -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("lat", h.getLat());
                    m.put("lng", h.getLng());
                    m.put("accuracyM", h.getAccuracyM());
                    m.put("speedMps", h.getSpeedMps());
                    m.put("heading", h.getHeadingDeg());
                    m.put("recordedAt", h.getRecordedAt().toString());
                    return m;
                })
                .toList();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("bookingId", bookingId);
        body.put("count", points.size());
        body.put("limit", bounded);
        body.put("source", "postgresql");
        body.put("points", points);
        return body;
    }
}
