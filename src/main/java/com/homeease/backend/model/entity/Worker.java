package com.homeease.backend.model.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;
import org.locationtech.jts.geom.Point;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "workers", indexes = {
    @Index(name = "idx_workers_dispatch", columnList = "is_online, is_verified, blocked_until"),
    @Index(name = "idx_workers_coords", columnList = "current_lat, current_lng"),
    @Index(name = "idx_workers_kyc_status", columnList = "kyc_status")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Worker {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "worker_id", updatable = false, nullable = false)
    private UUID workerId;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", referencedColumnName = "user_id", nullable = false, unique = true)
    private User user;

    @Column(name = "address", columnDefinition = "TEXT")
    private String address;

    @Column(name = "avatar_url", columnDefinition = "TEXT")
    private String avatarUrl;

    @Column(name = "gender", length = 10)
    private String gender;

    @Column(name = "dob")
    private java.time.LocalDate dob;

    @Column(name = "experience_years")
    @Builder.Default
    private Integer experienceYears = 1;

    @Column(name = "pan_number", length = 20)
    private String panNumber;

    @Column(name = "pan_doc_url", columnDefinition = "TEXT")
    private String panDocUrl;

    @Column(name = "aadhaar_number", length = 20)
    private String aadhaarNumber;

    @Column(name = "aadhaar_doc_url", columnDefinition = "TEXT")
    private String aadhaarDocUrl;

    @Column(name = "bank_account_no", length = 30)
    private String bankAccountNo;

    @Column(name = "bank_ifsc", length = 20)
    private String bankIfsc;

    @Column(name = "kyc_status", length = 20)
    @Builder.Default
    private String kycStatus = "NOT_UPLOADED"; // NOT_UPLOADED, PENDING, APPROVED, REJECTED

    @Column(name = "is_online", nullable = false)
    @Builder.Default
    private Boolean isOnline = false;

    @Column(name = "current_lat")
    private Double currentLat;

    @Column(name = "current_lng")
    private Double currentLng;

    @Column(name = "last_location_updated_at")
    private Instant lastLocationUpdatedAt;

    @Transient
    private Point location;

    @Transient
    @Builder.Default
    private Double rating = 4.8;

    @Column(name = "blocked_until")
    private Instant blockedUntil;

    @Column(name = "is_verified", nullable = false)
    @Builder.Default
    private Boolean isVerified = false;

    @Column(name = "working_pincodes", columnDefinition = "TEXT")
    private String workingPincodes;

    @Column(name = "preferred_language", nullable = false, length = 10)
    @Builder.Default
    private String preferredLanguage = "en";

    @Column(name = "push_notifications_enabled", nullable = false)
    @Builder.Default
    private Boolean pushNotificationsEnabled = true;

    @Column(name = "sound_alerts_enabled", nullable = false)
    @Builder.Default
    private Boolean soundAlertsEnabled = true;

    @Column(name = "sms_updates_enabled", nullable = false)
    @Builder.Default
    private Boolean smsUpdatesEnabled = true;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
}
