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

    /**
     * Whether {@code held} (in an active stage) stops the partner taking work that starts now. A job under way or due
     * within the lookahead does; an upcoming slot does not (counting it removed a partner with any future booking from
     * all instant dispatch).
     */
    static boolean blocksInstantWork(Booking held, Instant now) {
        Instant jobTime = held.getScheduledAt() != null ? held.getScheduledAt() : held.getCreatedAt();
        if (jobTime != null && !jobTime.isAfter(now.minus(ABANDONED_AFTER))) {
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

    private static Instant endOf(Booking b) {
        return b.getScheduledEndAt() != null ? b.getScheduledEndAt() : b.getScheduledAt().plus(DEFAULT_SLOT_LENGTH);
    }
}
