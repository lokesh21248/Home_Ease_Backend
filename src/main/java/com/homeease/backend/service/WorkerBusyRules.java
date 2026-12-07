package com.homeease.backend.service;

import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.enums.BookingStage;

import java.time.Duration;
import java.time.Instant;

/**
 * When does a booking a partner already holds stop them taking another one? Shared by dispatch and the acceptance
 * guard so the two cannot disagree.
 */
final class WorkerBusyRules {

    /** A slot starting further ahead than this does not stop the partner taking an instant job now. */
    static final Duration SCHEDULED_LOOKAHEAD = Duration.ofMinutes(60);
    /** Held bookings older than this are treated as abandoned records. */
    static final Duration ABANDONED_AFTER = Duration.ofHours(12);
    private static final Duration DEFAULT_SLOT_LENGTH = Duration.ofHours(1);

    private WorkerBusyRules() {
    }

    /** Accepted (or confirmed) but not started, and due later than the lookahead. */
    static boolean isUpcomingSlot(Booking held, Instant now) {
        boolean notUnderWay = held.getStatus() == BookingStage.ACCEPTED || held.getStatus() == BookingStage.CONFIRMED;
        return notUnderWay && held.getScheduledAt() != null
                && held.getScheduledAt().isAfter(now.plus(SCHEDULED_LOOKAHEAD));
    }

    static boolean isAbandoned(Booking held, Instant now) {
        if (held == null) return false;
        Instant jobTime = held.getScheduledAt() != null ? held.getScheduledAt() : held.getCreatedAt();
        return jobTime != null && !jobTime.isAfter(now.minus(ABANDONED_AFTER));
    }

    /**
     * Whether {@code held} (in an active stage) stops the partner taking work that starts now. A job under way or due
     * within the lookahead does; an upcoming slot does not (counting it removed a partner with any future booking from
     * all instant dispatch).
     */
    static boolean blocksInstantWork(Booking held, Instant now) {
        if (isAbandoned(held, now)) {
            return false;
        }
        return !isUpcomingSlot(held, now);
    }

    /** Whether the time windows of two slot bookings intersect. */
    static boolean slotsOverlap(Booking held, Booking target) {
        if (held.getScheduledAt() == null || target.getScheduledAt() == null) {
            return false;
        }
        return held.getScheduledAt().isBefore(endOf(target)) && endOf(held).isAfter(target.getScheduledAt());
    }

    /**
     * Buffer-aware overlap check: each active booking reserves [scheduledAt, expectedCompletionAt + bufferDuration].
     */
    static boolean slotsOverlapWithBuffer(Booking held, Booking target) {
        if (held == null || target == null || held.getScheduledAt() == null || target.getScheduledAt() == null) {
            return false;
        }
        return windowsOverlap(
                held.getScheduledAt(),
                endWithBufferOf(held),
                target.getScheduledAt(),
                endWithBufferOf(target));
    }

    static boolean windowsOverlap(Instant aStart, Instant aEnd, Instant bStart, Instant bEnd) {
        if (aStart == null || aEnd == null || bStart == null || bEnd == null) {
            return false;
        }
        return aStart.isBefore(bEnd) && aEnd.isAfter(bStart);
    }

    static Instant effectiveEndOf(Booking b) {
        if (b == null) return null;
        if (b.getExpectedCompletionAt() != null) return b.getExpectedCompletionAt();
        if (b.getScheduledEndAt() != null) return b.getScheduledEndAt();
        int mins = (b.getDurationMinutes() != null && b.getDurationMinutes() > 0) ? b.getDurationMinutes() : 60;
        return b.getScheduledAt() != null ? b.getScheduledAt().plus(Duration.ofMinutes(mins)) : null;
    }

    static int bufferMinutesOf(Booking b) {
        if (b == null) return 0;
        if (b.getWorkerBufferMinutesSnapshot() != null && b.getWorkerBufferMinutesSnapshot() >= 0) {
            return b.getWorkerBufferMinutesSnapshot();
        }
        if (b.getService() != null && b.getService().getBufferDurationMinutes() != null) {
            return Math.max(0, b.getService().getBufferDurationMinutes());
        }
        return 15;
    }

    static Instant endWithBufferOf(Booking b) {
        Instant end = effectiveEndOf(b);
        if (end == null) return null;
        return end.plus(Duration.ofMinutes(bufferMinutesOf(b)));
    }

    private static Instant endOf(Booking b) {
        return b.getScheduledEndAt() != null ? b.getScheduledEndAt() : b.getScheduledAt().plus(DEFAULT_SLOT_LENGTH);
    }
}
