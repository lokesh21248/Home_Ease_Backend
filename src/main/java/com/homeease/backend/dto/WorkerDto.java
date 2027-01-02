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
        private Double speed;     // Speed in m/s or km/h
        private Double accuracy;  // GPS accuracy in metres (max 50m)
        private Long timestamp;
        @com.fasterxml.jackson.annotation.JsonAlias({"clientSequence", "clientSeq", "sequenceNumber", "seq"})
        private Long clientSequence;
        private String workerId;
        private String partnerId;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class DailyEarningPoint {
        private String date;
        private String label;
        private BigDecimal gross;
        private BigDecimal netPayout;
        private Integer jobs;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class EarningsResponse {
        private BigDecimal totalEarnings;
        private BigDecimal totalCommissionPaid;
        private BigDecimal netPayout;
        private Integer completedBookingsCount;
        private BigDecimal todayGross;
        private BigDecimal todayNetPayout;
        private Integer todayJobsCount;
        private BigDecimal weeklyGross;
        private BigDecimal weeklyNetPayout;
        private Integer weeklyJobsCount;
        private BigDecimal monthlyGross;
        private BigDecimal monthlyNetPayout;
        private Integer monthlyJobsCount;
        private BigDecimal availableBalance;
        private BigDecimal pendingEarnings;
        private BigDecimal withdrawnAmount;
        private List<DailyEarningPoint> dailyBreakdown;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WalletSummaryResponse {
        private UUID workerId;
        private BigDecimal availableBalance;
        private BigDecimal pendingEarnings;
        private BigDecimal withdrawnAmount;
        private BigDecimal totalEarnings;
        private BigDecimal totalCommissionPaid;
        private Integer completedBookingsCount;
        private String currency;
        private String bankAccountNo;
        private String bankIfsc;
        private Boolean payoutsEnabled;
        private BigDecimal minWithdrawalAmount;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WalletTransactionItem {
        private String id;
        private String title;
        private String description;
        private BigDecimal amount;
        private BigDecimal grossAmount;
        private BigDecimal commissionAmount;
        private String type; // credit, payout
        private String status; // COMPLETED, INITIATED, PROCESSING, SUCCESS, FAILED
        private String referenceId;
        private UUID bookingId;
        private UUID batchId;
        private String paymentMethod;
        private String failureReason;
        private Instant timestamp;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class WalletWithdrawRequest {
        private UUID userId;
        @NotNull(message = "Withdrawal amount is required")
        private BigDecimal amount;
        private String idempotencyKey;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WalletWithdrawResponse {
        private UUID batchId;
        private BigDecimal amount;
        private BigDecimal availableBalanceAfter;
        private String status;
        private String idempotencyKey;
        private String bankAccountNo;
        private String bankIfsc;
        private String payoutMethod;
        private String referenceId;
        private String message;
        private Instant createdAt;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WorkerPreferencesDto {
        private String preferredLanguage;
        private Boolean pushNotificationsEnabled;
        private Boolean soundAlertsEnabled;
        private Boolean smsUpdatesEnabled;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WorkerNotificationDto {
        private UUID id;
        private String title;
        private String body;
        private String type;
        private Boolean isRead;
        private Instant timestamp;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WorkerReviewItemDto {
        private UUID id;
        private UUID bookingId;
        private String customerName;
        private Integer rating;
        private String comment;
        private String serviceName;
        private Instant createdAt;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class RatingDistributionItem {
        private Integer stars;
        private Integer count;
        private Integer percentage;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WorkerReviewsResponse {
        private Double overallRating;
        private Integer totalReviews;
        private List<RatingDistributionItem> starDistribution;
        private List<WorkerReviewItemDto> reviews;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class CreateSupportTicketRequest {
        private UUID bookingId;
        private String category;
        @NotBlank(message = "Subject is required")
        private String subject;
        @NotBlank(message = "Message is required")
        private String message;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class SupportTicketResponse {
        private UUID ticketId;
        private UUID bookingId;
        private String category;
        private String subject;
        private String message;
        private String status;
        private Instant createdAt;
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
        private java.time.Instant expiresAt;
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
        private UUID serviceId;
        private String serviceName;
        private String customerName;
        private String customerPhone;
        private String address;
        private String servicePincode;
        private String timeWindow;
        private String status;
        private Instant scheduledAt;
        private Instant scheduledEndAt;
        private Integer durationMinutes;
        private Integer confirmedDurationMinutes;
        private Integer extendedDurationMinutes;
        private Integer workerBufferMinutes;
        private BigDecimal workerPayout;
        private String paymentMethod;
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

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class TimeWindowDto {
        private String startTime; // "HH:mm"
        private String endTime;   // "HH:mm"
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class SaveDateAvailabilityRequest {
        private LocalDate date;
        private UUID serviceId;
        private String timezone;
        private List<TimeWindowDto> slots;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class DateAvailabilityResponse {
        private UUID dateAvailabilityId;
        private String date; // "YYYY-MM-DD"
        private UUID serviceId;
        private String timezone;
        private Boolean isExplicitlyCleared;
        private List<TimeWindowDto> slots;
        private Instant updatedAt;
    }
}
