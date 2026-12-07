package com.homeease.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.homeease.backend.service.WorkerEligibility;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

public class WorkerDto {

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class KycRegisterRequest {
        private UUID userId;
        private String fullName;
        private String address;
        private String panNumber;
        private String panDocUrl;
        private String aadhaarNumber;
        private String aadhaarDocUrl;
        private String bankAccountNo;
        private String bankIfsc;
        private List<String> serviceIds;
        private List<String> subServiceIds;
        private String avatarUrl;
        private String gender;
        private LocalDate dob;
        private Integer experienceYears;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class UpdateWorkerProfileRequest {
        private UUID userId;
        private String fullName;
        private String email;
        private String address;
        private String avatarUrl;
        private String gender;
        private LocalDate dob;
        private Integer experienceYears;
        private String panNumber;
        private String panDocUrl;
        private String aadhaarDocUrl;
        private String workingPincodes;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class UpdateBankDetailsRequest {
        private UUID userId;
        private String accountHolderName;
        private String bankAccountNo;
        private String accountNumber;
        private String bankIfsc;
        private String ifscCode;
        private String bankName;
        private String upiId;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class KycSubmissionResponse {
        private UUID workerId;
        private Boolean isVerified;
        private String kycStatus;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class StatusToggleRequest {
        @NotNull(message = "Online status is required")
        private Boolean isOnline;
        private Double lat;
        private Double lng;
        private String zone;
        private UUID userId;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class LocationUpdateRequest {
        private String bookingId;
        @NotNull(message = "Latitude is required")
        private Double lat;
        @NotNull(message = "Longitude is required")
        private Double lng;
        private Double bearing;   // Heading in degrees (0-360) for marker rotation
        private Double speed;     // Speed in km/h
        private Double accuracy;  // GPS accuracy in metres
        private Long timestamp;
        private String workerId;
        private String partnerId;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class EarningsResponse {
        private BigDecimal totalEarnings;
        private BigDecimal totalCommissionPaid;
        private BigDecimal netPayout;
        private Integer completedBookingsCount;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WorkerProfileResponse {
        private UUID workerId;
        private UUID userId;
        private Object user;
        private String fullName;
        private String phoneNumber;
        private String email;
        private String address;
        private String avatarUrl;
        private String panNumber;
        private String panDocUrl;
        private String aadhaarNumber;
        private String aadhaarDocUrl;
        private String bankAccountNo;
        private String bankIfsc;
        private Boolean isOnline;
        private Boolean isVerified;
        private String kycStatus;
        private String gender;
        private LocalDate dob;
        private Integer experienceYears;
        private List<String> serviceIds;
        private List<String> subServiceIds;
        private Double currentLat;
        private Double currentLng;
        private Double rating;
        private Integer jobsCompleted;
        private String workingPincodes;
        /** Backend verdict: may this partner receive bookings (verified, services, pincodes, usable location)? */
        private Boolean dispatchEligible;
        /** What is still missing, each {code, message}. Empty when eligible. */
        private List<WorkerEligibility.Requirement> missingRequirements;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class WorkerBookingRequestResponse {
        private UUID bookingId;
        private UUID serviceId;
        private String bookingType; // INSTANT, SCHEDULED
        private String status;
        private String serviceName;
        private String subServiceName;
        private String customerName;
        private String customerPhone;
        private String customerAddress;
        private String pincode;
        private String servicePincode;
        private Double userLat;
        private Double userLng;
        private BigDecimal totalAmount;
        private BigDecimal workerPayout;
        private Integer durationMinutes;
        private Integer pricingVersion;
        private List<String> includedTasks;
        private List<String> excludedTasks;
        private String equipmentRequirements;
        private Boolean requireCompletionPhoto;
        private Boolean requireStartPin;
        private java.time.Instant scheduledAt;
        private java.time.Instant scheduledEndAt;
        private Integer estimatedArrivalMinutes;
        private java.time.Instant createdAt;
    }

    // --- Worker Availability & Time-Off DTOs ---

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class DayScheduleDto {
        private Integer dayOfWeek; // 1 = Monday, 7 = Sunday
        private String dayName;    // "Monday", "Tuesday", etc.
        private Boolean isAvailable;
        private String startTime;      // "08:00"
        private String endTime;        // "20:00"
        private String breakStartTime; // "13:00"
        private String breakEndTime;   // "14:00"
        private Integer slotDurationMins; // 60
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class SaveWeeklyAvailabilityRequest {
        @NotNull(message = "Schedule list cannot be null")
        private List<DayScheduleDto> schedule;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class TimeOffRequest {
        @NotNull(message = "Start date is required")
        private LocalDate startDate;
        @NotNull(message = "End date is required")
        private LocalDate endDate;
        private String reason;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class TimeOffResponse {
        private UUID timeOffId;
        private LocalDate startDate;
        private LocalDate endDate;
        private String reason;
        private Instant createdAt;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WorkerScheduleSlotDto {
        private UUID bookingId;
        private String serviceName;
        private String customerName;
        private String customerPhone;
        private String address;
        private String timeWindow;
        private String status;
        private Instant scheduledAt;
        private Instant scheduledEndAt;
        private Integer durationMinutes;
        private Integer workerBufferMinutes;
        private BigDecimal workerPayout;
        private String bookingType;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class WorkerTodayScheduleResponse {
        private String date; // "2026-11-01"
        private Integer totalJobsToday;
        private Integer completedCount;
        private List<WorkerScheduleSlotDto> schedule;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class UpdateWorkerServicesRequest {
        private UUID userId;
        private List<String> serviceIds;
        private List<String> subServiceIds;
        private String workingPincodes;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class WorkerServicesResponse {
        private UUID workerId;
        private List<UUID> serviceIds;
        private List<String> serviceNames;
        private List<UUID> subServiceIds;
        private List<String> subServiceNames;
        private List<WorkerServiceEligibilityItem> services;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WorkerServiceEligibilityItem {
        private UUID serviceId;
        private String serviceCode;
        private String name;
        private String imageUrl;
        private BigDecimal basePrice;
        private BigDecimal workerPayout;
        private Integer estimatedMinutes;
        private Integer minDurationMinutes;
        private Integer maxDurationMinutes;
        private String pricingType;
        private String approvalStatus;
        private String requestedBy;
        private String notes;
        private List<String> includedTasks;
        private List<String> excludedTasks;
        private String equipmentRequirements;
        private Boolean requireCompletionPhoto;
        private Boolean requireStartPin;
        private String genderPreference;
        private Integer pricingVersion;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class WorkerRequestServiceApprovalRequest {
        private List<UUID> serviceIds;
        private UUID serviceId;
        private String notes;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WorkerEligibilityResponse {
        private UUID workerId;
        private String fullName;
        private Boolean online;
        private Boolean verified;
        private Boolean serviceMatched;
        private Boolean locationValid;
        private Boolean withinRadius;
        private Double distanceKm;
        private Boolean workingDayMatched;
        private Boolean workingHoursMatched;
        private Boolean slotAvailable;
        private Boolean eligible;
        private List<String> rejectionReasons;
    }
}
