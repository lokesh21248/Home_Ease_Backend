package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.WorkerDto.WorkerBookingRequestResponse;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.BookingAssignment;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.AssignmentStatus;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.repository.BookingAssignmentRepository;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.DispatchAuditLogRepository;
import com.homeease.backend.repository.NotificationDeliveryRepository;
import com.homeease.backend.repository.ReviewRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.repository.WorkerServiceLinkRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BookingDeliveryRegressionTest {

    private WorkerRepository workerRepository;
    private BookingRepository bookingRepository;
    private BookingAssignmentRepository assignmentRepository;
    private SimpMessagingTemplate messagingTemplate;
    private BookingAssignmentService service;

    @BeforeEach
    void setUp() {
        workerRepository = mock(WorkerRepository.class);
        bookingRepository = mock(BookingRepository.class);
        assignmentRepository = mock(BookingAssignmentRepository.class);
        messagingTemplate = mock(SimpMessagingTemplate.class);
        @SuppressWarnings("unchecked")
        RedisTemplate<String, String> redisTemplate = mock(RedisTemplate.class);

        service = new BookingAssignmentService(
                workerRepository, mock(WorkerServiceLinkRepository.class), bookingRepository, assignmentRepository,
                mock(ReviewRepository.class), mock(NotificationDeliveryRepository.class), redisTemplate,
                mock(FcmNotificationService.class), mock(BookingDomainEventService.class),
                messagingTemplate, mock(BookingOtpService.class), new ObjectMapper(),
                mock(DispatchAuditLogRepository.class));
    }

    @Test
    void getPendingRequestsForWorker_handlesNullExpiresAt_filtersExpired_dedupsBooking_andReturnsExpiresAt() {
        UUID userId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        UUID liveBookingId = UUID.randomUUID();
        UUID nullExpiryBookingId = UUID.randomUUID();
        UUID expiredBookingId = UUID.randomUUID();

        Worker worker = Worker.builder().workerId(workerId).build();
        User customer = User.builder().userId(UUID.randomUUID()).fullName("Customer").phoneNumber("+919000000001").build();
        ServiceEntity svc = ServiceEntity.builder().serviceId(UUID.randomUUID()).name("Electrician").build();

        Instant futureExpiry = Instant.now().plusSeconds(120);
        Booking liveBooking = Booking.builder().bookingId(liveBookingId).user(customer).service(svc)
                .bookingType(BookingType.INSTANT).status(BookingStage.SEARCHING).servicePincode("500081").build();
        Booking nullExpiryBooking = Booking.builder().bookingId(nullExpiryBookingId).user(customer).service(svc)
                .bookingType(BookingType.INSTANT).status(BookingStage.SEARCHING).servicePincode("500081").build();
        Booking expiredBooking = Booking.builder().bookingId(expiredBookingId).user(customer).service(svc)
                .bookingType(BookingType.INSTANT).status(BookingStage.SEARCHING).servicePincode("500081").build();

        when(workerRepository.findByUser_UserId(userId)).thenReturn(Optional.of(worker));
        when(assignmentRepository.findByWorker_WorkerIdAndStatus(workerId, AssignmentStatus.PENDING))
                .thenReturn(List.of(
                        BookingAssignment.builder().booking(liveBooking).worker(worker).status(AssignmentStatus.PENDING).expiresAt(futureExpiry).build(),
                        BookingAssignment.builder().booking(liveBooking).worker(worker).status(AssignmentStatus.PENDING).expiresAt(futureExpiry).build(),
                        BookingAssignment.builder().booking(nullExpiryBooking).worker(worker).status(AssignmentStatus.PENDING).expiresAt(null).build(),
                        BookingAssignment.builder().booking(expiredBooking).worker(worker).status(AssignmentStatus.PENDING).expiresAt(Instant.now().minusSeconds(10)).build()
                ));

        List<WorkerBookingRequestResponse> result = service.getPendingRequestsForWorker(userId);
        assertThat(result).hasSize(2);
        assertThat(result).extracting(WorkerBookingRequestResponse::getBookingId)
                .containsExactly(liveBookingId, nullExpiryBookingId);
        assertThat(result.get(0).getExpiresAt()).isEqualTo(futureExpiry);
        assertThat(result.get(1).getExpiresAt()).isNull();
    }

    @Test
    void getPendingRequestsForWorker_returnsGenuineEmptyListWhenNoAssignments() {
        UUID userId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        when(workerRepository.findByUser_UserId(userId)).thenReturn(Optional.of(Worker.builder().workerId(workerId).build()));
        when(assignmentRepository.findByWorker_WorkerIdAndStatus(workerId, AssignmentStatus.PENDING))
                .thenReturn(List.of());

        assertThat(service.getPendingRequestsForWorker(userId)).isEmpty();
    }

    @Test
    void handleWorkerRejection_fallsBackToWorkerIdWhenUserLookupEmpty() {
        UUID bookingId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        Worker worker = Worker.builder().workerId(workerId).build();
        Booking booking = Booking.builder().bookingId(bookingId).status(BookingStage.SEARCHING).bookingType(BookingType.INSTANT).build();
        BookingAssignment assignment = BookingAssignment.builder()
                .booking(booking).worker(worker).status(AssignmentStatus.PENDING)
                .expiresAt(Instant.now().plusSeconds(60)).build();

        when(bookingRepository.findByIdForUpdate(bookingId)).thenReturn(Optional.of(booking));
        when(workerRepository.findByUser_UserId(workerId)).thenReturn(Optional.empty());
        when(workerRepository.findById(workerId)).thenReturn(Optional.of(worker));
        when(assignmentRepository.findByBooking_BookingIdAndWorker_WorkerId(bookingId, workerId))
                .thenReturn(Optional.of(assignment));
        when(assignmentRepository.findByBooking_BookingIdAndStatus(bookingId, AssignmentStatus.PENDING))
                .thenReturn(List.of(BookingAssignment.builder().status(AssignmentStatus.PENDING).build()));

        service.handleWorkerRejection(bookingId, workerId, null);

        assertThat(assignment.getStatus()).isEqualTo(AssignmentStatus.REJECTED);
        verify(assignmentRepository).save(assignment);
    }

    @Test
    @SuppressWarnings("unchecked")
    void dispatchToBatch_publishesExpiresAtAndDeduplicatesIdenticalUserAndWorkerTopics() {
        UUID sharedId = UUID.randomUUID();
        UUID bookingId = UUID.randomUUID();
        User workerUser = User.builder().userId(sharedId).fullName("Partner").build();
        Worker worker = Worker.builder().workerId(sharedId).user(workerUser).build();
        Booking booking = Booking.builder()
                .bookingId(bookingId)
                .user(User.builder().userId(UUID.randomUUID()).fullName("Customer").phoneNumber("+919000000002").build())
                .service(ServiceEntity.builder().serviceId(UUID.randomUUID()).name("AC Service").build())
                .bookingType(BookingType.INSTANT)
                .status(BookingStage.REQUESTED)
                .servicePincode("500081")
                .build();

        when(assignmentRepository.findByBooking_BookingIdAndWorker_WorkerId(bookingId, sharedId))
                .thenReturn(Optional.empty());

        service.dispatchToBatch(booking, List.of(worker), 1);

        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/worker/" + sharedId + "/requests"), payloadCaptor.capture());
        verify(messagingTemplate, times(1)).convertAndSend(eq("/topic/worker/" + sharedId + "/stream"), eq(payloadCaptor.getValue()));
        assertThat(payloadCaptor.getValue()).containsKey("expiresAt");
        assertThat(payloadCaptor.getValue().get("bookingId")).isEqualTo(bookingId.toString());
    }
}
