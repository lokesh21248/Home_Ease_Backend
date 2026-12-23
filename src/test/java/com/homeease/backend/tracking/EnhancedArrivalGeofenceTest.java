package com.homeease.backend.tracking;

import static org.junit.jupiter.api.Assertions.*;
import com.homeease.backend.tracking.ArrivalGeofence.Verdict;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class EnhancedArrivalGeofenceTest {
    private static final double LAT = 17.4486, LNG = 78.3908;
    private static final long T = 1_800_000_000_000L;
    private final UUID booking = UUID.randomUUID(), worker = UUID.randomUUID();
    private final EnhancedArrivalGeofence fence = new EnhancedArrivalGeofence(ArrivalGeofence.Config.defaults());

    private GpsFix fix(double meters, long time, Double accuracy, Double speed) {
        return new GpsFix(LAT + meters / 111_195.0, LNG, T + time, accuracy, speed, null);
    }
    private ArrivalGeofence.Evaluation eval(double meters, long time, Double accuracy, Double speed) {
        return fence.evaluate(booking, worker, fix(meters, time, accuracy, speed), LAT, LNG, T + time);
    }

    @Test void establishesArrivalAtTenSecondCadence() {
        assertEquals(Verdict.INSIDE_CONFIRMING, eval(30, 0, 5.0, 0.0).verdict());
        assertEquals(Verdict.INSIDE_CONFIRMING, eval(25, 10_000, 5.0, 0.0).verdict());
        assertEquals(Verdict.ARRIVED, eval(20, 20_000, 5.0, 0.0).verdict());
    }
    @Test void refusesUncertainBoundaryAndUnknownAccuracy() {
        assertEquals(Verdict.NEARBY, eval(65, 0, 20.0, 0.0).verdict());
        assertEquals(Verdict.IGNORED, eval(20, 10_000, null, 0.0).verdict());
        assertEquals(1, eval(20, 20_000, 5.0, 0.0).consecutiveFixes());
    }
    @Test void longGapResetsDwell() {
        eval(20, 0, 5.0, 0.0);
        eval(20, 10_000, 5.0, 0.0);
        assertEquals(1, eval(20, 36_000, 5.0, 0.0).consecutiveFixes());
    }
    @Test void outsideObservationDoesNotAllowAReplayToRestart() {
        eval(20, 0, 5.0, 0.0);
        eval(80, 10_000, 5.0, 0.0);
        assertEquals(Verdict.IGNORED, eval(20, 5_000, 5.0, 0.0).verdict());
        assertEquals(1, eval(60, 20_000, 5.0, 0.0).consecutiveFixes());
    }
    @Test void staleAndFutureFixesNeverCount() {
        assertEquals(Verdict.IGNORED, fence.evaluate(booking, worker, fix(20, 0, 5.0, 0.0), LAT, LNG, T + 30_001).verdict());
        assertEquals(Verdict.IGNORED, fence.evaluate(booking, worker, fix(20, 6_000, 5.0, 0.0), LAT, LNG, T).verdict());
    }
    @Test void workerOrDestinationChangeResetsStreak() {
        eval(20, 0, 5.0, 0.0);
        eval(20, 10_000, 5.0, 0.0);
        UUID newWorker = UUID.randomUUID();
        assertEquals(1, fence.evaluate(booking, newWorker, fix(20, 20_000, 5.0, 0.0), LAT, LNG, T + 20_000).consecutiveFixes());
        assertEquals(1, fence.evaluate(booking, newWorker, fix(20, 30_000, 5.0, 0.0), LAT + .00005, LNG, T + 30_000).consecutiveFixes());
    }
    @Test void unknownSpeedStillRejectsFastTravelFromDisplacement() {
        eval(150, 0, 5.0, null);
        assertEquals(Verdict.NEARBY, eval(20, 3_000, 5.0, null).verdict());
        assertEquals(1, eval(20, 13_000, 5.0, null).consecutiveFixes());
    }
    @Test void poorFixBreaksStreakAndFastReportedSpeedCannotArrive() {
        eval(20, 0, 5.0, 0.0);
        eval(20, 10_000, 5.0, 0.0);
        assertEquals(Verdict.IGNORED, eval(20, 20_000, 45.0, 0.0).verdict());
        assertEquals(1, eval(20, 30_000, 5.0, 0.0).consecutiveFixes());
        assertEquals(Verdict.NEARBY, eval(20, 40_000, 5.0, 8.0).verdict());
    }
}
