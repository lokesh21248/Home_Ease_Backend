package com.homeease.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.ServiceAreaDto.PincodePage;
import com.homeease.backend.dto.ServiceAreaDto.ServiceabilityResponse;
import com.homeease.backend.dto.SlotHoldDto.HoldRequest;
import com.homeease.backend.exception.ServiceabilityException;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.ServiceablePincode;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.repository.*;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.web.server.ResponseStatusException;

class StrictPincodeFlowTest {

    @Test
    @DisplayName("PincodeUtils validates strictly, rejects duplicates, parses JSON arrays, and never strips junk")
    void pincodeUtils_strictRules() {
        assertThat(PincodeUtils.isValidPincode("500078")).isTrue();
        assertThat(PincodeUtils.isValidPincode(" 500078 ")).isTrue();
        assertThat(PincodeUtils.isValidPincode("50007")).isFalse();
        assertThat(PincodeUtils.isValidPincode("50AB78")).isFalse();
        assertThat(PincodeUtils.isValidPincode("500 078")).isFalse();
        assertThat(PincodeUtils.isValidPincode(null)).isFalse();

        assertThat(PincodeUtils.parseWorkingPincodes("[\"500078\",\"500072\"]"))
                .containsExactly("500078", "500072");
        assertThat(PincodeUtils.parseWorkingPincodes("500078; 500072|500010"))
                .containsExactly("500078", "500072", "500010");
        assertThat(PincodeUtils.matchesWorkingPincode("500078, 500072", "500072")).isTrue();
        assertThat(PincodeUtils.matchesWorkingPincode("500078", "500085")).isFalse();
        assertThat(PincodeUtils.matchesWorkingPincode(null, "500078")).isFalse();
        assertThat(PincodeUtils.matchesWorkingPincode("", "500078")).isFalse();

        assertThat(PincodeUtils.validateWorkingPincodeList("500078,500072"))
                .containsExactly("500078", "500072");
        assertThat(PincodeUtils.formatWorkingPincodes(List.of("500078", "500072")))
                .isEqualTo("500078, 500072");
        assertThatThrownBy(() -> PincodeUtils.validateWorkingPincodeList("500078, 500078"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate");
        assertThatThrownBy(() -> PincodeUtils.validateWorkingPincodeList("500078, 50AB72"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid");
    }

    @Test
    @DisplayName("ServiceAreaService: active PIN works with null city/state/area and hides inactive locality names")
    void serviceAreaService_activePinMetadataAndCoverage() {
        ServiceablePincodeRepository pinRepo = mock(ServiceablePincodeRepository.class);
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);

        ServiceAreaService service = new ServiceAreaService(
                mock(StateRepository.class), mock(CityRepository.class), pinRepo, mock(UserRepository.class), bookingRepo);
        service.setWorkerRepository(workerRepo);

        ServiceablePincode activeBare = ServiceablePincode.builder()
                .pincodeId(UUID.randomUUID()).pincode("500104").areaName(null).isActive(true).build();
        when(pinRepo.findAllByPincode("500104")).thenReturn(List.of(activeBare));

        ServiceabilityResponse bareRes = service.checkServiceability("500104");
        assertThat(bareRes.isServiceable()).isTrue();
        assertThat(bareRes.getCity()).isNull();
        assertThat(bareRes.getState()).isNull();
        assertThat(bareRes.getMessage()).contains("HomeEase");

        ServiceablePincode activeLoc = ServiceablePincode.builder()
                .pincodeId(UUID.randomUUID()).pincode("500078").areaName("Bomraspet").isActive(true).build();
        ServiceablePincode inactiveLoc = ServiceablePincode.builder()
                .pincodeId(UUID.randomUUID()).pincode("500078").areaName("Old Inactive").isActive(false).build();
        when(pinRepo.findAllByPincode("500078")).thenReturn(List.of(activeLoc, inactiveLoc));

        ServiceabilityResponse multiRes = service.checkServiceability("500078");
        assertThat(multiRes.isServiceable()).isTrue();
        assertThat(multiRes.getLocalities()).containsExactly("Bomraspet");

        // Worker coverage counts computed per PIN in one batch
        Worker onlineMatch = Worker.builder().workerId(UUID.randomUUID()).isVerified(true).isOnline(true).workingPincodes("500078, 500072").build();
        Worker offlineMatch = Worker.builder().workerId(UUID.randomUUID()).isVerified(true).isOnline(false).workingPincodes("500078").build();
        Worker otherPin = Worker.builder().workerId(UUID.randomUUID()).isVerified(true).isOnline(true).workingPincodes("500032").build();
        when(pinRepo.searchWithoutGeo(any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(activeLoc)));
        when(workerRepo.findByIsVerifiedTrue()).thenReturn(List.of(onlineMatch, offlineMatch, otherPin));

        PincodePage page = service.searchPincodes(null, null, null, null, 0, 20);
        assertThat(page.getContent()).hasSize(1);
        assertThat(page.getContent().get(0).getWorkerCount()).isEqualTo(2);
        assertThat(page.getContent().get(0).getActiveWorkerCount()).isEqualTo(1);
        assertThat(page.getContent().get(0).getSiblingLocalityCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("WorkerService rejects inactive or duplicate working PIN codes when ServiceAreaService is wired")
    @SuppressWarnings("unchecked")
    void workerService_validatesWorkingPincodesAgainstActiveServiceAreas() {
        UUID userId = UUID.randomUUID();
        Worker worker = Worker.builder().workerId(UUID.randomUUID()).isVerified(true).build();
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        ServiceAreaService areaService = mock(ServiceAreaService.class);
        WorkerAvailabilityService availService = mock(WorkerAvailabilityService.class);

        when(workerRepo.findByUser_UserId(userId)).thenReturn(Optional.of(worker));
        when(workerRepo.save(any(Worker.class))).thenAnswer(inv -> inv.getArgument(0));
        org.mockito.Mockito.doThrow(new ServiceabilityException("Inactive"))
                .when(areaService).assertServiceable("500099");

        WorkerService ws = new WorkerService(
                workerRepo, mock(UserRepository.class), mock(SubServiceRepository.class),
                mock(WorkerServiceLinkRepository.class), mock(PaymentRepository.class),
                mock(ReviewRepository.class), mock(RedisTemplate.class), mock(WorkerPresenceService.class));
        ws.setServiceAreaService(areaService);
        ws.setWorkerAvailabilityService(availService);

        assertThatThrownBy(() -> ws.updateWorkerServices(userId, null, "500099"))
                .isInstanceOf(ServiceabilityException.class);
        assertThatThrownBy(() -> ws.updateWorkerServices(userId, null, "500078,500078"))
                .isInstanceOf(IllegalArgumentException.class);

        ws.updateWorkerServices(userId, null, "500078,500072");
        assertThat(worker.getWorkingPincodes()).isEqualTo("500078, 500072");
        verify(availService).invalidateCalendarCache();
    }

    @Test
    @DisplayName("SlotHoldService rejects hold when customer PIN has no eligible worker for that exact PIN")
    @SuppressWarnings("unchecked")
    void slotHoldService_strictlyFiltersByCustomerPincode() {
        UUID serviceId = UUID.randomUUID();
        ServiceEntity svc = ServiceEntity.builder().serviceId(serviceId).isActive(true)
                .defaultDurationMinutes(60).minNoticeMinutes(0).advanceBookingDays(14).build();
        ServiceRepository svcRepo = mock(ServiceRepository.class);
        WorkerAvailabilityService availService = mock(WorkerAvailabilityService.class);
        ServiceAreaService areaService = mock(ServiceAreaService.class);

        when(svcRepo.findById(serviceId)).thenReturn(Optional.of(svc));
        when(availService.getEffectiveBufferDurationMinutes(serviceId)).thenReturn(15);
        when(availService.findEligibleWorkersForScheduledSlot(serviceId, null, "500085")).thenReturn(List.of());

        SlotHoldService holdService = new SlotHoldService(
                mock(BookingSlotRepository.class), mock(SlotWindowCapacityRepository.class),
                mock(RedisTemplate.class), new ObjectMapper());
        holdService.setServiceRepository(svcRepo);
        holdService.setWorkerAvailabilityService(availService);
        holdService.setServiceAreaService(areaService);

        LocalDate date = LocalDate.now(WorkerAvailabilityService.IST_ZONE).plusDays(2);
        HoldRequest req = HoldRequest.builder()
                .serviceId(serviceId).date(date).slotTime("10:00 AM - 11:00 AM").pincode("500085").durationMinutes(60).build();

        assertThatThrownBy(() -> holdService.holdSlot(req))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("500085");
        verify(areaService).assertServiceable("500085");
        verify(availService).findEligibleWorkersForScheduledSlot(serviceId, null, "500085");
    }
}
