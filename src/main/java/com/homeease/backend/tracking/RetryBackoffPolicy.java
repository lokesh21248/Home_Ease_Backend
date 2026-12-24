package com.homeease.backend.tracking;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Exponential retry backoff schedule matching the tracking reliability specification:
 * {@code 2, 4, 8, 16, 30 seconds} with bounded random jitter.
 */
public final class RetryBackoffPolicy {

    private static final int[] SCHEDULE_SECONDS = { 2, 4, 8, 16, 30 };
    private static final List<Integer> SCHEDULE_LIST = List.of(2, 4, 8, 16, 30);
    public static final double DEFAULT_JITTER_RATIO = 0.20;

    private RetryBackoffPolicy() {
    }

    public static List<Integer> scheduleSeconds() {
        return SCHEDULE_LIST;
    }

    public static int baseDelaySeconds(int attempt) {
        int idx = Math.max(0, Math.min(attempt - 1, SCHEDULE_SECONDS.length - 1));
        return SCHEDULE_SECONDS[idx];
    }

    public static long delayMillisWithJitter(int attempt, double jitterRatio) {
        long baseMs = baseDelaySeconds(attempt) * 1000L;
        double clampedRatio = Math.max(0.0, Math.min(jitterRatio, 0.5));
        if (clampedRatio == 0.0) {
            return baseMs;
        }
        double factor = 1.0 + ThreadLocalRandom.current().nextDouble(-clampedRatio, clampedRatio);
        return Math.max(500L, Math.round(baseMs * factor));
    }

    public static long delayMillisWithJitter(int attempt) {
        return delayMillisWithJitter(attempt, DEFAULT_JITTER_RATIO);
    }

    public static long computeJitteredExponentialMillis(int attempt, long initialSeconds, long maxSeconds, double jitterRatio) {
        long safeInitial = Math.max(1L, initialSeconds);
        long safeMax = Math.max(safeInitial, maxSeconds);
        double rawSeconds = safeInitial * Math.pow(2.0, Math.max(0, attempt - 1));
        long cappedMs = Math.round(Math.min((double) safeMax, rawSeconds) * 1000.0);
        double clampedRatio = Math.max(0.0, Math.min(jitterRatio, 0.5));
        if (clampedRatio == 0.0) {
            return cappedMs;
        }
        double factor = 1.0 + ThreadLocalRandom.current().nextDouble(-clampedRatio, clampedRatio);
        return Math.max(500L, Math.round(cappedMs * factor));
    }

    public static int retryAfterSecondsWithJitter(int attempt) {
        return (int) Math.max(1L, Math.round(delayMillisWithJitter(attempt) / 1000.0));
    }
}
