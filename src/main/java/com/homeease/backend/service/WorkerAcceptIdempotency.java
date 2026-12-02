package com.homeease.backend.service;

import com.homeease.backend.exception.JobAlreadyAcceptedException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingStage;

import java.util.UUID;

/**
 * Shared acceptance rule for both legacy and atomic worker endpoints.
 * Must be called while holding the booking row lock, before side effects.
 */
public final class WorkerAcceptIdempotency {

    private WorkerAcceptIdempotency() { }

    /**
     * @return true only when this worker already owns an active booking.
     *         false when the booking is available for first acceptance.
     * @throws JobAlreadyAcceptedException when another worker owns it or
     *         the booking has progressed to an unavailable terminal state.
     */
    public static boolean isRepeatAcceptance(Booking booking, UUID workerUserId) {
        BookingStage status = booking.getStatus();
        if (status == BookingStage.SEARCHING ||
            status == BookingStage.REQUESTED ||
            status == BookingStage.PENDING) {
            return false;
        }

        Worker assigned = booking.getWorker();
        boolean active = status == BookingStage.ACCEPTED ||
                status == BookingStage.CONFIRMED ||
                status == BookingStage.ON_THE_WAY ||
                status == BookingStage.ARRIVED ||
                status == BookingStage.IN_PROGRESS;

        if (active && assigned != null && workerUserId != null &&
                (workerUserId.equals(assigned.getWorkerId()) ||
                 (assigned.getUser() != null && workerUserId.equals(assigned.getUser().getUserId())))) {
            return true;
        }

        if (active && assigned != null) {
            throw new JobAlreadyAcceptedException("This job has already been accepted by another partner.");
        }
        throw new JobAlreadyAcceptedException("This booking is no longer available for acceptance.");
    }
}
