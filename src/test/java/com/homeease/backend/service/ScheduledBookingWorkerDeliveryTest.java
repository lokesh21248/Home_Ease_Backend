package com.homeease.backend.service;

import com.homeease.backend.dto.WorkerDto.WorkerScheduleSlotDto;
import com.homeease.backend.dto.WorkerDto.WorkerTodayScheduleResponse;
import com.homeease.backend.exception.TrackingApiException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.Notification;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.model.enums.NotifyStatus;
import com.homeease.backend.model.enums.PaymentMethod;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.NotificationRepository;
import com.homeease.backend.repository.ReassignmentTriggerLogRepository;
import com.homeease.backend.repository.BookingAssignmentRepository;
import com.homeease.backend.tracking.ArrivalProximityGuard;
import com.homeease.backend.tracking.LatestFixReader;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScheduledBookingWorkerDeliveryTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private Booking sampleScheduledBooking() {
        User customer = User.builder()
                .userId(UUID.randomUUID())
                .fullName("Priya Customer")
                .phoneNumber("9876543210")
                .build();
        User workerUser = User.builder()
                .userId(UUID.randomUUID())
                .fullName("Ravi Partner")
                .phoneNumber("9123456789")
                .build();
        Worker worker = Worker.builder()
                .workerId(UUID.randomUUID())
                .user(workerUser)
                .isVerified(true)
                .build();
        ServiceEntity service = ServiceEntity.builder()
                .serviceId(UUID.randomUUID())
                .name("AC Service & Repair")
                .build();
        Instant start = LocalDate.now(IST).plusDays(1).atTime(10, 0).atZone(IST).toInstant();
        return Booking.builder()
                .bookingId(UUID.randomUUID())
                .user(customer)
                .worker(worker)
                .service(service)
                .serviceNameSnapshot("AC Service & Repair")
                .bookingType(BookingType.SCHEDULED)
                .status(BookingStage.CONFIRMED)
                .pinCode("4321")
                .scheduledAt(start)
                .scheduledEndAt(start.plus(60, ChronoUnit.MINUTES))
                .durationMinutes(60)
                .confirmedDurationMinutes(60)
                .extendedDurationMinutes(0)
                .workerBufferMinutesSnapshot(15)
                .workerPayoutSnapshot(new BigDecimal("400.00"))
                .totalAmount(new BigDecimal("499.00"))
                .servicePincode("500072")
                .paymentMethod(PaymentMethod.COD)
                .recipientAddress("Kukatpally, Hyderabad")
                .build();
    }

    @Test
    @SuppressWarnings("unchecked")
    void notifyBookingConfirmed_waitsForCommit_includesScheduledFields_neverLeaksPin_andDeduplicates() {
        FcmNotificationService fcm = mock(FcmNotificationService.class);
        SimpMessagingTemplate ws = mock(SimpMessagingTemplate.class);
        BookingNotificationService svc = new BookingNotificationService(fcm, ws);
        Booking booking = sampleScheduledBooking();

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            svc.notifyBookingConfirmed(booking);
            // Nothing sent before DB commit
            verifyNoInteractions(fcm, ws);

            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }

            ArgumentCaptor<Map<String, String>> dataCap = ArgumentCaptor.forClass(Map.class);
            verify(fcm).sendPushNotification(
                    eq(booking.getWorker().getUser().getUserId()),
                    eq(booking.getWorker().getUser()),
                    eq(booking.getWorker()),
                    contains("Scheduled"),
                    contains("AC Service & Repair"),
                    dataCap.capture());
            Map<String, String> data = dataCap.getValue();
            assertThat(data.get("bookingId")).isEqualTo(booking.getBookingId().toString());
            assertThat(data.get("bookingType")).isEqualTo("SCHEDULED");
            assertThat(data.get("type")).isEqualTo("SCHEDULED_BOOKING_CONFIRMED");
            assertThat(data.get("scheduledDate")).matches("\\d{4}-\\d{2}-\\d{2}");
            assertThat(data.get("scheduledTime")).contains("10:00");
            assertThat(data).doesNotContainKey("pinCode");

            ArgumentCaptor<Map<String, Object>> wsCap = ArgumentCaptor.forClass(Map.class);
            verify(ws).convertAndSend(eq("/topic/worker/" + booking.getWorker().getWorkerId() + "/requests"), wsCap.capture());
            verify(ws).convertAndSend(eq("/topic/worker/" + booking.getWorker().getUser().getUserId() + "/requests"), any(Map.class));
            assertThat(wsCap.getValue().get("bookingId")).isEqualTo(booking.getBookingId().toString());
            assertThat(wsCap.getValue().get("bookingType")).isEqualTo("SCHEDULED");
            assertThat(wsCap.getValue().get("workerId")).isEqualTo(booking.getWorker().getWorkerId().toString());
            assertThat(wsCap.getValue().get("scheduledDate")).isEqualTo(data.get("scheduledDate"));
            assertThat(wsCap.getValue().get("scheduledTime")).isEqualTo(data.get("scheduledTime"));
            assertThat(wsCap.getValue()).doesNotContainKey("pinCode");
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.clearSynchronization();
        }

        // Duplicate invocation within dedup window does not send a second push/WS event
        svc.notifyBookingConfirmed(booking);
        verify(fcm, times(1)).sendPushNotification(eq(booking.getWorker().getUser().getUserId()), any(), any(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void notifyWorkerReassigned_notifiesNewWorkerViaFcmAndWebSocketAfterCommit() {
        FcmNotificationService fcm = mock(FcmNotificationService.class);
        SimpMessagingTemplate ws = mock(SimpMessagingTemplate.class);
        BookingNotificationService svc = new BookingNotificationService(fcm, ws);
        Booking booking = sampleScheduledBooking();
        Worker oldWorker = Worker.builder()
                .workerId(UUID.randomUUID())
                .user(User.builder().userId(UUID.randomUUID()).fullName("Old Partner").build())
                .build();

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            svc.notifyWorkerReassigned(booking, oldWorker, "Admin reassigned");
            verifyNoInteractions(fcm, ws);
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verify(fcm).sendPushNotification(eq(booking.getWorker().getUser().getUserId()), any(), any(), eq("New Job Assigned"), anyString(), anyMap());
            verify(ws).convertAndSend(eq("/topic/worker/" + booking.getWorker().getWorkerId() + "/requests"), any(Map.class));
            verify(ws).convertAndSend(eq("/topic/worker/" + booking.getWorker().getUser().getUserId() + "/requests"), any(Map.class));
            verify(ws).convertAndSend(eq("/topic/booking/" + booking.getBookingId()), any(Map.class));
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void fcmNotificationService_recordsFailedStatusAndRecipientWhenFirebaseUnavailable() {
        NotificationRepository repo = mock(NotificationRepository.class);
        when(repo.save(any(Notification.class))).thenAnswer(inv -> inv.getArgument(0));
        FcmNotificationService fcm = new FcmNotificationService(repo);
        Booking booking = sampleScheduledBooking();

        boolean delivered = fcm.sendPushNotification(
                booking.getWorker().getUser().getUserId(),
                booking.getWorker().getUser(),
                booking.getWorker(),
                "Scheduled Booking Confirmed",
                "Test body",
                Map.of("bookingId", booking.getBookingId().toString(), "bookingType", "SCHEDULED")
        );

        assertThat(delivered).isFalse();
        ArgumentCaptor<Notification> saved = ArgumentCaptor.forClass(Notification.class);
        verify(repo).save(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo(NotifyStatus.FAILED);
        assertThat(saved.getValue().getSentAt()).isNull();
        assertThat(saved.getValue().getWorker()).isEqualTo(booking.getWorker());
        assertThat(saved.getValue().getUser()).isEqualTo(booking.getWorker().getUser());
    }

    @Test
    void arrivalProximityGuard_skipsGpsCheckForScheduled_butEnforcesForInstant() {
        LatestFixReader reader = mock(LatestFixReader.class);
        when(reader.read(any())).thenReturn(Optional.empty());
        ArrivalProximityGuard guard = new ArrivalProximityGuard(reader, true, 200.0, 120L);

        Booking scheduled = sampleScheduledBooking();
        scheduled.setUserLat(17.4485);
        scheduled.setUserLng(78.3748);
        assertThatCode(() -> guard.checkManualArrival(scheduled)).doesNotThrowAnyException();

        Booking instant = sampleScheduledBooking();
        instant.setBookingType(BookingType.INSTANT);
        instant.setUserLat(17.4485);
        instant.setUserLng(78.3748);
        assertThatThrownBy(() -> guard.checkManualArrival(instant))
                .isInstanceOf(TrackingApiException.class);
    }

    @Test
    void reassignmentService_skipsScheduledBookingsAtTMinus30AndStaleGps() {
        BookingRepository bookingRepo = mock(BookingRepository.class);
        BookingAssignmentRepository assignRepo = mock(BookingAssignmentRepository.class);
        ReassignmentTriggerLogRepository logRepo = mock(ReassignmentTriggerLogRepository.class);
        BookingAssignmentService assignSvc = mock(BookingAssignmentService.class);
        BookingDomainEventService eventSvc = mock(BookingDomainEventService.class);

        Booking soonScheduled = sampleScheduledBooking();
        soonScheduled.setScheduledAt(Instant.now().plus(10, ChronoUnit.MINUTES));
        Booking travellingScheduled = sampleScheduledBooking();
        travellingScheduled.setStatus(BookingStage.ON_THE_WAY);
        travellingScheduled.getWorker().setLastLocationUpdatedAt(Instant.now().minus(60, ChronoUnit.MINUTES));

        when(bookingRepo.findByStatus(BookingStage.CONFIRMED)).thenReturn(List.of(soonScheduled));
        when(bookingRepo.findByStatus(BookingStage.ON_THE_WAY)).thenReturn(List.of(travellingScheduled));

        ReassignmentService svc = new ReassignmentService(bookingRepo, assignRepo, logRepo, assignSvc, eventSvc);
        svc.scanAndTriggerAutomatedReassignments();

        verifyNoInteractions(logRepo, assignSvc);
    }

    @Test
    void workerScheduleEndpoints_includeMetadataAndSkipNullScheduledAt() {
        BookingRepository bookingRepo = mock(BookingRepository.class);
        WorkerAvailabilityService svc = new WorkerAvailabilityService(
                null, null, null, bookingRepo, null, null);
        Booking scheduled = sampleScheduledBooking();
        Booking nullTime = sampleScheduledBooking();
        nullTime.setScheduledAt(null);
        when(bookingRepo.findByWorker_WorkerIdAndScheduledAtBetweenOrderByScheduledAtAsc(
                eq(scheduled.getWorker().getWorkerId()), any(), any()))
                .thenReturn(List.of(scheduled, nullTime));

        WorkerTodayScheduleResponse today = svc.getTodaySchedule(scheduled.getWorker().getWorkerId());
        assertThat(today.getTotalJobsToday()).isEqualTo(1);
        WorkerScheduleSlotDto slot = today.getSchedule().get(0);
        assertThat(slot.getBookingId()).isEqualTo(scheduled.getBookingId());
        assertThat(slot.getServiceId()).isEqualTo(scheduled.getService().getServiceId());
        assertThat(slot.getServicePincode()).isEqualTo("500072");
        assertThat(slot.getPaymentMethod()).isEqualTo("COD");
        assertThat(slot.getConfirmedDurationMinutes()).isEqualTo(60);
        assertThat(slot.getBookingType()).isEqualTo("SCHEDULED");

        List<WorkerScheduleSlotDto> upcoming = svc.getUpcomingSchedule(scheduled.getWorker().getWorkerId());
        assertThat(upcoming).hasSize(1);
        assertThat(upcoming.get(0).getServicePincode()).isEqualTo("500072");
    }
}
