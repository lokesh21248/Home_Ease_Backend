package com.homeease.backend.service;

import com.homeease.backend.dto.AdminServiceManagementDto.UpsertBookableServiceRequest;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.util.Optional;
import java.util.UUID;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class ServiceWizardContractTest {
    @Test
    void staleAdminVersionIsRejectedBeforeCatalogMutation() {
        ServiceRepository services = mock(ServiceRepository.class);
        UUID id = UUID.randomUUID();
        when(services.findById(id)).thenReturn(Optional.of(ServiceEntity.builder()
                .serviceId(id).catalogVersion(7L).build()));
        CatalogService catalog = new CatalogService(services, mock(SubServiceRepository.class),
                mock(ServiceAddonRepository.class), mock(WorkerServiceLinkRepository.class),
                mock(CouponRepository.class), mock(BannerRepository.class));
        assertThatThrownBy(() -> catalog.updateBookableService(id,
                UpsertBookableServiceRequest.builder().expectedVersion(6L).build()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode().value()).isEqualTo(409));
        verify(services, never()).save(any());
    }
}
