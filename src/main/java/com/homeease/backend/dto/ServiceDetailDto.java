package com.homeease.backend.dto;

import com.homeease.backend.model.enums.GenderPreference;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.model.enums.ServiceStatus;
import lombok.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public class ServiceDetailDto {

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class ServiceDetailResponse {
        private UUID serviceId;
        private String serviceCode;
        private ServiceStatus status;
        private String serviceName;
        private String slug;
        private String subtitle;
        private String shortDescription;
        private String description;
        private String imageUrl;
        private String bannerImage;
        private String bannerImageUrl;
        private BigDecimal rating;
        private Integer totalReviews;
        private BigDecimal basePrice;
        private BigDecimal startingPrice;
        private BigDecimal mrp;
        private Integer estimatedMinutes;
        private Integer minDurationMinutes;
        private Integer maxDurationMinutes;
        private Integer additionalIntervalMinutes;
        private BigDecimal additionalIntervalPrice;
        private String durationUnit;
        private Integer durationIntervalMinutes;
        private Integer defaultDurationMinutes;
        private BigDecimal hourlyPrice;
        private Boolean allowAdditionalTime;
        private Integer maxExtensionMinutes;
        private Integer workerBufferMinutes;
        private BigDecimal gstPercentage;
        private BigDecimal workerPayout;
        private BigDecimal platformCommission;
        private Boolean requireConfirmedQuote;
        private PricingModel pricingType;
        private Boolean isActive;
        private Boolean isFeatured;
        private Integer displayOrder;
        private UUID defaultSubServiceId;
        private List<String> bookingTypes;
        private Boolean instantBookingEnabled;
        private Boolean scheduledBookingEnabled;
        private Integer advanceBookingDays;
        private Integer minNoticeMinutes;
        private Integer bufferDurationMinutes;
        private String cancellationPolicy;
        private List<String> includedTasks;
        private List<String> excludedTasks;
        private List<String> eligibleSkills;
        private GenderPreference genderPreference;
        private String equipmentRequirements;
        private Boolean requireCompletionPhoto;
        private Boolean requireStartPin;
        private Boolean allPincodesEnabled;
        private List<String> availablePincodes;
        private Integer pricingVersion;
        private ServiceAvailabilityDto serviceAvailability;
        private List<DurationDto> durations;
        private List<DurationDto> durationOptions;
        private List<PackageDto> packages;
        private List<FeatureDto> features;
        private List<HowItWorksDto> howItWorks;
        private List<InstructionDto> instructions;
        private List<ImageDto> galleryImages;
        private List<CatalogDto.AddonResponse> addons;
        private List<SubServiceResponseItem> subServices;
        private Instant createdAt;
        private Instant updatedAt;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class ResolvedServiceResponse {
        private UUID serviceId;
        private String serviceCode;
        private String name;
        private String slug;
        private UUID defaultSubServiceId;
        private BigDecimal basePrice;
        private Integer estimatedMinutes;
        private Integer minDurationMinutes;
        private Integer maxDurationMinutes;
        private PricingModel pricingType;
        private Integer pricingVersion;
        private List<String> bookingTypes;
        private Boolean isActive;
        private String imageUrl;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class ServiceQuoteRequest {
        private Integer quantity;
        private UUID durationId;
        private Integer requestedDurationMinutes;
        private UUID packageId;
        private UUID subServiceId;
        private List<BookingDto.AddonRequestItem> addons;
        private String couponCode;
        private String pincode;
        private Integer expectedPricingVersion;
        private Boolean quoteConfirmed;
        private BigDecimal confirmedQuoteAmount;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class ServiceQuoteResponse {
        private UUID serviceId;
        private String serviceName;
        private UUID defaultSubServiceId;
        private Integer pricingVersion;
        private PricingModel pricingType;
        private Integer quantity;
        private BigDecimal unitPrice;
        private BigDecimal mrp;
        private BigDecimal baseSubtotal;
        private Integer additionalDurationMinutes;
        private BigDecimal additionalDurationCharge;
        private BigDecimal addonTotal;
        private BigDecimal discountAmount;
        private BigDecimal platformFee;
        private BigDecimal gstPercentage;
        private BigDecimal taxAmount;
        private BigDecimal workerPayout;
        private BigDecimal platformCommission;
        private BigDecimal totalPayable;
        private Integer estimatedMinutes;
        private Boolean requireConfirmedQuote;
        private Boolean quoteConfirmed;
        private BigDecimal confirmedQuoteAmount;
        private Boolean priceChanged;
        private Instant quotedAt;
        private Boolean couponApplied;
        private String couponCode;
        private String couponMessage;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class ServiceAvailabilityDto {
        private Boolean isAvailableNow;
        private String nextAvailableSlot;
        private Integer instantEtaMinutes;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class DurationDto {
        private UUID durationId;
        private Integer minutes;
        private String label;
        private BigDecimal price;
        private BigDecimal originalPrice;
        private BigDecimal workerPayout;
        private Boolean isDefault;
        private String pricingMode;
        private Boolean isPopular;
        private Boolean active;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class PackageDto {
        private UUID packageId;
        private String name;
        private String description;
        private BigDecimal price;
        private BigDecimal originalPrice;
        private Integer durationMins;
        private List<String> inclusions;
        private Boolean active;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class FeatureDto {
        private UUID featureId;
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
    public static class HowItWorksDto {
        private UUID stepId;
        private Integer stepNumber;
        private String title;
        private String description;
        private String iconUrl;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class InstructionDto {
        private UUID instructionId;
        private String title;
        private String description;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class ImageDto {
        private UUID imageId;
        private String imageUrl;
        private String caption;
        private Boolean isBanner;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class SubServiceResponseItem {
        private UUID subServiceId;
        private String name;
        private String pricingType;
        private BigDecimal basePrice;
        private String unitLabel;
        private Integer estimatedMins;
        private String imageUrl;
        private Boolean isActive;
    }
}

