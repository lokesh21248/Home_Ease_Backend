package com.homeease.backend.exception;

import com.homeease.backend.service.WorkerEligibility;

/**
 * The partner asked to go online but the backend says they cannot receive bookings yet. Carries the exact list of what
 * is missing so the app can show it. Reported as HTTP 409; the partner stays offline.
 */
public class WorkerNotEligibleException extends RuntimeException {

    private final transient WorkerEligibility eligibility;

    public WorkerNotEligibleException(WorkerEligibility eligibility) {
        super(eligibility.missing().isEmpty()
                ? "You cannot go online yet."
                : eligibility.missing().get(0).message());
        this.eligibility = eligibility;
    }

    public WorkerEligibility getEligibility() {
        return eligibility;
    }
}
