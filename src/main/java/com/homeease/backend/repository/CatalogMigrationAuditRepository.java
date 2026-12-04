package com.homeease.backend.repository;

import com.homeease.backend.model.entity.CatalogMigrationAudit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface CatalogMigrationAuditRepository extends JpaRepository<CatalogMigrationAudit, UUID> {
    List<CatalogMigrationAudit> findByActionTakenOrderByCreatedAtDesc(String actionTaken);
    List<CatalogMigrationAudit> findAllByOrderByCreatedAtDesc();
}
