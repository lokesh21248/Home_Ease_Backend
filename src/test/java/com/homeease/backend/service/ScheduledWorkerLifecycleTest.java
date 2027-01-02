package com.homeease.backend.service;

import com.homeease.backend.dto.BookingDto.BookingResponse;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ScheduledWorkerLifecycleTest {

    @Mock private BookingRepository bookingRepository;
    @Mock private BookingSlotRepository slotRepository;
    @Mock private UserRepository userRepository;
    @Mock private BookingNotificationService notificationService;
    @Mock private BookingDomainEventService domainEventService;
    @Mock private RedisTemplate<String, String> redisTemplate;
    @Mock private WorkerAvailabilityService workerAvailabilityService;

    private BookingCancellationService cancellationService;

    private UUID bookingId;
    private UUID slotId;
    private UUID serviceId;
    private User customer;
    private User worker1User;
    private User worker2User;
    private Worker worker1;
    private Worker worker2;
    private ServiceEntity service;
    private Booking scheduledBooking;

    @BeforeEach
    void setUp() {
        cancellationService = new BookingCancellationService(
                bookingRepository,
                slotRepository,
                userRepository,
                notificationService,
                domainEventService,
                redisTemplate,
                null
        );
        ReflectionTestUtils.setField(cancellationService, "workerAvailabilityService", workerAvailabilityService);

        bookingId = UUID.randomUUID();
        slotId = UUID.randomUUID();
        serviceId = UUID.randomUUID();

        customer = User.builder().userId(UUID.randomUUID()).fullName("Customer A").phoneNumber("9876543210").role(UserRole.CUSTOMER).build();
        worker1User = User.builder().userId(UUID.randomUUID()).fullName("Worker One").phoneNumber("9000000001").role(UserRole.WORKER).build();
        worker2User = User.builder().userId(UUID.randomUUID()).fullName("Worker Two").phoneNumber("9000000002").role(UserRole.WORKER).build();
        worker1 = Worker.builder().workerId(UUID.randomUUID()).user(worker1User).isVerified(true).build();
        worker2 = Worker.builder().workerId(UUID.randomUUID()).user(worker2User).isVerified(true).build();
        service = ServiceEntity.builder().serviceId(serviceId).name("AC Cleaning").build();

        Instant start = Instant.now().plusSeconds(86400);
        scheduledBooking = Booking.builder()
                .bookingId(bookingId)
                .user(customer)
                .worker(worker1)
                .service(service)
                .slotId(slotId)
                .bookingType(BookingType.SCHEDULED)
                .status(BookingStage.CONFIRMED)
                .scheduledAt(start)
                .scheduledEndAt(start.plusSeconds(3600))
                .durationMinutes(60)
                .build();

        lenient().when(bookingRepository.findById(bookingId)).thenReturn(Optional.of(scheduledBooking));
        lenient().when(userRepository.findById(worker1User.getUserId())).thenReturn(Optional.of(worker1User));
        lenient().when(userRepository.findById(worker2User.getUserId())).thenReturn(Optional.of(worker2User));
        lenient().when(bookingRepository.saveAndFlush(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(workerAvailabilityService.getEffectiveBufferDurationMinutes(any())).thenReturn(15);
    }

    @Test
    void workerCancelScheduledRequiresMandatoryReason() {
        assertThatThrownBy(() -> cancellationService.cancelBooking(bookingId, worker1User.getUserId(), "   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reason is required");

        verify(bookingRepository, never()).saveAndFlush(any());
        verify(notificationService, never()).notifyBookingCancelled(any(), any(), any());
    }

    @Test
    void otherWorkerCannotCancelScheduledBooking() {
        assertThatThrownBy(() -> cancellationService.cancelBooking(bookingId, worker2User.getUserId(), "Emergency"))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void workerCancelReassignsToAnotherEligibleWorkerWhenAvailable() {
        BookingSlot slot = BookingSlot.builder().slotId(slotId).worker(worker1).status("CONFIRMED").build();
        when(workerAvailabilityService.findEligibleWorkersForScheduledSlot(serviceId, null))
                .thenReturn(List.of(worker1, worker2));
        when(workerAvailabilityService.isWorkerAvailableForWindow(eq(worker2.getWorkerId()), any(), any(), eq(15), eq(slotId)))
                .thenReturn(true);
        when(slotRepository.findById(slotId)).thenReturn(Optional.of(slot));
        when(slotRepository.findByBooking_BookingId(bookingId)).thenReturn(List.of(slot));

        BookingResponse resp = cancellationService.cancelBooking(bookingId, worker1User.getUserId(), "Vehicle breakdown");

        assertThat(resp.getStatus()).isEqualTo(BookingStage.CONFIRMED);
        assertThat(resp.getWorkerId()).isEqualTo(worker2.getWorkerId());
        assertThat(resp.getWorkerName()).isEqualTo("Worker Two");
        assertThat(slot.getWorker().getWorkerId()).isEqualTo(worker2.getWorkerId());
        verify(domainEventService).recordEvent(eq(scheduledBooking), eq(BookingEventType.PARTNER_REASSIGNED),
                eq(BookingStage.CONFIRMED), eq(BookingStage.CONFIRMED), eq(BookingActorType.WORKER), eq(worker1User.getUserId()));
        verify(notificationService).notifyBookingConfirmed(scheduledBooking);
        verify(notificationService, never()).notifyBookingCancelled(any(), any(), any());
    }

    @Test
    void workerCancelFallsBackToCancellationWhenNoReplacementWorkerExists() {
        BookingSlot slot = BookingSlot.builder().slotId(slotId).worker(worker1).status("CONFIRMED").build();
        when(workerAvailabilityService.findEligibleWorkersForScheduledSlot(serviceId, null))
                .thenReturn(List.of(worker1));
        when(bookingRepository.directCancelBooking(eq(bookingId), eq("Family emergency"), eq(worker1User), any()))
                .thenAnswer(inv -> {
                    scheduledBooking.setStatus(BookingStage.CANCELLED);
                    scheduledBooking.setCancellationReason("Family emergency");
                    return 1;
                });
        when(slotRepository.findById(slotId)).thenReturn(Optional.of(slot));
        when(slotRepository.findByBooking_BookingId(bookingId)).thenReturn(List.of(slot));

        BookingResponse resp = cancellationService.cancelBooking(bookingId, worker1User.getUserId(), "Family emergency");

        assertThat(resp.getStatus()).isEqualTo(BookingStage.CANCELLED);
        assertThat(slot.getStatus()).isEqualTo("CANCELLED");
        verify(notificationService).notifyBookingCancelled(eq(scheduledBooking), eq("Family emergency"), eq("Partner"));
        verify(workerAvailabilityService).invalidateCalendarCache();
    }
}
