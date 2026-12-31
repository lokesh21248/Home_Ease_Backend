package com.homeease.backend.service;

import com.homeease.backend.model.entity.Worker;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The single, backend-owned answer to "can this partner receive bookings?". The partner app shows what this says and
 * nothing it has cached locally: a partner is eligible only when verified, not blocked, offering at least one service,
 * configured with at least one valid working PIN code, and reporting a usable recent location.
 */
public record WorkerEligibility(boolean eligible, List<Requirement> missing) {

    public static final String KYC_NOT_VERIFIED = "KYC_NOT_VERIFIED";
    public static final String ACCOUNT_BLOCKED = "ACCOUNT_BLOCKED";
    public static final String NO_SERVICES = "NO_SERVICES";
    public static final String NO_WORKING_PINCODES = "NO_WORKING_PINCODES";
    public static final String LOCATION_REQUIRED = "LOCATION_REQUIRED";

    /** One thing the partner still has to do. {@code message} is plain language, ready to show. */
    public record Requirement(String code, String message) {
    }

    /**
     * @param hasServices   the partner has at least one service/skill link
     * @param locationFresh a usable location was supplied with this request, or the stored one is recent enough
     */
    public static WorkerEligibility evaluate(Worker worker, boolean hasServices, boolean locationFresh, Instant now) {
        List<Requirement> missing = new ArrayList<>();
        if (worker == null) {
            missing.add(new Requirement(KYC_NOT_VERIFIED, "Complete your partner registration and KYC."));
            return new WorkerEligibility(false, List.copyOf(missing));
        }
        if (!Boolean.TRUE.equals(worker.getIsVerified())) {
            missing.add(new Requirement(KYC_NOT_VERIFIED, kycMessage(worker.getKycStatus())));
        }
        if (worker.getBlockedUntil() != null && worker.getBlockedUntil().isAfter(now)) {
            missing.add(new Requirement(ACCOUNT_BLOCKED,
                    "New bookings are paused for your account until " + worker.getBlockedUntil() + "."));
        }
        if (!hasServices) {
            missing.add(new Requirement(NO_SERVICES, "Select at least one service you provide."));
        }
        if (PincodeUtils.parseWorkingPincodes(worker.getWorkingPincodes()).isEmpty()) {
            missing.add(new Requirement(NO_WORKING_PINCODES, "Add at least one active working PIN code to go online."));
        }
        if (!locationFresh) {
            missing.add(new Requirement(LOCATION_REQUIRED, "Turn on location so customers nearby can be matched to you."));
        }
        return new WorkerEligibility(missing.isEmpty(), List.copyOf(missing));
    }

    private static String kycMessage(String kycStatus) {
        if (kycStatus == null) return "Complete your partner registration and KYC.";
        return switch (kycStatus.trim().toUpperCase()) {
            case "PENDING" -> "Your documents are being reviewed. You can go online once you are verified.";
            case "REJECTED" -> "Your verification was not approved. Update your documents and resubmit.";
            case "NOT_UPLOADED" -> "Upload your KYC documents to get verified.";
            default -> "Complete your partner registration and KYC.";
        };
    }
}
