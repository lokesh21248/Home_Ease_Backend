package com.homeease.backend.model.entity;

import com.homeease.backend.model.enums.ExtensionRequestStatus;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "booking_duration_extensions", indexes = {
        @Index(name = "idx_bde_booking_status", columnList = "booking_id, status, requested_at"),
        @Index(name = "idx_bde_worker_status", columnList = "worker_id, status, requested_at")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BookingDurationExtension {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "extension_id", updatable = false, nullable = false)
    private UUID extensionId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "booking_id", nullable = false)
    private Booking booking;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "worker_id", nullable = false)
    private Worker worker;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "customer_id", nullable = false)
    private User customer;

    @Column(name = "additional_minutes", nullable = false)
    private Integer additionalMinutes;

    @Column(name = "base_additional_amount", nullable = false, precision = 10, scale = 2)
    private BigDecimal baseAdditionalAmount;

    @Column(name = "tax_amount", nullable = false, precision = 10, scale = 2)
    @Builder.Default
    private BigDecimal taxAmount = BigDecimal.ZERO;

    @Column(name = "total_additional_amount", nullable = false, precision = 10, scale = 2)
    private BigDecimal totalAdditionalAmount;

    @Column(name = "worker_payout_delta", nullable = false, precision = 10, scale = 2)
    @Builder.Default
    private BigDecimal workerPayoutDelta = BigDecimal.ZERO;

    @Column(name = "platform_commission_delta", nullable = false, precision = 10, scale = 2)
    @Builder.Default
    private BigDecimal platformCommissionDelta = BigDecimal.ZERO;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    @Builder.Default
    private ExtensionRequestStatus status = ExtensionRequestStatus.PENDING;

    @Column(name = "reason", columnDefinition = "TEXT")
    private String reason;

    @Column(name = "rejection_reason", columnDefinition = "TEXT")
    private String rejectionReason;

    @Column(name = "previous_duration_minutes")
    private Integer previousDurationMinutes;

    @Column(name = "proposed_duration_minutes")
    private Integer proposedDurationMinutes;

    @Column(name = "previous_scheduled_end_at")
    private Instant previousScheduledEndAt;

    @Column(name = "proposed_scheduled_end_at")
    private Instant proposedScheduledEndAt;

    @CreationTimestamp
    @Column(name = "requested_at", nullable = false, updatable = false)
    private Instant requestedAt;

    @Column(name = "responded_at")
    private Instant respondedAt;

    @Column(name = "responded_by")
    private UUID respondedBy;
}
