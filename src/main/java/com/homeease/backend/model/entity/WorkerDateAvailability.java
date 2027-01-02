package com.homeease.backend.model.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

@Entity
@Table(name = "worker_date_availability", uniqueConstraints = {
    @UniqueConstraint(name = "uq_worker_date_availability_worker_date", columnNames = {"worker_id", "availability_date"})
}, indexes = {
    @Index(name = "idx_worker_date_availability_date", columnList = "availability_date, is_explicitly_cleared"),
    @Index(name = "idx_worker_date_availability_worker", columnList = "worker_id, availability_date")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkerDateAvailability {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "date_availability_id", updatable = false, nullable = false)
    private UUID dateAvailabilityId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "worker_id", nullable = false)
    private Worker worker;

    @Column(name = "availability_date", nullable = false)
    private LocalDate availabilityDate;

    @Column(name = "service_id")
    private UUID serviceId;

    @Column(name = "timezone", nullable = false, length = 64)
    @Builder.Default
    private String timezone = "Asia/Kolkata";

    @Column(name = "is_explicitly_cleared", nullable = false)
    @Builder.Default
    private Boolean isExplicitlyCleared = false;

    @Column(name = "slots_json", nullable = false, columnDefinition = "TEXT")
    @Builder.Default
    private String slotsJson = "[]";

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}
