package com.homeease.backend.repository;

import com.homeease.backend.model.entity.WorkerDateAvailabilitySlot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface WorkerDateAvailabilitySlotRepository extends JpaRepository<WorkerDateAvailabilitySlot, UUID> {

    List<WorkerDateAvailabilitySlot> findByWorker_WorkerIdAndSlotDateOrderByStartTimeAsc(UUID workerId, LocalDate slotDate);

    List<WorkerDateAvailabilitySlot> findByWorker_WorkerIdAndSlotDateBetweenOrderBySlotDateAscStartTimeAsc(
            UUID workerId, LocalDate startDate, LocalDate endDate);

    @Query("SELECT wds FROM WorkerDateAvailabilitySlot wds " +
           "WHERE wds.worker.workerId IN :workerIds " +
           "AND wds.slotDate BETWEEN :startDate AND :endDate " +
           "ORDER BY wds.slotDate ASC, wds.startTime ASC")
    List<WorkerDateAvailabilitySlot> findForWorkersInDateRange(
            @Param("workerIds") Collection<UUID> workerIds,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    @Modifying
    @Query("DELETE FROM WorkerDateAvailabilitySlot wds " +
           "WHERE wds.worker.workerId = :workerId AND wds.slotDate = :slotDate")
    void deleteByWorkerIdAndSlotDate(
            @Param("workerId") UUID workerId,
            @Param("slotDate") LocalDate slotDate);
}
