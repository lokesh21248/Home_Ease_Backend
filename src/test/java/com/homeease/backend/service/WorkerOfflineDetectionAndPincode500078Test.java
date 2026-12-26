package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.WorkerDto.WorkerBookingRequestResponse;
import com.homeease.backend.exception.TrackingApiException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.AssignmentStatus;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.repository.*;
import com.homeease.backend.service.BookingAssignmentService.InstantAvailabilityResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Regression tests for the pincode 500078 "Partners Offline" / "Outside Working Hours"
 * root causes:
 *  1) RADIUS_EXPANSION_TIERS must not keep tier-1 OUTSIDE_RADIUS when a wider tier reaches the worker.
 *  2) ONLINE_OVERRIDE_HOURS pass 2 must merge fallbackReasons instead of returning stale OUTSIDE_WORKING_HOURS.
 *  3) An unrelated WORKER_OFFLINE in pincode 500078 must not mask online workers' real rejection reasons.
 *  4) Redis presence write failure when going online (with enforcement on) must fail cleanly instead of faking online.
 *  5) Full customer-to-worker instant booking flow in pincode 500078.
 */
class WorkerOfflineDetectionAndPincode500078Test {

    private static final String PIN_500078 = "500078";
    private static final double WORKER_LAT = 17.4485;
    private static final double WORKER_LNG = 78.3748;
    // ~5.9 km north of WORKER_LAT/LNG (outside 5 km tier 1, inside 10 km tier 2)
    private static final double CUST_FAR_LAT = 17.5000;
    private static final double CUST_FAR_LNG = 78.3900;

    private WorkerRepository workerRepository;
    private WorkerServiceLinkRepository linkRepository;
    private BookingRepository bookingRepository;
    private BookingAssignmentRepository assignmentRepository;
    private DispatchAuditLogRepository auditLogRepository;
    private WorkerAvailabilityRepository availabilityRepository;
    private WorkerTimeOffRepository timeOffRepository;
    private ServiceRepository serviceRepository;
    private WorkerPresenceService presenceService;
    private SimpMessagingTemplate messagingTemplate;
    private BookingAssignmentService assignmentService;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        workerRepository = mock(WorkerRepository.class);
        linkRepository = mock(WorkerServiceLinkRepository.class);
        bookingRepository = mock(BookingRepository.class);
        assignmentRepository = mock(BookingAssignmentRepository.class);
        auditLogRepository = mock(DispatchAuditLogRepository.class);
        availabilityRepository = mock(WorkerAvailabilityRepository.class);
        timeOffRepository = mock(WorkerTimeOffRepository.class);
        serviceRepository = mock(ServiceRepository.class);
        presenceService = mock(WorkerPresenceService.class);
        messagingTemplate = mock(SimpMessagingTemplate.class);

        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        when(redis.opsForGeo()).thenReturn(mock(GeoOperations.class));

        assignmentService = new BookingAssignmentService(
                workerRepository, linkRepository, bookingRepository, assignmentRepository,
                mock(ReviewRepository.class), mock(NotificationDeliveryRepository.class),
                redis, mock(FcmNotificationService.class), mock(BookingDomainEventService.class),
                messagingTemplate, mock(BookingOtpService.class), new ObjectMapper(), auditLogRepository
        );
        assignmentService.setAvailabilityRepository(availabilityRepository);
        assignmentService.setTimeOffRepository(timeOffRepository);
        assignmentService.setServiceRepository(serviceRepository);
        assignmentService.setPresenceService(presenceService);

        when(presenceService.isDispatchable(any(Worker.class))).thenReturn(true);
        when(assignmentRepository.findByBooking_BookingId(any())).thenReturn(List.of());
        when(assignmentRepository.findByBooking_BookingIdAndStatus(any(), any())).thenReturn(List.of());
        when(assignmentRepository.findByBooking_BookingIdAndWorker_WorkerId(any(), any())).thenReturn(Optional.empty());
        when(bookingRepository.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(any(), any())).thenReturn(List.of());
        when(assignmentRepository.findByWorker_WorkerIdAndStatus(any(), any())).thenReturn(List.of());
        when(timeOffRepository.findByWorkerAndDate(any(), any())).thenReturn(List.of());
        when(availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(any(), anyInt())).thenReturn(Optional.empty());
        when(workerRepository.findByWorkingPincodesContaining(anyString())).thenReturn(List.of());
        when(workerRepository.findVerifiedActiveWorkersForService(any(), any())).thenReturn(List.of());
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));
        when(assignmentRepository.save(any(BookingAssignment.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private ServiceEntity acService() {
        UUID id = UUID.randomUUID();
        ServiceEntity svc = ServiceEntity.builder().serviceId(id).name("AC Service & Repair").defaultDurationMinutes(60).build();
        when(serviceRepository.findById(id)).thenReturn(Optional.of(svc));
        return svc;
    }

    private Worker worker(String pincodes, double lat, double lng, boolean online, boolean verified) {
        UUID wId = UUID.randomUUID();
        UUID uId = UUID.randomUUID();
        return Worker.builder()
                .workerId(wId)
                .user(User.builder().userId(uId).fullName("AC Partner").phoneNumber("+919000000002").build())
                .isOnline(online)
                .isVerified(verified)
                .currentLat(lat)
                .currentLng(lng)
                .lastLocationUpdatedAt(Instant.now())
                .workingPincodes(pincodes)
                .build();
    }

    @Test
    void tier1OutsideRadiusDoesNotBlockOnlineOverrideOrMaskRealReasonAtTier2() {
        ServiceEntity ac = acService();
        // Online worker at ~5.9 km from customer, outside static schedule hours, with no explicit pincode restriction
        Worker w = worker(null, WORKER_LAT, WORKER_LNG, true, true);
        Worker unrelatedOffline = worker(PIN_500078, WORKER_LAT, WORKER_LNG, false, true);
        int dow = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).getDayOfWeek().getValue();

        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(workerRepository.findByWorkingPincodesContaining(PIN_500078)).thenReturn(List.of(unrelatedOffline));
        when(linkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), ac.getServiceId())).thenReturn(true);
        when(availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(w.getWorkerId(), dow))
                .thenReturn(Optional.of(WorkerAvailability.builder()
                        .worker(w).dayOfWeek(dow).isAvailable(false)
                        .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0)).build()));

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                ac.getServiceId(), null, CUST_FAR_LAT, CUST_FAR_LNG, PIN_500078, 60);

        assertThat(res.available()).isTrue();
        assertThat(res.availableWorkersCount()).isEqualTo(1);
    }

    @Test
    void onlineOverridePass2MergesRealBlockerInsteadOfStaleOutsideWorkingHours() {
        ServiceEntity ac = acService();
        // Online worker in 500078 is outside static working hours AND lacks AC service eligibility
        Worker w = worker(PIN_500078, WORKER_LAT, WORKER_LNG, true, true);
        int dow = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).getDayOfWeek().getValue();

        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(linkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), ac.getServiceId())).thenReturn(false);
        when(availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(w.getWorkerId(), dow))
                .thenReturn(Optional.of(WorkerAvailability.builder()
                        .worker(w).dayOfWeek(dow).isAvailable(false)
                        .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0)).build()));

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                ac.getServiceId(), null, WORKER_LAT, WORKER_LNG, PIN_500078, 60);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("SERVICE_NOT_SUPPORTED");
        assertThat(res.rejectionReasons()).containsEntry(w.getWorkerId().toString(), "SERVICE_NOT_SUPPORTED");
    }

    @Test
    void unrelatedOfflineWorkerIn500078DoesNotMaskOnlineWorkersRealBlocker() {
        ServiceEntity ac = acService();
        Worker onlineExpiredHeartbeat = worker(PIN_500078, WORKER_LAT, WORKER_LNG, true, true);
        Worker offlineWorker = worker(PIN_500078, WORKER_LAT, WORKER_LNG, false, true);

        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(onlineExpiredHeartbeat));
        when(workerRepository.findByWorkingPincodesContaining(PIN_500078))
                .thenReturn(List.of(offlineWorker, onlineExpiredHeartbeat));
        when(presenceService.isDispatchable(onlineExpiredHeartbeat)).thenReturn(false);

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                ac.getServiceId(), null, WORKER_LAT, WORKER_LNG, PIN_500078, 60);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("WORKER_HEARTBEAT_EXPIRED");
        assertThat(BookingAssignmentService.toInternalDiagnosticCode(res.reasonCode()))
                .isEqualTo("REDIS_PRESENCE_MISSING");
    }

    @Test
    void internalDiagnosticCodesMatchRequiredVocabulary() {
        assertThat(BookingAssignmentService.toInternalDiagnosticCode("HEARTBEAT_EXPIRED")).isEqualTo("REDIS_PRESENCE_MISSING");
        assertThat(BookingAssignmentService.toInternalDiagnosticCode("PINCODE_NOT_SERVICED")).isEqualTo("PINCODE_MISMATCH");
        assertThat(BookingAssignmentService.toInternalDiagnosticCode("SERVICE_NOT_SUPPORTED")).isEqualTo("SERVICE_NOT_ELIGIBLE");
        assertThat(BookingAssignmentService.toInternalDiagnosticCode("WORKER_NOT_APPROVED")).isEqualTo("WORKER_NOT_VERIFIED");
        assertThat(BookingAssignmentService.toInternalDiagnosticCode("OUTSIDE_RADIUS")).isEqualTo("OUTSIDE_SERVICE_RADIUS");
        assertThat(BookingAssignmentService.toInternalDiagnosticCode("WORKER_BUSY")).isEqualTo("WORKER_BUSY");
        assertThat(BookingAssignmentService.toInternalDiagnosticCode("NO_WORKER_IN_PINCODE")).isEqualTo("NO_AVAILABLE_SLOT");
    }

    @Test
    void toggleOnlineThrowsWhenRedisPresenceFailsUnderEnforcement() {
        WorkerRepository wRepo = mock(WorkerRepository.class);
        WorkerServiceLinkRepository lRepo = mock(WorkerServiceLinkRepository.class);
        WorkerPresenceService pSvc = mock(WorkerPresenceService.class);
        when(pSvc.isEnforced()).thenReturn(true);
        doThrow(new RuntimeException("Redis connection refused"))
                .when(pSvc).registerPresence(any(), anyDouble(), anyDouble(), any(), any());

        @SuppressWarnings("unchecked")
        WorkerService workerService = new WorkerService(
                wRepo, mock(UserRepository.class), mock(SubServiceRepository.class), lRepo,
                mock(PaymentRepository.class), mock(ReviewRepository.class), mock(RedisTemplate.class), pSvc);

        Worker w = worker(PIN_500078, WORKER_LAT, WORKER_LNG, false, true);
        UUID userId = w.getUser().getUserId();
        when(wRepo.findByUser_UserId(userId)).thenReturn(Optional.of(w));
        when(wRepo.save(any(Worker.class))).thenAnswer(inv -> inv.getArgument(0));
        when(lRepo.findById_WorkerId(w.getWorkerId())).thenReturn(List.of(WorkerServiceLink.builder().build()));

        assertThatThrownBy(() -> workerService.toggleOnlineStatus(userId, true, WORKER_LAT, WORKER_LNG))
                .isInstanceOfSatisfying(TrackingApiException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE));
    }

    @Test
    void fullCustomerToWorkerFlowInPincode500078DispatchesAndDelivers() {
        ServiceEntity ac = acService();
        Worker onlineWorker = worker(PIN_500078, WORKER_LAT, WORKER_LNG, true, true);
        UUID workerId = onlineWorker.getWorkerId();
        UUID workerUserId = onlineWorker.getUser().getUserId();

        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(onlineWorker));
        when(workerRepository.findByUser_UserId(workerUserId)).thenReturn(Optional.of(onlineWorker));
        when(linkRepository.existsByWorkerIdAndServiceId(workerId, ac.getServiceId())).thenReturn(true);

        InstantAvailabilityResult check = assignmentService.evaluateInstantAvailability(
                ac.getServiceId(), null, WORKER_LAT, WORKER_LNG, PIN_500078, 60);
        assertThat(check.available()).isTrue();

        List<BookingAssignment> persisted = new ArrayList<>();
        when(assignmentRepository.save(any(BookingAssignment.class))).thenAnswer(inv -> {
            BookingAssignment a = inv.getArgument(0);
            persisted.add(a);
            return a;
        });

        Booking booking = Booking.builder()
                .bookingId(UUID.randomUUID())
                .service(ac)
                .servicePincode(PIN_500078)
                .bookingType(BookingType.INSTANT)
                .status(BookingStage.REQUESTED)
                .userLat(WORKER_LAT)
                .userLng(WORKER_LNG)
                .durationMinutes(60)
                .user(User.builder().userId(UUID.randomUUID()).fullName("Customer").phoneNumber("+919000000001").build())
                .build();

        assignmentService.dispatchInstantBooking(booking, null);

        assertThat(booking.getStatus()).isEqualTo(BookingStage.SEARCHING);
        assertThat(persisted).hasSize(1);
        assertThat(persisted.get(0).getWorker().getWorkerId()).isEqualTo(workerId);
        assertThat(persisted.get(0).getStatus()).isEqualTo(AssignmentStatus.PENDING);

        verify(messagingTemplate).convertAndSend(eq("/topic/worker/" + workerId + "/requests"), anyMap());
        verify(messagingTemplate).convertAndSend(eq("/topic/worker/" + workerUserId + "/requests"), anyMap());

        when(assignmentRepository.findByWorker_WorkerIdAndStatus(workerId, AssignmentStatus.PENDING))
                .thenReturn(persisted);
        List<WorkerBookingRequestResponse> pending = assignmentService.getPendingRequestsForWorker(workerUserId);
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).getBookingId()).isEqualTo(booking.getBookingId());
    }

    @Test
    void staleLocationIn500078Beyond24HoursReportsLocationStaleOverOfflineWorker() {
        ServiceEntity ac = acService();
        Worker stale = worker(PIN_500078, WORKER_LAT, WORKER_LNG, true, true);
        stale.setLastLocationUpdatedAt(Instant.now().minus(26, ChronoUnit.HOURS));
        Worker offline = worker(PIN_500078, WORKER_LAT, WORKER_LNG, false, true);

        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(stale));
        when(workerRepository.findByWorkingPincodesContaining(PIN_500078)).thenReturn(List.of(offline, stale));
        when(linkRepository.existsByWorkerIdAndServiceId(stale.getWorkerId(), ac.getServiceId())).thenReturn(true);

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                ac.getServiceId(), null, WORKER_LAT, WORKER_LNG, PIN_500078, 60);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("LOCATION_STALE");
    }
}
