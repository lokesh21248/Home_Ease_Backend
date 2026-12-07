package com.homeease.backend.exception;

import java.time.Instant;
import java.util.UUID;

/**
 * Thrown when a booking acceptance, slot selection, or time extension would overlap
 * another confirmed/active worker booking (including its buffer duration), worker break, or time off (HTTP 409).
 */
public class ScheduleConflictException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final UUID conflictingBookingId;
    private final Instant conflictStart;
    private final Instant conflictEnd;

    public ScheduleConflictException(String message) {
        this(message, null, null, null);
    }

    public ScheduleConflictException(String message, UUID conflictingBookingId, Instant conflictStart, Instant conflictEnd) {
        super(message);
        this.conflictingBookingId = conflictingBookingId;
        this.conflictStart = conflictStart;
        this.conflictEnd = conflictEnd;
    }

    public UUID getConflictingBookingId() {
        return conflictingBookingId;
    }

    public Instant getConflictStart() {
        return conflictStart;
    }

    public Instant getConflictEnd() {
        return conflictEnd;
    }
}
