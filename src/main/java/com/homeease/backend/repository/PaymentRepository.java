package com.homeease.backend.repository;

import com.homeease.backend.model.entity.Payment;
import com.homeease.backend.model.enums.TransactionState;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, UUID> {
    Optional<Payment> findByBooking_BookingId(UUID bookingId);
    Optional<Payment> findByTransactionRef(String transactionRef);
    List<Payment> findByBooking_Worker_WorkerIdAndStatus(UUID workerId, TransactionState status);
    long countByBooking_Worker_WorkerIdAndStatus(UUID workerId, TransactionState status);
}
