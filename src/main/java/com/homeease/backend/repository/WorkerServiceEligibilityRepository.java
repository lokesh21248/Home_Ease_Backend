package com.homeease.backend.repository;

import com.homeease.backend.model.entity.WorkerServiceEligibility;
import com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface WorkerServiceEligibilityRepository extends JpaRepository<WorkerServiceEligibility, UUID> {

    @Query("SELECT wse FROM WorkerServiceEligibility wse JOIN FETCH wse.worker w JOIN FETCH w.user WHERE wse.service.serviceId = :serviceId ORDER BY wse.updatedAt DESC")
    List<WorkerServiceEligibility> findByServiceWithWorker(@Param("serviceId") UUID serviceId);

    List<WorkerServiceEligibility> findByService_ServiceIdOrderByUpdatedAtDesc(UUID serviceId);

    List<WorkerServiceEligibility> findByService_ServiceIdAndApprovalStatus(UUID serviceId, WorkerEligibilityApprovalStatus status);

    List<WorkerServiceEligibility> findByWorker_WorkerIdOrderByUpdatedAtDesc(UUID workerId);

    List<WorkerServiceEligibility> findByWorker_WorkerIdAndApprovalStatus(UUID workerId, WorkerEligibilityApprovalStatus status);

    Optional<WorkerServiceEligibility> findByWorker_WorkerIdAndService_ServiceId(UUID workerId, UUID serviceId);

    boolean existsByWorker_WorkerIdAndService_ServiceIdAndApprovalStatus(
            UUID workerId,
            UUID serviceId,
            WorkerEligibilityApprovalStatus approvalStatus);

    boolean existsByWorker_WorkerIdAndService_ServiceId(UUID workerId, UUID serviceId);
}
