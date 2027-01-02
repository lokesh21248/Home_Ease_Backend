package com.homeease.backend.service;

import com.homeease.backend.dto.ServiceAreaDto.ServiceabilityResponse;
import com.homeease.backend.exception.ServiceabilityException;
import com.homeease.backend.model.entity.ServiceablePincode;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.CityRepository;
import com.homeease.backend.repository.ServiceablePincodeRepository;
import com.homeease.backend.repository.StateRepository;
import com.homeease.backend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ServiceAreaPincodeOnlyTest {

    private ServiceablePincodeRepository pincodeRepository;
    private ServiceAreaService serviceAreaService;

    @BeforeEach
    void setUp() {
        pincodeRepository = mock(ServiceablePincodeRepository.class);
        serviceAreaService = new ServiceAreaService(
                mock(StateRepository.class),
                mock(CityRepository.class),
                pincodeRepository,
                mock(UserRepository.class),
                mock(BookingRepository.class)
        );
    }

    @Test
    void activePincodeWithoutAreaCityOrStateIsServiceable() {
        ServiceablePincode pin = ServiceablePincode.builder()
                .pincodeId(UUID.randomUUID())
                .pincode("500104")
                .areaName(null)
                .city(null)
                .state(null)
                .isActive(true)
                .build();
        when(pincodeRepository.findAllByPincode("500104")).thenReturn(List.of(pin));

        ServiceabilityResponse res = serviceAreaService.checkServiceability("500104");

        assertThat(res.isServiceable()).isTrue();
        assertThat(res.getPincode()).isEqualTo("500104");
        assertThat(res.getMessage()).contains("HomeEase").doesNotContain("FirstDoor");
        assertThatCode(() -> serviceAreaService.assertServiceable("500104")).doesNotThrowAnyException();
    }

    @Test
    void pincodeWithWhitespaceIsTrimmedAndMatched() {
        ServiceablePincode pin = ServiceablePincode.builder()
                .pincodeId(UUID.randomUUID())
                .pincode("500078")
                .areaName("Bomraspet")
                .isActive(true)
                .build();
        when(pincodeRepository.findAllByPincode("500078")).thenReturn(List.of(pin));

        ServiceabilityResponse res = serviceAreaService.checkServiceability(" 500078 ");

        assertThat(res.isServiceable()).isTrue();
        assertThat(res.getPincode()).isEqualTo("500078");
    }

    @Test
    void multiLocalityPincodeIsServiceableWhenAtLeastOneRowIsActive() {
        ServiceablePincode inactive = ServiceablePincode.builder()
                .pincodeId(UUID.randomUUID())
                .pincode("500010")
                .areaName("Old Area")
                .isActive(false)
                .build();
        ServiceablePincode active = ServiceablePincode.builder()
                .pincodeId(UUID.randomUUID())
                .pincode("500010")
                .areaName("Alwal")
                .isActive(true)
                .build();
        when(pincodeRepository.findAllByPincode("500010")).thenReturn(List.of(inactive, active));

        ServiceabilityResponse res = serviceAreaService.checkServiceability("500010");

        assertThat(res.isServiceable()).isTrue();
        assertThatCode(() -> serviceAreaService.assertServiceable("500010")).doesNotThrowAnyException();
    }

    @Test
    void inactivePincodeIsRejectedWithHomeEaseCopy() {
        ServiceablePincode inactive = ServiceablePincode.builder()
                .pincodeId(UUID.randomUUID())
                .pincode("500081")
                .areaName("Madhapur")
                .isActive(false)
                .build();
        when(pincodeRepository.findAllByPincode("500081")).thenReturn(List.of(inactive));

        ServiceabilityResponse res = serviceAreaService.checkServiceability("500081");

        assertThat(res.isServiceable()).isFalse();
        assertThat(res.getMessage()).contains("HomeEase").doesNotContain("FirstDoor");
        assertThatThrownBy(() -> serviceAreaService.assertServiceable("500081"))
                .isInstanceOf(ServiceabilityException.class)
                .hasMessageContaining("HomeEase")
                .hasMessageNotContaining("FirstDoor");
    }

    @Test
    void unknownPincodeIsRejected() {
        when(pincodeRepository.findAllByPincode("500033")).thenReturn(List.of());
        when(pincodeRepository.findByPincode("500033")).thenReturn(Optional.empty());

        ServiceabilityResponse res = serviceAreaService.checkServiceability("500033");

        assertThat(res.isServiceable()).isFalse();
        assertThat(res.getMessage()).contains("HomeEase").doesNotContain("FirstDoor");
        assertThatThrownBy(() -> serviceAreaService.assertServiceable("500033"))
                .isInstanceOf(ServiceabilityException.class);
    }

    @Test
    void invalidPincodesAreRejected() {
        for (String bad : new String[]{null, "", "   ", "5000", "5000781", "50AB78"}) {
            ServiceabilityResponse res = serviceAreaService.checkServiceability(bad);
            assertThat(res.isServiceable()).isFalse();
            assertThat(res.getMessage()).contains("HomeEase").doesNotContain("FirstDoor");
            assertThatThrownBy(() -> serviceAreaService.assertServiceable(bad))
                    .isInstanceOf(ServiceabilityException.class);
        }
    }
}
