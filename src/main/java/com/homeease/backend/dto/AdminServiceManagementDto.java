package com.homeease.backend.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.homeease.backend.model.enums.PricingModel;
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

        private String slug;
        private String subtitle;

        @JsonAlias("shortDescription")
        private String shortDescription;

        private String description;

        @NotBlank(message = "Image URL is required")
        private String imageUrl;

        @JsonAlias({"bannerImageUrl", "bannerImage"})
        private String bannerImage;

        @DecimalMin(value = "0.0", message = "Rating must be >= 0")
        private BigDecimal rating;

        private Integer totalReviews;

        @DecimalMin(value = "0.0", message = "Base price must be >= 0")
        private BigDecimal basePrice;

        @DecimalMin(value = "0.0", message = "Starting price must be >= 0")
        private BigDecimal startingPrice;

        @Min(value = 1, message = "Estimated minutes must be >= 1")
        private Integer estimatedMinutes;

        private PricingModel pricingType;
        private String cancellationPolicy;
        private String bookingTypes;
        private List<String> bookingTypesList;
        private Boolean isActive;
        private Boolean isFeatured;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class UpsertBookableServiceRequest {
        private Long expectedVersion;
        @jakarta.validation.Valid
        private List<ServiceTask> tasks;
        @NotBlank(message = "Service name is required")
        private String name;

        private String slug;

        private String description;

        @JsonAlias({"shortDescription", "subtitle"})
        private String shortDescription;

        @NotBlank(message = "Service image URL is required")
        private String imageUrl;

        @JsonAlias({"bannerImageUrl", "bannerImage"})
        private String bannerImageUrl;

        @NotNull(message = "Base price is required")
        @DecimalMin(value = "0.0", message = "Base price must be >= 0")
        private BigDecimal basePrice;

        @NotNull(message = "Estimated duration in minutes is required")
        @Min(value = 1, message = "Estimated duration must be >= 1 minute")
        private Integer estimatedMinutes;

        private PricingModel pricingType;
        private List<String> bookingTypes;
        private String cancellationPolicy;
        private Boolean isActive;
        private Boolean isFeatured;
        private Integer displayOrder;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class BookableServiceAdminResponse {
        private Long version;
        private String serviceCode;
        private List<ServiceTask> tasks;
        private UUID serviceId;
        private String name;
        private String slug;
        private String description;
        private String shortDescription;
        private String imageUrl;
        private String bannerImageUrl;
        private BigDecimal basePrice;
        private BigDecimal startingPrice;
        private Integer estimatedMinutes;
        private PricingModel pricingType;
        private Boolean isActive;
        private Boolean isFeatured;
        private Integer displayOrder;
        private List<String> bookingTypes;
        private String cancellationPolicy;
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
    public static class ServiceTask {
        private UUID featureId;
        @NotBlank
        @jakarta.validation.constraints.Size(max = 150)
        private String title;
        private String description;
        private String iconUrl;
        private Boolean included;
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

