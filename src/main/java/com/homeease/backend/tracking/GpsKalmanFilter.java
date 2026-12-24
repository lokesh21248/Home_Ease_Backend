package com.homeease.backend.tracking;

/**
 * 2D Constant-Velocity GPS Kalman Filter in local tangent-plane metres.
 * Reduces GPS multipath jitter and marker shaking on the customer tracking map.
 */
public final class GpsKalmanFilter {

    private static final double METERS_PER_DEG_LAT = 111_132.92;
    private static final double DEFAULT_ACCURACY_METERS = 1.5;
    private static final double MIN_ACCURACY_METERS = 1.5;
    private static final double DEFAULT_PROCESS_ACCEL_MPS2 = 0.75;
    private static final double INITIAL_VELOCITY_SIGMA_MPS = 10.0;
    private static final double MAX_GAP_RESET_SECONDS = 60.0;

    public record FilteredFix(double lat, double lng, double speedMps, double bearingDeg, double adjustmentMeters) {
    }

    private final double processAccelVar;

    private boolean initialized;
    private double anchorLat;
    private double anchorLng;
    private double metersPerDegLng;
    private long lastTimestampMs;

    private double x;
    private double y;
    private double vx;
    private double vy;

    private double pPos;
    private double pPosVel;
    private double pVel;

    public GpsKalmanFilter() {
        this(DEFAULT_PROCESS_ACCEL_MPS2);
    }

    public GpsKalmanFilter(double processAccelMps2) {
        double sigmaA = processAccelMps2 > 0 ? processAccelMps2 : DEFAULT_PROCESS_ACCEL_MPS2;
        this.processAccelVar = sigmaA * sigmaA;
    }

    public synchronized void reset() {
        this.initialized = false;
    }

    public synchronized FilteredFix filter(double rawLat, double rawLng, Double accuracyMeters, long timestampMs) {
        double sigmaM = (accuracyMeters != null && Double.isFinite(accuracyMeters) && accuracyMeters > 0)
                ? Math.max(MIN_ACCURACY_METERS, accuracyMeters)
                : DEFAULT_ACCURACY_METERS;
        double rVar = sigmaM * sigmaM;

        if (!initialized) {
            initializeAt(rawLat, rawLng, rVar, timestampMs);
            return new FilteredFix(rawLat, rawLng, 0.0, 0.0, 0.0);
        }

        double dt = (timestampMs - lastTimestampMs) / 1000.0;
        if (dt <= 0.0) {
            double outLat = anchorLat + (x / METERS_PER_DEG_LAT);
            double outLng = anchorLng + (y / metersPerDegLng);
            return new FilteredFix(outLat, outLng, Math.hypot(vx, vy), computeBearing(vx, vy), 0.0);
        }
        if (dt > MAX_GAP_RESET_SECONDS) {
            initializeAt(rawLat, rawLng, rVar, timestampMs);
            return new FilteredFix(rawLat, rawLng, 0.0, 0.0, 0.0);
        }

        double zNorth = (rawLat - anchorLat) * METERS_PER_DEG_LAT;
        double zEast = (rawLng - anchorLng) * metersPerDegLng;

        double xPred = x + vx * dt;
        double yPred = y + vy * dt;
        double vxPred = vx;
        double vyPred = vy;

        double dt2 = dt * dt;
        double dt3 = dt2 * dt;
        double dt4 = dt2 * dt2;

        double qPos = 0.25 * dt4 * processAccelVar;
        double qPosVel = 0.5 * dt3 * processAccelVar;
        double qVel = dt2 * processAccelVar;

        double pPosPred = pPos + 2.0 * dt * pPosVel + dt2 * pVel + qPos;
        double pPosVelPred = pPosVel + dt * pVel + qPosVel;
        double pVelPred = pVel + qVel;

        double s = pPosPred + rVar;
        double kPos = pPosPred / s;
        double kVel = pPosVelPred / s;

        double innovNorth = zNorth - xPred;
        double innovEast = zEast - yPred;

        x = xPred + kPos * innovNorth;
        y = yPred + kPos * innovEast;
        vx = vxPred + kVel * innovNorth;
        vy = vyPred + kVel * innovEast;

        pPos = (1.0 - kPos) * pPosPred;
        pPosVel = (1.0 - kPos) * pPosVelPred;
        pVel = pVelPred - kVel * pPosVelPred;
        lastTimestampMs = timestampMs;

        double filteredLat = anchorLat + (x / METERS_PER_DEG_LAT);
        double filteredLng = anchorLng + (y / metersPerDegLng);
        double adjustmentMeters = Math.hypot(x - zNorth, y - zEast);

        return new FilteredFix(filteredLat, filteredLng, Math.hypot(vx, vy), computeBearing(vx, vy), adjustmentMeters);
    }

    private void initializeAt(double lat, double lng, double rVar, long timestampMs) {
        this.anchorLat = lat;
        this.anchorLng = lng;
        this.metersPerDegLng = Math.max(1_000.0, METERS_PER_DEG_LAT * Math.cos(Math.toRadians(lat)));
        this.x = 0.0;
        this.y = 0.0;
        this.vx = 0.0;
        this.vy = 0.0;
        this.pPos = rVar;
        this.pPosVel = 0.0;
        double initVelSigma = rVar > 100.0 ? 2.5 : INITIAL_VELOCITY_SIGMA_MPS;
        this.pVel = initVelSigma * initVelSigma;
        this.lastTimestampMs = timestampMs;
        this.initialized = true;
    }

    private static double computeBearing(double vNorth, double vEast) {
        if (Math.hypot(vNorth, vEast) < 0.3) {
            return 0.0;
        }
        double deg = Math.toDegrees(Math.atan2(vEast, vNorth));
        return deg < 0 ? deg + 360.0 : deg;
    }
}
