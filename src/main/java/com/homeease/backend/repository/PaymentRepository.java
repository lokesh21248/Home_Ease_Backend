package com.homeease.backend.repository;

import com.homeease.backend.model.entity.Payment;
import com.homeease.backend.model.enums.TransactionState;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, UUID> {
    Optional<Payment> findByBooking_BookingId(UUID bookingId);
    Optional<Payment> findByTransactionRef(String transactionRef);
    List<Payment> findByBooking_Worker_WorkerIdAndStatus(UUID workerId, TransactionState status);
    @Query("SELECT p FROM Payment p JOIN FETCH p.booking b LEFT JOIN FETCH b.service " +
           "WHERE b.worker.workerId = :workerId AND p.status = :status ORDER BY p.createdAt DESC")
    List<Payment> findByWorkerAndStatusWithDetails(@Param("workerId") UUID workerId, @Param("status") TransactionState status);
    long countByBooking_Worker_WorkerIdAndStatus(UUID workerId, TransactionState status);
    long countByStatus(TransactionState status);
    List<Payment> findAllByOrderByCreatedAtDesc();

    @Query("SELECT COALESCE(SUM(p.grossAmount), 0) FROM Payment p WHERE p.status = :status")
    BigDecimal sumGrossAmountByStatus(@Param("status") TransactionState status);

    @Query("SELECT COALESCE(SUM(p.platformCommissionAmount), 0) FROM Payment p WHERE p.status = :status")
    BigDecimal sumPlatformCommissionByStatus(@Param("status") TransactionState status);
}
