package com.homeease.backend.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.homeease.backend.model.enums.GenderPreference;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.model.enums.ServiceStatus;
import com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public class AdminServiceManagementDto {

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class CreateServiceRequest {
        @NotBlank(message = "Service name is required")
        private String name;

        private String serviceCode;
        private ServiceStatus status;
        private String slug;
        private String subtitle;

        @JsonAlias("shortDescription")
        private String shortDescription;

        private String description;
        private String imageUrl;

        @JsonAlias({"bannerImageUrl", "bannerImage"})
        private String bannerImage;

        private List<String> includedTasks;
        private List<String> excludedTasks;

        @DecimalMin(value = "0.0", message = "Rating must be >= 0")
        private BigDecimal rating;

        private Integer totalReviews;

        @DecimalMin(value = "0.0", message = "Base price must be >= 0")
        private BigDecimal basePrice;

        @DecimalMin(value = "0.0", message = "Starting price must be >= 0")
        private BigDecimal startingPrice;

        @DecimalMin(value = "0.0", message = "MRP must be >= 0")
        private BigDecimal mrp;

        @Min(value = 1, message = "Estimated minutes must be >= 1")
        private Integer estimatedMinutes;

        @Min(value = 1, message = "Minimum duration must be >= 1")
        private Integer minDurationMinutes;

        @Min(value = 1, message = "Maximum duration must be >= 1")
        private Integer maxDurationMinutes;

        @Min(value = 1, message = "Additional interval must be >= 1")
        private Integer additionalIntervalMinutes;

        @DecimalMin(value = "0.0", message = "Additional interval price must be >= 0")
        private BigDecimal additionalIntervalPrice;

        @DecimalMin(value = "0.0", message = "GST must be >= 0")
        @DecimalMax(value = "100.0", message = "GST must be <= 100")
        private BigDecimal gstPercentage;

        @DecimalMin(value = "0.0", message = "Worker payout must be >= 0")
        private BigDecimal workerPayout;

        private Boolean requireConfirmedQuote;
        private PricingModel pricingType;
        private String cancellationPolicy;
        private String bookingTypes;
        private List<String> bookingTypesList;
        private Boolean instantBookingEnabled;
        private Boolean scheduledBookingEnabled;
        private Integer advanceBookingDays;
        private Integer minNoticeMinutes;
        private Integer bufferDurationMinutes;
        private List<String> eligibleSkills;
        private List<UUID> approvedWorkerIds;
        private GenderPreference genderPreference;
        private String equipmentRequirements;
        private Boolean requireCompletionPhoto;
        private Boolean requireStartPin;
        private Boolean allPincodesEnabled;
        private List<String> availablePincodes;
        private Boolean isActive;
        private Boolean isFeatured;
        private Integer displayOrder;
        private Long expectedVersion;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class UpsertBookableServiceRequest {
        @NotBlank(message = "Service name is required")
        private String name;

        private String serviceCode;
        private ServiceStatus status;
        private String slug;
        private String description;

        @JsonAlias({"shortDescription", "subtitle"})
        private String shortDescription;

        private String imageUrl;

        @JsonAlias({"bannerImageUrl", "bannerImage"})
        private String bannerImageUrl;

        private List<String> includedTasks;
        private List<String> excludedTasks;

        @NotNull(message = "Base price is required")
        @DecimalMin(value = "0.0", message = "Base price must be >= 0")
        private BigDecimal basePrice;

        @DecimalMin(value = "0.0", message = "MRP must be >= 0")
        private BigDecimal mrp;

        @Min(value = 1, message = "Estimated duration must be >= 1 minute")
        private Integer estimatedMinutes;

        @Min(value = 1, message = "Minimum duration must be >= 1 minute")
        private Integer minDurationMinutes;

        @Min(value = 1, message = "Maximum duration must be >= 1 minute")
        private Integer maxDurationMinutes;

        @Min(value = 1, message = "Additional interval must be >= 1 minute")
        private Integer additionalIntervalMinutes;

        @DecimalMin(value = "0.0", message = "Additional interval price must be >= 0")
        private BigDecimal additionalIntervalPrice;

        @DecimalMin(value = "0.0", message = "GST must be >= 0")
        @DecimalMax(value = "100.0", message = "GST must be <= 100")
        private BigDecimal gstPercentage;

        @DecimalMin(value = "0.0", message = "Worker payout must be >= 0")
        private BigDecimal workerPayout;

        private Boolean requireConfirmedQuote;
        private PricingModel pricingType;
        private List<String> bookingTypes;
        private Boolean instantBookingEnabled;
        private Boolean scheduledBookingEnabled;
        private Integer advanceBookingDays;
        private Integer minNoticeMinutes;
        private Integer bufferDurationMinutes;
        private String cancellationPolicy;

        private List<String> eligibleSkills;
        private List<UUID> approvedWorkerIds;
        private GenderPreference genderPreference;
        private String equipmentRequirements;
        private Boolean requireCompletionPhoto;
        private Boolean requireStartPin;
        private Boolean allPincodesEnabled;
        private List<String> availablePincodes;

        private Boolean isActive;
        private Boolean isFeatured;
        private Integer displayOrder;
        private Long expectedVersion;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class UpdateServicePricingRequest {
        private PricingModel pricingType;
        @DecimalMin(value = "0.0")
        private BigDecimal basePrice;
        @DecimalMin(value = "0.0")
        private BigDecimal mrp;
        @Min(1)
        private Integer minDurationMinutes;
        @Min(1)
        private Integer maxDurationMinutes;
        @Min(1)
        private Integer additionalIntervalMinutes;
        @DecimalMin(value = "0.0")
        private BigDecimal additionalIntervalPrice;
        @DecimalMin(value = "0.0")
        @DecimalMax(value = "100.0")
        private BigDecimal gstPercentage;
        @DecimalMin(value = "0.0")
        private BigDecimal workerPayout;
        private Boolean requireConfirmedQuote;
        private Long expectedVersion;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class UpdateServicePincodesRequest {
        private Boolean allPincodesEnabled;
        private List<String> pincodes;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class AssignWorkersToServiceRequest {
        @NotNull(message = "workerIds list is required")
        private List<UUID> workerIds;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class WorkerEligibilityDecisionRequest {
        @NotNull(message = "Approval status is required")
        private WorkerEligibilityApprovalStatus approvalStatus;
        private String notes;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class WorkerEligibilitySummary {
        private UUID eligibilityId;
        private UUID workerId;
        private String workerName;
        private String phoneNumber;
        private String gender;
        private Boolean isVerified;
        private Boolean isOnline;
        private String workingPincodes;
        private WorkerEligibilityApprovalStatus approvalStatus;
        private String requestedBy;
        private String notes;
        private Instant approvedAt;
        private Instant updatedAt;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class BookableServiceAdminResponse {
        private UUID serviceId;
        private String serviceCode;
        private ServiceStatus status;
        private String name;
        private String slug;
        private String description;
        private String shortDescription;
        private String imageUrl;
        private String bannerImageUrl;
        private List<String> includedTasks;
        private List<String> excludedTasks;
        private BigDecimal basePrice;
        private BigDecimal startingPrice;
        private BigDecimal mrp;
        private Integer estimatedMinutes;
        private Integer minDurationMinutes;
        private Integer maxDurationMinutes;
        private Integer additionalIntervalMinutes;
        private BigDecimal additionalIntervalPrice;
        private BigDecimal gstPercentage;
        private BigDecimal workerPayout;
        private BigDecimal platformCommission;
        private Boolean requireConfirmedQuote;
        private PricingModel pricingType;
        private Boolean isActive;
        private Boolean isFeatured;
        private Integer displayOrder;
        private List<String> bookingTypes;
        private Boolean instantBookingEnabled;
        private Boolean scheduledBookingEnabled;
        private Integer advanceBookingDays;
        private Integer minNoticeMinutes;
        private Integer bufferDurationMinutes;
        private String cancellationPolicy;
        private List<String> eligibleSkills;
        private GenderPreference genderPreference;
        private String equipmentRequirements;
        private Boolean requireCompletionPhoto;
        private Boolean requireStartPin;
        private Boolean allPincodesEnabled;
        private List<String> availablePincodes;
        private List<UUID> approvedWorkerIds;
        private List<WorkerEligibilitySummary> workerEligibilities;
        private Integer pricingVersion;
        private Long version;
        private Instant publishedAt;
        private UUID defaultSubServiceId;
        private Integer subServiceCount;
        private BigDecimal rating;
        private Integer totalReviews;
        private Instant createdAt;
        private Instant updatedAt;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class PagedServicesResponse {
        private List<BookableServiceAdminResponse> items;
        private int page;
        private int size;
        private long totalItems;
        private int totalPages;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class MigrationAuditResponse {
        private UUID auditId;
        private String sourceType;
        private UUID sourceId;
        private UUID canonicalServiceId;
        private UUID defaultSubServiceId;
        private String actionTaken;
        private String details;
        private Instant createdAt;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class CreateDurationRequest {
        @NotNull(message = "Minutes is required")
        @Min(value = 1, message = "Minutes must be > 0")
        private Integer minutes;

        private String label;

        @NotNull(message = "Price is required")
        @DecimalMin(value = "0.0", message = "Price must be >= 0")
        private BigDecimal price;

        private BigDecimal originalPrice;
        private Boolean isPopular;
        private Boolean isActive;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class CreatePackageRequest {
        @NotBlank(message = "Package name is required")
        private String name;

        private String description;

        @NotNull(message = "Price is required")
        @DecimalMin(value = "0.0", message = "Price must be >= 0")
        private BigDecimal price;

        private BigDecimal originalPrice;
        private Integer durationMins;
        private List<String> inclusions;
        private Boolean isActive;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class CreateFeatureRequest {
        @NotBlank(message = "Title is required")
        private String title;

        private String description;
        private String iconUrl;
        private Boolean isIncluded;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class CreateHowItWorksRequest {
        @NotNull(message = "Step number is required")
        private Integer stepNumber;

        @NotBlank(message = "Title is required")
        private String title;

        private String description;
        private String iconUrl;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class CreateInstructionRequest {
        @NotBlank(message = "Title is required")
        private String title;

        private String description;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class CreateImageRequest {
        @NotBlank(message = "Image URL is required")
        private String imageUrl;

        private String caption;
        private Boolean isBanner;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ToggleServiceStatusRequest {
        @NotNull(message = "isActive is required")
        private Boolean isActive;
    }
}

