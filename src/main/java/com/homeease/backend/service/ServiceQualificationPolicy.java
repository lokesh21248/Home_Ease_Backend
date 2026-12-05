package com.homeease.backend.service;

import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.entity.WorkerServiceEligibility;
import com.homeease.backend.model.enums.GenderPreference;
import com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus;

import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Optional;

/**
 * Single authoritative policy for V29 service qualification, approval gating,
 * gender matching, and worker profile PII validation/masking.
 */
public final class ServiceQualificationPolicy {

    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private ServiceQualificationPolicy() {
    }

    /**
     * Returns true when a service carries restricted specialist qualifications and therefore
     * must NEVER grant qualification automatically when a WorkerServiceEligibility record is missing.
     */
    public static boolean requiresExplicitApproval(ServiceEntity service, boolean globalRequireApproval) {
        if (globalRequireApproval) {
            return true;
        }
        if (service == null) {
            return false;
        }
        if (hasNonEmptySkillsJson(service.getEligibleSkillsJson())) {
            return true;
        }
        if (service.getGenderPreference() != null && service.getGenderPreference() != GenderPreference.ANY) {
            return true;
        }
        return Boolean.TRUE.equals(service.getRequireCompletionPhoto());
    }

    public static boolean hasNonEmptySkillsJson(String json) {
        if (json == null) {
            return false;
        }
        String trimmed = json.trim();
        if (trimmed.isEmpty() || "[]".equals(trimmed) || "null".equalsIgnoreCase(trimmed)) {
            return false;
        }
        String inner = trimmed.startsWith("[") && trimmed.endsWith("]")
                ? trimmed.substring(1, trimmed.length() - 1).replace("\"", "").trim()
                : trimmed;
        return !inner.isEmpty();
    }

    public static boolean matchesGenderPreference(Worker worker, ServiceEntity service) {
        if (service == null || service.getGenderPreference() == null
                || service.getGenderPreference() == GenderPreference.ANY) {
            return true;
        }
        String wg = worker != null && worker.getGender() != null ? worker.getGender().trim() : "";
        return service.getGenderPreference().name().equalsIgnoreCase(wg);
    }

    public static boolean isEligibilityApproved(Optional<WorkerServiceEligibility> eligibilityOpt) {
        return eligibilityOpt.isPresent()
                && eligibilityOpt.get().getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED;
    }

    public static String normalizeGender(String rawGender) {
        if (rawGender == null || rawGender.isBlank()) {
            return null;
        }
        String upper = rawGender.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "M", "MALE" -> "MALE";
            case "F", "FEMALE" -> "FEMALE";
            case "O", "OTHER", "NON_BINARY", "NON-BINARY" -> "OTHER";
            default -> throw new BadRequestException("Invalid gender '" + rawGender + "'. Allowed values: MALE, FEMALE, OTHER.");
        };
    }

    public static LocalDate validateAdultDob(LocalDate dob) {
        if (dob == null) {
            return null;
        }
        LocalDate today = LocalDate.now(IST_ZONE);
        if (dob.isAfter(today)) {
            throw new BadRequestException("Date of birth cannot be in the future.");
        }
        int age = Period.between(dob, today).getYears();
        if (age < 18) {
            throw new BadRequestException("Partner must be at least 18 years old.");
        }
        if (age > 100) {
            throw new BadRequestException("Please enter a valid date of birth.");
        }
        return dob;
    }

    public static Integer normalizeExperienceYears(Integer years) {
        if (years == null) {
            return null;
        }
        if (years < 0 || years > 60) {
            throw new BadRequestException("Experience years must be between 0 and 60.");
        }
        return years;
    }

    public static String maskAadhaar(String aadhaar) {
        if (aadhaar == null || aadhaar.isBlank()) {
            return null;
        }
        String digits = aadhaar.replaceAll("\\D", "");
        if (digits.length() < 4) {
            return "XXXX-XXXX-XXXX";
        }
        return "XXXX-XXXX-" + digits.substring(digits.length() - 4);
    }
}
