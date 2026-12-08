package com.homeease.backend.repository;

import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.enums.ServiceStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ServiceRepository extends JpaRepository<ServiceEntity, UUID>, JpaSpecificationExecutor<ServiceEntity> {
    List<ServiceEntity> findByIsActiveTrue();
    List<ServiceEntity> findByIsActiveTrueOrderByDisplayOrderAscNameAsc();
    List<ServiceEntity> findByIsActiveTrueAndIsFeaturedTrueOrderByDisplayOrderAscNameAsc();
    List<ServiceEntity> findByIsActiveTrueAndStatusOrderByDisplayOrderAscNameAsc(ServiceStatus status);
    List<ServiceEntity> findByIsActiveTrueAndIsFeaturedTrueAndStatusOrderByDisplayOrderAscNameAsc(ServiceStatus status);
    List<ServiceEntity> findAllByOrderByDisplayOrderAscCreatedAtDesc();
    Optional<ServiceEntity> findBySlugIgnoreCase(String slug);
    boolean existsBySlugIgnoreCase(String slug);

    @Query("SELECT COUNT(s) > 0 FROM ServiceEntity s WHERE LOWER(s.slug) = LOWER(:slug) AND s.serviceId <> :serviceId")
    boolean existsBySlugIgnoreCaseAndServiceIdNot(@Param("slug") String slug, @Param("serviceId") UUID serviceId);

    Optional<ServiceEntity> findByServiceCodeIgnoreCase(String serviceCode);
    boolean existsByServiceCodeIgnoreCase(String serviceCode);

    @Query("SELECT COUNT(s) > 0 FROM ServiceEntity s WHERE LOWER(s.serviceCode) = LOWER(:serviceCode) AND s.serviceId <> :serviceId")
    boolean existsByServiceCodeIgnoreCaseAndServiceIdNot(@Param("serviceCode") String serviceCode, @Param("serviceId") UUID serviceId);

    Optional<ServiceEntity> findByDefaultSubServiceId(UUID defaultSubServiceId);

    Optional<ServiceEntity> findFirstByNameIgnoreCase(String name);

    @Query("""
        SELECT s FROM ServiceEntity s
        WHERE (:active IS NULL OR s.isActive = :active)
          AND (:featured IS NULL OR s.isFeatured = :featured)
          AND (
               CAST(:search AS string) IS NULL
               OR CAST(:search AS string) = ''
               OR LOWER(s.name) LIKE LOWER(CONCAT('%', CAST(:search AS string), '%'))
               OR LOWER(COALESCE(s.slug, '')) LIKE LOWER(CONCAT('%', CAST(:search AS string), '%'))
               OR LOWER(COALESCE(s.serviceCode, '')) LIKE LOWER(CONCAT('%', CAST(:search AS string), '%'))
               OR LOWER(COALESCE(s.description, '')) LIKE LOWER(CONCAT('%', CAST(:search AS string), '%'))
          )
        ORDER BY s.displayOrder ASC, s.createdAt DESC
        """)
    Page<ServiceEntity> searchAdminServices(
            @Param("search") String search,
            @Param("active") Boolean active,
            @Param("featured") Boolean featured,
            Pageable pageable);

    @Query("""
        SELECT s FROM ServiceEntity s
        WHERE (:active IS NULL OR s.isActive = :active)
          AND (:featured IS NULL OR s.isFeatured = :featured)
          AND (:status IS NULL OR s.status = :status)
          AND (
               CAST(:search AS string) IS NULL
               OR CAST(:search AS string) = ''
               OR LOWER(s.name) LIKE LOWER(CONCAT('%', CAST(:search AS string), '%'))
               OR LOWER(COALESCE(s.slug, '')) LIKE LOWER(CONCAT('%', CAST(:search AS string), '%'))
               OR LOWER(COALESCE(s.serviceCode, '')) LIKE LOWER(CONCAT('%', CAST(:search AS string), '%'))
               OR LOWER(COALESCE(s.description, '')) LIKE LOWER(CONCAT('%', CAST(:search AS string), '%'))
          )
        ORDER BY s.displayOrder ASC, s.createdAt DESC
        """)
    Page<ServiceEntity> searchAdminServicesWithStatus(
            @Param("search") String search,
            @Param("active") Boolean active,
            @Param("featured") Boolean featured,
            @Param("status") ServiceStatus status,
            Pageable pageable);
}
