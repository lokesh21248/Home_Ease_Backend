package com.homeease.backend.repository;

import com.homeease.backend.model.entity.WorkerSupportTicket;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface WorkerSupportTicketRepository extends JpaRepository<WorkerSupportTicket, UUID> {
    List<WorkerSupportTicket> findByWorker_WorkerIdOrderByCreatedAtDesc(UUID workerId);
}
