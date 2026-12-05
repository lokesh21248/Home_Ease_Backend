package com.homeease.backend.repository;

import com.homeease.backend.model.entity.ServiceAvailablePincode;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ServiceAvailablePincodeRepository extends JpaRepository<ServiceAvailablePincode, UUID> {

    List<ServiceAvailablePincode> findByService_ServiceIdOrderByPincodeAsc(UUID serviceId);

    List<ServiceAvailablePincode> findByService_ServiceIdAndIsActiveTrueOrderByPincodeAsc(UUID serviceId);

    Optional<ServiceAvailablePincode> findByService_ServiceIdAndPincode(UUID serviceId, String pincode);

    boolean existsByService_ServiceIdAndPincodeAndIsActiveTrue(UUID serviceId, String pincode);

    @Query("SELECT DISTINCT sap.service.serviceId FROM ServiceAvailablePincode sap WHERE sap.pincode = :pincode AND sap.isActive = true")
    List<UUID> findActiveServiceIdsByPincode(@Param("pincode") String pincode);

    @Modifying
    @Query("DELETE FROM ServiceAvailablePincode sap WHERE sap.service.serviceId = :serviceId")
    void deleteByServiceId(@Param("serviceId") UUID serviceId);
}
