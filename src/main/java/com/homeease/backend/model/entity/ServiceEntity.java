package com.homeease.backend.model.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.homeease.backend.model.enums.PricingModel;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "services", indexes = {
    @Index(name = "idx_services_active", columnList = "is_active")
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

    @Version
    @Column(name = "catalog_version", nullable = false)
    private Long catalogVersion;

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

    @Column(name = "estimated_minutes", nullable = false)
    @Builder.Default
    private Integer estimatedMinutes = 60;

    @Enumerated(EnumType.STRING)
    @Column(name = "pricing_type", nullable = false, length = 30)
    @Builder.Default
    private PricingModel pricingType = PricingModel.FIXED;

    @Column(name = "cancellation_policy", columnDefinition = "TEXT")
    private String cancellationPolicy;

    @Column(name = "booking_types", length = 50)
    @Builder.Default
    private String bookingTypes = "INSTANT,SCHEDULED";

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
        if (this.basePrice == null) {
            this.basePrice = this.startingPrice != null ? this.startingPrice : BigDecimal.ZERO;
        }
        if (this.startingPrice == null) {
            this.startingPrice = this.basePrice;
        }
        if (this.estimatedMinutes == null || this.estimatedMinutes <= 0) {
            this.estimatedMinutes = 60;
        }
        if (this.pricingType == null) {
            this.pricingType = PricingModel.FIXED;
        }
        if (this.bookingTypes == null || this.bookingTypes.isBlank()) {
            this.bookingTypes = "INSTANT,SCHEDULED";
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
