package com.homeease.backend.repository;

import com.homeease.backend.model.entity.WorkerDateAvailability;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface WorkerDateAvailabilityRepository extends JpaRepository<WorkerDateAvailability, UUID> {

    Optional<WorkerDateAvailability> findByWorker_WorkerIdAndAvailabilityDate(UUID workerId, LocalDate availabilityDate);

    List<WorkerDateAvailability> findByWorker_WorkerIdAndAvailabilityDateBetweenOrderByAvailabilityDateAsc(
            UUID workerId, LocalDate startDate, LocalDate endDate);

    List<WorkerDateAvailability> findByWorker_WorkerIdInAndAvailabilityDate(
            Collection<UUID> workerIds, LocalDate availabilityDate);
}
