package com.homeease.backend.repository;

import com.homeease.backend.model.entity.ServiceOutboxEvent;
import com.homeease.backend.model.enums.OutboxStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
public interface ServiceOutboxEventRepository extends JpaRepository<ServiceOutboxEvent, UUID> {

    @Query("SELECT e FROM ServiceOutboxEvent e WHERE e.status = :status AND e.nextAttemptAt <= :now ORDER BY e.createdAt ASC")
    List<ServiceOutboxEvent> findDueEvents(
            @Param("status") OutboxStatus status,
            @Param("now") Instant now,
            Pageable pageable);

    List<ServiceOutboxEvent> findByServiceIdOrderByCreatedAtDesc(UUID serviceId);
}
