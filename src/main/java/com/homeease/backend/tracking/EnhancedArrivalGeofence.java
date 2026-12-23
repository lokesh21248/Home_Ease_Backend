package com.homeease.backend.tracking;

import com.homeease.backend.routing.GeoMath;
import com.homeease.backend.tracking.ArrivalGeofence.Config;
import com.homeease.backend.tracking.ArrivalGeofence.Evaluation;
import com.homeease.backend.tracking.ArrivalGeofence.Verdict;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Conservative, opt-in automatic arrival. Only raw device fixes can satisfy it;
 * road-snapped coordinates are never used to unlock arrival or the doorstep PIN.
 */
final class EnhancedArrivalGeofence {
    static final long MAX_AGE_MS = 30_000;
    static final long MAX_GAP_MS = 25_000; // accommodates the 10-second upload cadence
    private static final long MAX_FUTURE_MS = 5_000;
    private static final int MAX_BOOKINGS = 5_000;
    private final Config cfg;
    private final Map<UUID, State> states = new LinkedHashMap<>(256, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<UUID, State> eldest) {
            return size() > MAX_BOOKINGS;
        }
    };

    private static final class State {
        final UUID worker;
        final double destLat, destLng;
        long lastSeen;
        long firstInside;
        int count;
        GpsFix previous;
        State(UUID worker, double lat, double lng) {
            this.worker = worker; destLat = lat; destLng = lng;
        }
        void clearStreak() { count = 0; firstInside = 0; previous = null; }
    }

    EnhancedArrivalGeofence(Config cfg) { this.cfg = cfg; }

    synchronized Evaluation evaluate(UUID booking, UUID worker, GpsFix fix, double lat, double lng, long now) {
        if (worker == null || fix == null || !GeoMath.isUsableCoordinate(fix.lat(), fix.lng())
                || !GeoMath.isUsableCoordinate(lat, lng)) {
            return new Evaluation(Verdict.IGNORED, 0, 0);
        }
        double distance = GeoMath.haversineMeters(fix.lat(), fix.lng(), lat, lng);
        if (fix.timestampMs() <= 0 || fix.timestampMs() > now + MAX_FUTURE_MS
                || now - fix.timestampMs() > MAX_AGE_MS) {
            return new Evaluation(Verdict.IGNORED, distance, 0);
        }
        State s = states.get(booking);
        if (s == null || !s.worker.equals(worker) || s.destLat != lat || s.destLng != lng) {
            s = new State(worker, lat, lng);
            states.put(booking, s);
        }
        if (fix.timestampMs() <= s.lastSeen) {
            return new Evaluation(Verdict.IGNORED, distance, s.count);
        }
        if (s.lastSeen != 0 && fix.timestampMs() - s.lastSeen > MAX_GAP_MS) s.clearStreak();
        s.lastSeen = fix.timestampMs();
        Double accuracy = fix.accuracyM();
        if (accuracy == null || !Double.isFinite(accuracy) || accuracy < 0 || accuracy > cfg.maxAccuracyM()) {
            s.clearStreak();
            return new Evaluation(Verdict.IGNORED, distance, 0);
        }
        // Require the whole estimated accuracy radius to be inside the arrival fence.
        boolean inside = distance + accuracy <= cfg.arrivalRadiusM();
        Double speed = fix.speedMps();
        boolean tooFast = speed != null && (!Double.isFinite(speed) || speed > cfg.maxSpeedMps());
        if (s.previous != null) {
            double moved = GeoMath.haversineMeters(s.previous.lat(), s.previous.lng(), fix.lat(), fix.lng());
            double seconds = (fix.timestampMs() - s.previous.timestampMs()) / 1000.0;
            double minimumSpeed = Math.max(0, moved - s.previous.accuracyM() - accuracy) / seconds;
            tooFast |= minimumSpeed > cfg.maxSpeedMps();
        }
        if (!inside || tooFast) {
            s.clearStreak();
            s.previous = fix; // assess movement on the next fix too
            return new Evaluation(distance <= cfg.nearbyRadiusM() ? Verdict.NEARBY : Verdict.OUTSIDE, distance, 0);
        }
        if (s.count == 0) s.firstInside = fix.timestampMs();
        s.count++;
        s.previous = fix;
        boolean confirmed = s.count >= Math.max(3, cfg.requiredFixes())
                && fix.timestampMs() - s.firstInside >= cfg.minDwellMs();
        return new Evaluation(confirmed ? Verdict.ARRIVED : Verdict.INSIDE_CONFIRMING, distance, s.count);
    }

    synchronized void reset(UUID booking) { states.remove(booking); }
}
