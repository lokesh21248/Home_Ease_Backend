package com.homeease.backend.repository;

import com.homeease.backend.model.entity.Worker;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface WorkerRepository extends JpaRepository<Worker, UUID> {

    List<Worker> findByIsVerifiedTrue();

    @Query("""
        SELECT DISTINCT w FROM Worker w
        WHERE w.isVerified = true
          AND (w.blockedUntil IS NULL OR w.blockedUntil < :now)
          AND EXISTS (
              SELECT 1 FROM WorkerServiceLink wsl
              LEFT JOIN wsl.subService ss
              WHERE wsl.worker.workerId = w.workerId
                AND (ss.service.serviceId = :serviceId OR wsl.id.subServiceId = :serviceId)
          )
    """)
    List<Worker> findVerifiedActiveWorkersForService(@Param("serviceId") UUID serviceId, @Param("now") Instant now);

    Optional<Worker> findByUser_UserId(UUID userId);

    @Query("SELECT w FROM Worker w JOIN FETCH w.user WHERE w.workerId = :workerId")
    Optional<Worker> findByIdWithUser(@Param("workerId") UUID workerId);

    @Query("SELECT w FROM Worker w JOIN FETCH w.user WHERE w.user.userId = :userId")
    Optional<Worker> findByUserIdWithUser(@Param("userId") UUID userId);

    List<Worker> findByIsOnlineTrueAndIsVerifiedTrue();

    long countByIsOnlineTrue();

    @Query("SELECT w FROM Worker w JOIN FETCH w.user WHERE w.isOnline = true")
    List<Worker> findOnlineWorkersWithUser();

    @Query("SELECT w FROM Worker w WHERE w.isVerified = true AND w.isOnline = true AND w.currentLat IS NOT NULL AND w.currentLng IS NOT NULL")
    List<Worker> findActiveLocatedWorkers();

    List<Worker> findByWorkingPincodesContaining(String pincode);

    /**
     * Transaction-scoped Postgres advisory lock (released automatically on commit/rollback). Serialises concurrent
     * acceptances by the SAME worker across all API instances; used only by WorkerAcceptanceGuard. Must be called
     * inside a transaction. The cast makes the void-returning function usable as a native query result.
     */
    @Query(value = "SELECT CAST(pg_advisory_xact_lock(hashtext(:lockKey)) AS text)", nativeQuery = true)
    String lockWorkerAcceptance(@Param("lockKey") String lockKey);

    List<Worker> findByIsVerifiedFalse();

    @Query(value = """
        SELECT w.* 
        FROM workers w
        JOIN worker_services ws ON w.worker_id = ws.worker_id
        WHERE ws.sub_service_id = CAST(:targetSubServiceId AS UUID)
          AND w.is_online = true 
          AND w.is_verified = true
          AND (w.blocked_until IS NULL OR w.blocked_until < CURRENT_TIMESTAMP)
          AND w.current_lat IS NOT NULL 
          AND w.current_lng IS NOT NULL
          AND (6371000 * acos(
                least(1.0, greatest(-1.0, 
                  cos(radians(:userLat)) * cos(radians(w.current_lat)) * 
                  cos(radians(w.current_lng) - radians(:userLng)) + 
                  sin(radians(:userLat)) * sin(radians(w.current_lat))
                ))
          )) <= :radiusMeters
        ORDER BY (6371000 * acos(
            least(1.0, greatest(-1.0, 
              cos(radians(:userLat)) * cos(radians(w.current_lat)) * 
              cos(radians(w.current_lng) - radians(:userLng)) + 
              sin(radians(:userLat)) * sin(radians(w.current_lat))
            ))
        )) ASC
        LIMIT 5
        """, nativeQuery = true)
    List<Worker> findCandidateWorkersNearby(
        @Param("targetSubServiceId") String targetSubServiceId,
        @Param("userLat") Double userLat,
        @Param("userLng") Double userLng,
        @Param("radiusMeters") Double radiusMeters
    );

    @Query(value = """
        SELECT w.*
        FROM workers w
        WHERE EXISTS (
            SELECT 1 FROM worker_services ws
            LEFT JOIN sub_services ss ON ws.sub_service_id = ss.sub_service_id
            WHERE ws.worker_id = w.worker_id
              AND (
                  ss.service_id = CAST(:targetServiceId AS UUID)
                  OR ws.sub_service_id = CAST(:targetServiceId AS UUID)
              )
        )
          AND w.is_online = true
          AND w.is_verified = true
          AND (w.blocked_until IS NULL OR w.blocked_until < CURRENT_TIMESTAMP)
          AND w.current_lat IS NOT NULL
          AND w.current_lng IS NOT NULL
          AND (6371000 * acos(
                least(1.0, greatest(-1.0,
                  cos(radians(:userLat)) * cos(radians(w.current_lat)) *
                  cos(radians(w.current_lng) - radians(:userLng)) +
                  sin(radians(:userLat)) * sin(radians(w.current_lat))
                ))
          )) <= :radiusMeters
        ORDER BY (6371000 * acos(
            least(1.0, greatest(-1.0,
              cos(radians(:userLat)) * cos(radians(w.current_lat)) *
              cos(radians(w.current_lng) - radians(:userLng)) +
              sin(radians(:userLat)) * sin(radians(w.current_lat))
            ))
        )) ASC
        LIMIT 5
        """, nativeQuery = true)
    List<Worker> findCandidateWorkersNearbyByServiceId(
            @Param("targetServiceId") String targetServiceId,
            @Param("userLat") Double userLat,
            @Param("userLng") Double userLng,
            @Param("radiusMeters") Double radiusMeters
    );

    /**
     * Returns all online, verified, unblocked workers whose workingPincodes JSON array
     * contains the given pincode. Used to avoid full table scan in dispatch.
     * workingPincodes is stored as a JSON text column; the LIKE match is a fast pre-filter.
     */
    @Query(value = """
        SELECT * FROM workers w
        WHERE w.is_online = true
          AND w.is_verified = true
          AND (w.blocked_until IS NULL OR w.blocked_until < CURRENT_TIMESTAMP)
          AND w.working_pincodes IS NOT NULL
          AND CAST(w.working_pincodes AS text) LIKE CONCAT('%', :pincode, '%')
        """, nativeQuery = true)
    List<Worker> findOnlineVerifiedWorkersByPincode(@Param("pincode") String pincode);
}
