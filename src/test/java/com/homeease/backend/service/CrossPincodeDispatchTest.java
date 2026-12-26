package com.homeease.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.BookingAssignment;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.repository.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;

class CrossPincodeDispatchTest {

    // KPHB Phase 3 customer location (500085)
    private static final double KPHB_LAT = 17.4849;
    private static final double KPHB_LNG = 78.3887;
    // Closer Kukatpally worker (~0.8 km away, workingPincodes = 500072)
    private static final double KUKATPALLY_NEAR_LAT = 17.4910;
    private static final double KUKATPALLY_NEAR_LNG = 78.3930;
    // Farther same-pincode KPHB worker (~3.5 km away, workingPincodes = 500085)
    private static final double KPHB_FAR_LAT = 17.5140;
    private static final double KPHB_FAR_LNG = 78.4000;

    @SuppressWarnings("unchecked")
    @Test
    void dispatchInstantBooking_offersCloserCrossPincodeWorkerBeforeFartherSamePincodeWorker() {
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        WorkerServiceLinkRepository linkRepo = mock(WorkerServiceLinkRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);
        BookingAssignmentRepository assignmentRepo = mock(BookingAssignmentRepository.class);
        WorkerPresenceService presence = mock(WorkerPresenceService.class);

        BookingAssignmentService svc = new BookingAssignmentService(
                workerRepo, linkRepo, bookingRepo, assignmentRepo,
                mock(ReviewRepository.class), mock(NotificationDeliveryRepository.class),
                mock(RedisTemplate.class), mock(FcmNotificationService.class),
                mock(BookingDomainEventService.class), mock(SimpMessagingTemplate.class),
                mock(BookingOtpService.class), new ObjectMapper(),
                mock(DispatchAuditLogRepository.class));
        svc.setPresenceService(presence);

        UUID serviceId = UUID.randomUUID();
        ServiceEntity service = ServiceEntity.builder().serviceId(serviceId).name("AC Repair").build();
        Worker kukatpallyWorker = Worker.builder()
                .workerId(UUID.randomUUID()).isOnline(true).isVerified(true)
                .workingPincodes("500072")
                .currentLat(KUKATPALLY_NEAR_LAT).currentLng(KUKATPALLY_NEAR_LNG)
                .lastLocationUpdatedAt(Instant.now()).build();
        Worker kphbFarWorker = Worker.builder()
                .workerId(UUID.randomUUID()).isOnline(true).isVerified(true)
                .workingPincodes("500085")
                .currentLat(KPHB_FAR_LAT).currentLng(KPHB_FAR_LNG)
                .lastLocationUpdatedAt(Instant.now()).build();

        when(workerRepo.findByIsOnlineTrueAndIsVerifiedTrue())
                .thenReturn(List.of(kphbFarWorker, kukatpallyWorker));
        when(presence.isDispatchable(any(Worker.class))).thenReturn(true);
        when(linkRepo.existsByWorkerIdAndServiceId(kukatpallyWorker.getWorkerId(), serviceId)).thenReturn(true);
        when(linkRepo.existsByWorkerIdAndServiceId(kphbFarWorker.getWorkerId(), serviceId)).thenReturn(true);
        when(assignmentRepo.findByBooking_BookingId(any())).thenReturn(List.of());
        when(bookingRepo.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(any(), anyList()))
                .thenReturn(List.of());
        when(assignmentRepo.save(any(BookingAssignment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(bookingRepo.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        Booking kphbBooking = Booking.builder()
                .bookingId(UUID.randomUUID()).service(service)
                .bookingType(BookingType.INSTANT).status(BookingStage.SEARCHING)
                .servicePincode("500085")
                .userLat(KPHB_LAT).userLng(KPHB_LNG)
                .scheduledAt(Instant.now()).build();

        svc.dispatchInstantBooking(kphbBooking, null);

        ArgumentCaptor<BookingAssignment> saved = ArgumentCaptor.forClass(BookingAssignment.class);
        org.mockito.Mockito.verify(assignmentRepo, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
        List<UUID> offeredWorkerIds = saved.getAllValues().stream()
                .map(a -> a.getWorker().getWorkerId())
                .toList();
        assertThat(offeredWorkerIds).contains(kukatpallyWorker.getWorkerId(), kphbFarWorker.getWorkerId());
        assertThat(offeredWorkerIds.get(0))
                .as("closer Kukatpally worker (500072) should be prioritized over farther KPHB worker (500085)")
                .isEqualTo(kukatpallyWorker.getWorkerId());
    }

    @Test
    void assignmentScorer_allowsCrossPincodeWorkerWhenOtherEligibilityRulesPass() {
        AssignmentWeightConfigRepository weightRepo = mock(AssignmentWeightConfigRepository.class);
        WorkerServiceLinkRepository linkRepo = mock(WorkerServiceLinkRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);

        AssignmentScorer scorer = new AssignmentScorer(weightRepo, linkRepo, bookingRepo);

        UUID serviceId = UUID.randomUUID();
        ServiceEntity service = ServiceEntity.builder().serviceId(serviceId).name("AC Repair").build();
        Worker kukatpallyWorker = Worker.builder()
                .workerId(UUID.randomUUID()).isOnline(true).isVerified(true)
                .workingPincodes("500072")
                .currentLat(KUKATPALLY_NEAR_LAT).currentLng(KUKATPALLY_NEAR_LNG)
                .lastLocationUpdatedAt(Instant.now()).build();
        Booking kphbBooking = Booking.builder()
                .bookingId(UUID.randomUUID()).service(service)
                .bookingType(BookingType.INSTANT).status(BookingStage.SEARCHING)
                .servicePincode("500085")
                .userLat(KPHB_LAT).userLng(KPHB_LNG)
                .scheduledAt(Instant.now()).build();

        when(linkRepo.existsByWorkerIdAndServiceId(kukatpallyWorker.getWorkerId(), serviceId)).thenReturn(true);
        when(bookingRepo.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(any(), anyList()))
                .thenReturn(List.of());

        String rejection = scorer.checkHardFilters(kukatpallyWorker, kphbBooking, null, 5000.0);
        assertThat(rejection).isNull();
    }
}
