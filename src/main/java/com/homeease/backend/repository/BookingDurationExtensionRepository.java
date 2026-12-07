package com.homeease.backend.repository;

import com.homeease.backend.model.entity.BookingDurationExtension;
import com.homeease.backend.model.enums.ExtensionRequestStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface BookingDurationExtensionRepository extends JpaRepository<BookingDurationExtension, UUID> {

    List<BookingDurationExtension> findByBooking_BookingIdOrderByRequestedAtDesc(UUID bookingId);

    Optional<BookingDurationExtension> findByExtensionIdAndBooking_BookingId(UUID extensionId, UUID bookingId);

    Optional<BookingDurationExtension> findFirstByBooking_BookingIdAndStatusOrderByRequestedAtDesc(
            UUID bookingId, ExtensionRequestStatus status);

    boolean existsByBooking_BookingIdAndStatus(UUID bookingId, ExtensionRequestStatus status);

    @Query("SELECT COALESCE(SUM(e.additionalMinutes), 0) FROM BookingDurationExtension e " +
           "WHERE e.booking.bookingId = :bookingId AND e.status = com.homeease.backend.model.enums.ExtensionRequestStatus.APPROVED")
    int sumApprovedMinutesForBooking(@Param("bookingId") UUID bookingId);
}
