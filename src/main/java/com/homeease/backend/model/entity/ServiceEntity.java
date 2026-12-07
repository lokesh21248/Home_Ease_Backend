package com.homeease.backend.model.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.homeease.backend.model.enums.GenderPreference;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.model.enums.ServiceStatus;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "services", indexes = {
    @Index(name = "idx_services_active", columnList = "is_active"),
    @Index(name = "idx_services_status_active_order", columnList = "status, is_active, display_order, created_at")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties({"hibernateLazyInitializer", "handler"})
public class ServiceEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "service_id", updatable = false, nullable = false)
    private UUID serviceId;

    @Column(name = "service_code", unique = true, length = 40)
    private String serviceCode;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private ServiceStatus status = ServiceStatus.PUBLISHED;

    @Column(name = "name", nullable = false, length = 150)
    private String name;

    @Column(name = "slug", length = 160)
    private String slug;

    @Column(name = "subtitle")
    private String subtitle;

    @Column(name = "description", columnDefinition = "TEXT")
    private String description;

    @Column(name = "image_url", nullable = false, columnDefinition = "TEXT")
    private String imageUrl;

    @Column(name = "banner_image", columnDefinition = "TEXT")
    private String bannerImage;

    @Column(name = "rating", precision = 2, scale = 1)
    @Builder.Default
    private BigDecimal rating = new BigDecimal("4.8");

    @Column(name = "total_reviews")
    @Builder.Default
    private Integer totalReviews = 0;

    @Column(name = "starting_price", precision = 10, scale = 2)
    @Builder.Default
    private BigDecimal startingPrice = new BigDecimal("99.00");

    @Column(name = "base_price", nullable = false, precision = 10, scale = 2)
    private BigDecimal basePrice;

    @Column(name = "mrp", precision = 10, scale = 2)
    private BigDecimal mrp;

    @Column(name = "estimated_minutes", nullable = false)
    @Builder.Default
    private Integer estimatedMinutes = 60;

    @Column(name = "min_duration_minutes", nullable = false)
    @Builder.Default
    private Integer minDurationMinutes = 60;

    @Column(name = "max_duration_minutes", nullable = false)
    @Builder.Default
    private Integer maxDurationMinutes = 240;

    @Column(name = "additional_interval_minutes", nullable = false)
    @Builder.Default
    private Integer additionalIntervalMinutes = 30;

    @Column(name = "additional_interval_price", nullable = false, precision = 10, scale = 2)
    @Builder.Default
    private BigDecimal additionalIntervalPrice = BigDecimal.ZERO;

    @Column(name = "duration_unit", nullable = false, length = 16)
    @Builder.Default
    private String durationUnit = "MINUTES";

    @Column(name = "duration_interval_minutes", nullable = false)
    @Builder.Default
    private Integer durationIntervalMinutes = 30;

    @Column(name = "default_duration_minutes", nullable = false)
    @Builder.Default
    private Integer defaultDurationMinutes = 60;

    @Column(name = "hourly_price", precision = 10, scale = 2)
    private BigDecimal hourlyPrice;

    @Column(name = "allow_additional_time", nullable = false)
    @Builder.Default
    private Boolean allowAdditionalTime = true;

    @Column(name = "max_extension_minutes", nullable = false)
    @Builder.Default
    private Integer maxExtensionMinutes = 120;

    @Column(name = "gst_percentage", precision = 5, scale = 2)
    private BigDecimal gstPercentage;

    @Column(name = "worker_payout", precision = 10, scale = 2)
    private BigDecimal workerPayout;

    @Column(name = "platform_commission", precision = 10, scale = 2)
    private BigDecimal platformCommission;

    @Enumerated(EnumType.STRING)
    @Column(name = "pricing_type", nullable = false, length = 30)
    @Builder.Default
    private PricingModel pricingType = PricingModel.FIXED;

    @Column(name = "require_confirmed_quote", nullable = false)
    @Builder.Default
    private Boolean requireConfirmedQuote = false;

    @Column(name = "cancellation_policy", columnDefinition = "TEXT")
    private String cancellationPolicy;

    @Column(name = "booking_types", length = 50)
    @Builder.Default
    private String bookingTypes = "INSTANT,SCHEDULED";

    @Column(name = "instant_booking_enabled", nullable = false)
    @Builder.Default
    private Boolean instantBookingEnabled = true;

    @Column(name = "scheduled_booking_enabled", nullable = false)
    @Builder.Default
    private Boolean scheduledBookingEnabled = true;

    @Column(name = "advance_booking_days", nullable = false)
    @Builder.Default
    private Integer advanceBookingDays = 14;

    @Column(name = "min_notice_minutes", nullable = false)
    @Builder.Default
    private Integer minNoticeMinutes = 30;

    @Column(name = "buffer_duration_minutes", nullable = false)
    @Builder.Default
    private Integer bufferDurationMinutes = 15;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "eligible_skills", nullable = false, columnDefinition = "jsonb")
    @Builder.Default
    private String eligibleSkillsJson = "[]";

    @Enumerated(EnumType.STRING)
    @Column(name = "gender_preference", nullable = false, length = 20)
    @Builder.Default
    private GenderPreference genderPreference = GenderPreference.ANY;

    @Column(name = "equipment_requirements", columnDefinition = "TEXT")
    private String equipmentRequirements;

    @Column(name = "require_completion_photo", nullable = false)
    @Builder.Default
    private Boolean requireCompletionPhoto = false;

    @Column(name = "require_start_pin", nullable = false)
    @Builder.Default
    private Boolean requireStartPin = true;

    @Column(name = "all_pincodes_enabled", nullable = false)
    @Builder.Default
    private Boolean allPincodesEnabled = true;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "included_tasks", nullable = false, columnDefinition = "jsonb")
    @Builder.Default
    private String includedTasksJson = "[]";

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "excluded_tasks", nullable = false, columnDefinition = "jsonb")
    @Builder.Default
    private String excludedTasksJson = "[]";

    @Column(name = "pricing_version", nullable = false)
    @Builder.Default
    private Integer pricingVersion = 1;

    @Version
    @Column(name = "version", nullable = false)
    @Builder.Default
    private Long version = 0L;

    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "is_active", nullable = false)
    @Builder.Default
    private Boolean isActive = true;

    @Column(name = "is_featured", nullable = false)
    @Builder.Default
    private Boolean isFeatured = false;

    @Column(name = "display_order", nullable = false)
    @Builder.Default
    private Integer displayOrder = 0;

    @Column(name = "default_sub_service_id")
    private UUID defaultSubServiceId;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    public void ensureCanonicalDefaults() {
        if (this.slug == null || this.slug.isBlank()) {
            String normalized = (this.name == null ? "service" : this.name)
                    .toLowerCase(java.util.Locale.ROOT)
                    .replaceAll("[^a-z0-9]+", "-")
                    .replaceAll("(^-+|-+$)", "");
            if (normalized.isEmpty()) normalized = "service";
            String prefix = normalized.length() > 145 ? normalized.substring(0, 145) : normalized;
            this.slug = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        }
        if (this.serviceCode == null || this.serviceCode.isBlank()) {
            String prefix = (this.slug != null ? this.slug : "SVC")
                    .replaceAll("[^A-Za-z0-9]", "")
                    .toUpperCase(java.util.Locale.ROOT);
            if (prefix.isEmpty()) prefix = "SVC";
            if (prefix.length() > 8) prefix = prefix.substring(0, 8);
            this.serviceCode = "SVC-" + prefix + "-" + UUID.randomUUID().toString().substring(0, 4).toUpperCase(java.util.Locale.ROOT);
        }
        if (this.basePrice == null) {
            this.basePrice = this.startingPrice != null ? this.startingPrice : BigDecimal.ZERO;
        }
        if (this.startingPrice == null) {
            this.startingPrice = this.basePrice;
        }
        if (this.estimatedMinutes == null || this.estimatedMinutes <= 0) {
            this.estimatedMinutes = 60;
        }
        if (this.minDurationMinutes == null || this.minDurationMinutes <= 0) {
            this.minDurationMinutes = this.estimatedMinutes;
        }
        if (this.maxDurationMinutes == null || this.maxDurationMinutes < this.minDurationMinutes) {
            this.maxDurationMinutes = Math.max(this.minDurationMinutes, 240);
        }
        if (this.additionalIntervalMinutes == null || this.additionalIntervalMinutes <= 0) {
            this.additionalIntervalMinutes = 30;
        }
        if (this.additionalIntervalPrice == null) {
            this.additionalIntervalPrice = BigDecimal.ZERO;
        }
        if (this.durationUnit == null || this.durationUnit.isBlank()) {
            this.durationUnit = "MINUTES";
        }
        if (this.durationIntervalMinutes == null || this.durationIntervalMinutes < 5) {
            this.durationIntervalMinutes = Math.max(5, this.additionalIntervalMinutes);
        }
        if (this.defaultDurationMinutes == null || this.defaultDurationMinutes <= 0) {
            this.defaultDurationMinutes = this.minDurationMinutes;
        }
        if (this.allowAdditionalTime == null) {
            this.allowAdditionalTime = true;
        }
        if (this.maxExtensionMinutes == null || this.maxExtensionMinutes < 0) {
            this.maxExtensionMinutes = 120;
        }
        if (this.pricingType == null) {
            this.pricingType = PricingModel.FIXED;
        }
        if (this.pricingType == PricingModel.STARTING_FROM) {
            this.requireConfirmedQuote = true;
        } else if (this.requireConfirmedQuote == null) {
            this.requireConfirmedQuote = false;
        }
        if (this.workerPayout == null) {
            this.workerPayout = this.basePrice.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP);
        }
        if (this.platformCommission == null) {
            this.platformCommission = this.basePrice.subtract(this.workerPayout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        }
        if (this.bookingTypes == null || this.bookingTypes.isBlank()) {
            this.bookingTypes = "INSTANT,SCHEDULED";
        }
        if (this.instantBookingEnabled == null) {
            this.instantBookingEnabled = this.bookingTypes.toUpperCase(java.util.Locale.ROOT).contains("INSTANT");
        }
        if (this.scheduledBookingEnabled == null) {
            this.scheduledBookingEnabled = this.bookingTypes.toUpperCase(java.util.Locale.ROOT).contains("SCHEDULED");
        }
        if (this.advanceBookingDays == null || this.advanceBookingDays < 0) {
            this.advanceBookingDays = 14;
        }
        if (this.minNoticeMinutes == null || this.minNoticeMinutes < 0) {
            this.minNoticeMinutes = 30;
        }
        if (this.bufferDurationMinutes == null || this.bufferDurationMinutes < 0) {
            this.bufferDurationMinutes = 15;
        }
        if (this.genderPreference == null) {
            this.genderPreference = GenderPreference.ANY;
        }
        if (this.requireCompletionPhoto == null) {
            this.requireCompletionPhoto = false;
        }
        if (this.requireStartPin == null) {
            this.requireStartPin = true;
        }
        if (this.allPincodesEnabled == null) {
            this.allPincodesEnabled = true;
        }
        if (this.eligibleSkillsJson == null || this.eligibleSkillsJson.isBlank()) {
            this.eligibleSkillsJson = "[]";
        }
        if (this.includedTasksJson == null || this.includedTasksJson.isBlank()) {
            this.includedTasksJson = "[]";
        }
        if (this.excludedTasksJson == null || this.excludedTasksJson.isBlank()) {
            this.excludedTasksJson = "[]";
        }
        if (this.status == null) {
            this.status = Boolean.TRUE.equals(this.isActive) ? ServiceStatus.PUBLISHED : ServiceStatus.DRAFT;
        }
        if (this.status == ServiceStatus.PUBLISHED && this.publishedAt == null) {
            this.publishedAt = Instant.now();
        }
        if (this.pricingVersion == null || this.pricingVersion < 1) {
            this.pricingVersion = 1;
        }
        if (this.version == null) {
            this.version = 0L;
        }
        if (this.displayOrder == null) {
            this.displayOrder = 0;
        }
        if (this.isFeatured == null) {
            this.isFeatured = false;
        }
        if (this.updatedAt == null) {
            this.updatedAt = Instant.now();
        }
    }
}
