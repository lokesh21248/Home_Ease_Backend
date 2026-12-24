package com.homeease.tracking.util;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Exponential retry backoff schedule matching the tracking reliability specification:
 * {@code 2, 4, 8, 16, 30 seconds} with bounded random jitter to prevent thundering-herd retries.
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

    /**
     * Base backoff in seconds for a 1-indexed retry attempt (clamped to {@code [2, 4, 8, 16, 30]}).
     */
    public static int baseDelaySeconds(int attempt) {
        int idx = Math.max(0, Math.min(attempt - 1, SCHEDULE_SECONDS.length - 1));
        return SCHEDULE_SECONDS[idx];
    }

    /**
     * Jittered backoff in milliseconds for a 1-indexed retry attempt.
     */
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

    /**
     * Jittered retry-after hint in whole seconds (at least 1s).
     */
    public static int retryAfterSecondsWithJitter(int attempt) {
        return (int) Math.max(1L, Math.round(delayMillisWithJitter(attempt) / 1000.0));
    }
}
