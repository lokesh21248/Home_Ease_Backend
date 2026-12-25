package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.ServiceDetailDto.ServiceDetailResponse;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.ServiceFeature;
import com.homeease.backend.repository.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ServiceDetailCanonicalScopeTest {

    @Mock private ServiceRepository serviceRepository;
    @Mock private ServiceDurationRepository durationRepository;
    @Mock private ServicePackageRepository packageRepository;
    @Mock private ServiceFeatureRepository featureRepository;
    @Mock private ServiceHowItWorksRepository howItWorksRepository;
    @Mock private ServiceInstructionRepository instructionRepository;
    @Mock private ServiceImageRepository imageRepository;
    @Mock private SubServiceRepository subServiceRepository;
    @Mock private ServiceAddonRepository addonRepository;
    @Mock private CouponRepository couponRepository;

    private ServiceDetailService createService() {
        ServiceDefaultResolutionService resolution =
                new ServiceDefaultResolutionService(serviceRepository, subServiceRepository);
        return new ServiceDetailService(
                serviceRepository,
                durationRepository,
                packageRepository,
                featureRepository,
                howItWorksRepository,
                instructionRepository,
                imageRepository,
                subServiceRepository,
                new ObjectMapper(),
                addonRepository,
                couponRepository,
                resolution,
                null
        );
    }

    @Test
    void emptyCanonicalTasksAreNotOverriddenByLegacyFeatures() {
        UUID serviceId = UUID.randomUUID();
        ServiceEntity entity = ServiceEntity.builder()
                .serviceId(serviceId)
                .name("AC Service & Repair")
                .basePrice(new BigDecimal("499.00"))
                .imageUrl("https://cdn.example.test/ac-thumb.png")
                .bannerImage("   ")
                .includedTasksJson("[]")
                .excludedTasksJson("[]")
                .isActive(true)
                .build();

        when(serviceRepository.findById(serviceId)).thenReturn(Optional.of(entity));
        when(durationRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAscMinutesAsc(serviceId))
                .thenReturn(List.of());
        when(packageRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAsc(serviceId))
                .thenReturn(List.of());
        when(featureRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId))
                .thenReturn(List.of(
                        ServiceFeature.builder().title("Stale included").isIncluded(true).displayOrder(1).build(),
                        ServiceFeature.builder().title("Stale excluded").isIncluded(false).displayOrder(2).build()
                ));
        when(howItWorksRepository.findByService_ServiceIdOrderByStepNumberAsc(serviceId))
                .thenReturn(List.of());
        when(instructionRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId))
                .thenReturn(List.of());
        when(imageRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId))
                .thenReturn(List.of());
        when(subServiceRepository.findByService_ServiceIdAndIsActiveTrue(serviceId))
                .thenReturn(List.of());
        when(addonRepository.findAllActiveForService(serviceId))
                .thenReturn(List.of());

        ServiceDetailResponse response = createService().getServiceDetail(serviceId);

        assertThat(response.getIncludedTasks()).isEmpty();
        assertThat(response.getExcludedTasks()).isEmpty();
        assertThat(response.getBannerImageUrl()).isEqualTo("https://cdn.example.test/ac-thumb.png");
        assertThat(response.getImageUrl()).isEqualTo("https://cdn.example.test/ac-thumb.png");
    }

    @Test
    void configuredCanonicalTasksAndBannerAreReturnedVerbatim() {
        UUID serviceId = UUID.randomUUID();
        ServiceEntity entity = ServiceEntity.builder()
                .serviceId(serviceId)
                .name("Deep Cleaning")
                .basePrice(new BigDecimal("1499.00"))
                .imageUrl("https://cdn.example.test/thumb.png")
                .bannerImage(" https://cdn.example.test/banner.png ")
                .includedTasksJson("[\"Floor scrubbing\",\"Kitchen degreasing\"]")
                .excludedTasksJson("[\"Exterior window glass\"]")
                .isActive(true)
                .build();

        when(serviceRepository.findById(serviceId)).thenReturn(Optional.of(entity));
        when(durationRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAscMinutesAsc(serviceId))
                .thenReturn(List.of());
        when(packageRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAsc(serviceId))
                .thenReturn(List.of());
        when(featureRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId))
                .thenReturn(List.of(
                        ServiceFeature.builder().title("Legacy feature").isIncluded(true).displayOrder(1).build()
                ));
        when(howItWorksRepository.findByService_ServiceIdOrderByStepNumberAsc(serviceId))
                .thenReturn(List.of());
        when(instructionRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId))
                .thenReturn(List.of());
        when(imageRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId))
                .thenReturn(List.of());
        when(subServiceRepository.findByService_ServiceIdAndIsActiveTrue(serviceId))
                .thenReturn(List.of());
        when(addonRepository.findAllActiveForService(serviceId))
                .thenReturn(List.of());

        ServiceDetailResponse response = createService().getServiceDetail(serviceId);

        assertThat(response.getIncludedTasks()).containsExactly("Floor scrubbing", "Kitchen degreasing");
        assertThat(response.getExcludedTasks()).containsExactly("Exterior window glass");
        assertThat(response.getBannerImageUrl()).isEqualTo("https://cdn.example.test/banner.png");
    }
}
