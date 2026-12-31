package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.WorkerDto.WorkerBookingRequestResponse;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.AssignmentStatus;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus;
import com.homeease.backend.repository.*;
import com.homeease.backend.service.BookingAssignmentService.InstantAvailabilityResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Covers instant availability validation / dispatch parity, structured reason codes,
 * assignment persistence, pending-request API lookup, WebSocket alert delivery,
 * and duplicate-dispatch prevention across the 14 required dispatch scenarios.
 */
class InstantAvailabilityAndDispatchTest {

    private static final String PINCODE = "500081";
    private static final double CUST_LAT = 17.4485;
    private static final double CUST_LNG = 78.3748;

    private WorkerRepository workerRepository;
    private WorkerServiceLinkRepository linkRepository;
    private BookingRepository bookingRepository;
    private BookingAssignmentRepository assignmentRepository;
    private DispatchAuditLogRepository auditLogRepository;
    private WorkerAvailabilityRepository availabilityRepository;
    private WorkerTimeOffRepository timeOffRepository;
    private WorkerServiceEligibilityRepository eligibilityRepository;
    private ServiceRepository serviceRepository;
    private WorkerPresenceService presenceService;
    private SimpMessagingTemplate messagingTemplate;
    private FcmNotificationService fcmService;
    private BookingAssignmentService service;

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
        eligibilityRepository = mock(WorkerServiceEligibilityRepository.class);
        serviceRepository = mock(ServiceRepository.class);
        presenceService = mock(WorkerPresenceService.class);
        messagingTemplate = mock(SimpMessagingTemplate.class);
        fcmService = mock(FcmNotificationService.class);

        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        when(redis.opsForGeo()).thenReturn(mock(GeoOperations.class));

        service = new BookingAssignmentService(
                workerRepository,
                linkRepository,
                bookingRepository,
                assignmentRepository,
                mock(ReviewRepository.class),
                mock(NotificationDeliveryRepository.class),
                redis,
                fcmService,
                mock(BookingDomainEventService.class),
                messagingTemplate,
                mock(BookingOtpService.class),
                new ObjectMapper(),
                auditLogRepository
        );
        service.setAvailabilityRepository(availabilityRepository);
        service.setTimeOffRepository(timeOffRepository);
        service.setEligibilityRepository(eligibilityRepository);
        service.setServiceRepository(serviceRepository);
        service.setPresenceService(presenceService);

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

    private ServiceEntity makeService(UUID serviceId, String name) {
        ServiceEntity svc = ServiceEntity.builder().serviceId(serviceId).name(name).defaultDurationMinutes(30).build();
        when(serviceRepository.findById(serviceId)).thenReturn(Optional.of(svc));
        return svc;
    }

    private Worker makeWorker(String pincodes, double lat, double lng, boolean online, boolean verified) {
        UUID workerId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        return Worker.builder()
                .workerId(workerId)
                .user(User.builder().userId(userId).fullName("Partner " + workerId.toString().substring(0, 4))
                        .phoneNumber("+919000000002").build())
                .isOnline(online)
                .isVerified(verified)
                .currentLat(lat)
                .currentLng(lng)
                .lastLocationUpdatedAt(Instant.now())
                .workingPincodes(pincodes)
                .build();
    }

    private Booking makeInstantBooking(ServiceEntity svc, String pincode) {
        return Booking.builder()
                .bookingId(UUID.randomUUID())
                .service(svc)
                .servicePincode(pincode)
                .bookingType(BookingType.INSTANT)
                .status(BookingStage.REQUESTED)
                .userLat(CUST_LAT)
                .userLng(CUST_LNG)
                .durationMinutes(30)
                .user(User.builder().userId(UUID.randomUUID()).fullName("Customer").phoneNumber("+919000000001").build())
                .build();
    }

    // Scenario 1 & 7: Verified worker online and available for a 30-min instant booking
    @Test
    void verifiedOnlineEligibleWorkerAvailableFor30MinInstantBooking() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "Cleaning");
        Worker w = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, true);
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(linkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), serviceId)).thenReturn(true);

        InstantAvailabilityResult res = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);

        assertThat(res.available()).isTrue();
        assertThat(res.availableWorkersCount()).isEqualTo(1);
        assertThat(res.reasonCode()).isEqualTo("OK");
    }

    // Scenario 2: Online but not verified
    @Test
    void onlineUnverifiedWorkerRejectedWithClearReasonCode() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "Cleaning");
        Worker unverified = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, false);
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of());
        when(workerRepository.findByWorkingPincodesContaining(PINCODE)).thenReturn(List.of(unverified));

        InstantAvailabilityResult res = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("WORKER_NOT_APPROVED");
        assertThat(res.message()).contains("KYC-verified");
    }

    // Scenario 3: Online but ineligible for requested service
    @Test
    void onlineIneligibleServiceWorkerRejectedWithServiceNotSupported() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "AC Service & Repair");
        Worker w = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, true);
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(linkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), serviceId)).thenReturn(false);

        InstantAvailabilityResult res = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("SERVICE_NOT_SUPPORTED");
    }

    // Scenario 3b: Pending service approval surfaces SERVICE_APPROVAL_REQUIRED
    @Test
    void workerWithPendingServiceApprovalReportsServiceApprovalRequired() {
        UUID serviceId = UUID.randomUUID();
        ServiceEntity svc = makeService(serviceId, "Electrician");
        Worker w = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, true);
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(eligibilityRepository.findByWorker_WorkerIdAndService_ServiceId(w.getWorkerId(), serviceId))
                .thenReturn(Optional.of(WorkerServiceEligibility.builder()
                        .worker(w).service(svc).approvalStatus(WorkerEligibilityApprovalStatus.PENDING).build()));

        InstantAvailabilityResult res = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("SERVICE_APPROVAL_REQUIRED");
    }

    // Scenario 4: Stale GPS (both >24h same pincode and >30m without matching pincode)
    @Test
    void staleGpsRejectedAndSamePincodeUses24hParityWindow() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "Cleaning");
        Worker w = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, true);
        w.setLastLocationUpdatedAt(Instant.now().minus(2, ChronoUnit.HOURS));
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(linkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), serviceId)).thenReturn(true);

        // Same pincode: 2h-old fix is accepted (24h window parity with dispatchInstantBooking)
        InstantAvailabilityResult samePin = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);
        assertThat(samePin.available()).isTrue();

        // Older than 24h: rejected as LOCATION_STALE
        w.setLastLocationUpdatedAt(Instant.now().minus(25, ChronoUnit.HOURS));
        InstantAvailabilityResult trulyStale = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);
        assertThat(trulyStale.available()).isFalse();
        assertThat(trulyStale.reasonCode()).isEqualTo("LOCATION_STALE");
    }

    // Scenario 4b: Expired Redis heartbeat returns WORKER_HEARTBEAT_EXPIRED
    @Test
    void expiredPresenceHeartbeatReportsWorkerHeartbeatExpired() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "Cleaning");
        Worker w = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, true);
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(presenceService.isDispatchable(w)).thenReturn(false);

        InstantAvailabilityResult res = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("WORKER_HEARTBEAT_EXPIRED");
    }

    // Scenario 5: Outside matching radius (and radius expansion tier parity up to 20 km)
    @Test
    void radiusExpansionFindsWorkerAt12KmAndRejectsBeyond20Km() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "Cleaning");
        // Worker ~12 km north matching PINCODE -> found within max dispatch radius (20 km)
        Worker at12Km = makeWorker(PINCODE, CUST_LAT + 0.11, CUST_LNG, true, true);
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(at12Km));
        when(linkRepository.existsByWorkerIdAndServiceId(at12Km.getWorkerId(), serviceId)).thenReturn(true);

        InstantAvailabilityResult expanded = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);
        assertThat(expanded.available()).isTrue();
        assertThat(expanded.searchedRadiusMeters()).isGreaterThanOrEqualTo(12000.0);

        // Worker ~35 km north -> beyond all expansion tiers even with same PINCODE
        Worker at35Km = makeWorker(PINCODE, CUST_LAT + 0.32, CUST_LNG, true, true);
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(at35Km));
        when(linkRepository.existsByWorkerIdAndServiceId(at35Km.getWorkerId(), serviceId)).thenReturn(true);

        InstantAvailabilityResult outside = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);
        assertThat(outside.available()).isFalse();
        assertThat(outside.reasonCode()).isEqualTo("OUTSIDE_ALLOWED_DISTANCE");
    }

    // Scenario 6 & 8: Busy worker with active job / no available slot
    @Test
    void busyWorkerWithActiveJobIsRejectedAsWorkerAlreadyBusy() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "Cleaning");
        Worker w = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, true);
        Booking activeJob = Booking.builder()
                .bookingId(UUID.randomUUID())
                .status(BookingStage.IN_PROGRESS)
                .scheduledAt(Instant.now().minus(10, ChronoUnit.MINUTES))
                .build();
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(linkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), serviceId)).thenReturn(true);
        when(bookingRepository.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(eq(w.getWorkerId()), any()))
                .thenReturn(List.of(activeJob));

        InstantAvailabilityResult res = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("WORKER_ALREADY_BUSY");
    }

    // Scenario 7b: Parity with dispatchInstantBooking ONLINE_OVERRIDE_HOURS fallback
    @Test
    void onlineOverrideHoursAllowsExplicitlyOnlineWorkerOutsideStaticSchedule() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "Cleaning");
        Worker w = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, true);
        int todayDow = ZonedDateTime.now(ZoneId.of("Asia/Kolkata")).getDayOfWeek().getValue();
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(linkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), serviceId)).thenReturn(true);
        when(availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(w.getWorkerId(), todayDow))
                .thenReturn(Optional.of(WorkerAvailability.builder()
                        .worker(w).dayOfWeek(todayDow).isAvailable(false)
                        .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(18, 0)).build()));

        InstantAvailabilityResult res = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);

        assertThat(res.available()).isTrue();
        assertThat(res.availableWorkersCount()).isEqualTo(1);
    }

    // Scenario 9: Multiple eligible workers sorted by proximity
    @Test
    void multipleEligibleWorkersAllCountedAndClosestSelectedFirst() {
        UUID serviceId = UUID.randomUUID();
        ServiceEntity svc = makeService(serviceId, "Cleaning");
        Worker near = makeWorker(PINCODE, CUST_LAT + 0.001, CUST_LNG, true, true);
        Worker far = makeWorker(PINCODE, CUST_LAT + 0.02, CUST_LNG, true, true);
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(far, near));
        when(linkRepository.existsByWorkerIdAndServiceId(near.getWorkerId(), serviceId)).thenReturn(true);
        when(linkRepository.existsByWorkerIdAndServiceId(far.getWorkerId(), serviceId)).thenReturn(true);

        InstantAvailabilityResult avail = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);
        assertThat(avail.available()).isTrue();
        assertThat(avail.availableWorkersCount()).isEqualTo(2);

        Booking booking = makeInstantBooking(svc, PINCODE);
        service.dispatchInstantBooking(booking, null);

        ArgumentCaptor<DispatchAuditLog> auditCaptor = ArgumentCaptor.forClass(DispatchAuditLog.class);
        verify(auditLogRepository).save(auditCaptor.capture());
        assertThat(auditCaptor.getValue().getSelectedWorkerId()).isEqualTo(near.getWorkerId());
        assertThat(auditCaptor.getValue().getEligibleWorkersCount()).isEqualTo(2);
    }

    // Scenarios 10, 11, 12, 13 & 14: End-to-end customer -> dispatch -> assignment -> worker API -> WS -> no duplicate
    @Test
    void endToEndDispatchPersistsAssignmentDeliversWsReturnsPendingApiAndPreventsDuplicates() {
        UUID serviceId = UUID.randomUUID();
        ServiceEntity svc = makeService(serviceId, "Cleaning");
        Worker worker = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, true);
        UUID workerId = worker.getWorkerId();
        UUID workerUserId = worker.getUser().getUserId();

        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(worker));
        when(workerRepository.findByUser_UserId(workerUserId)).thenReturn(Optional.of(worker));
        when(linkRepository.existsByWorkerIdAndServiceId(workerId, serviceId)).thenReturn(true);

        Booking booking = makeInstantBooking(svc, PINCODE);

        // 1) Pre-booking validation passes
        InstantAvailabilityResult validation = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);
        assertThat(validation.available()).isTrue();

        // 2) Dispatch saves assignment and transitions booking to SEARCHING
        List<BookingAssignment> storedAssignments = new ArrayList<>();
        when(assignmentRepository.save(any(BookingAssignment.class))).thenAnswer(inv -> {
            BookingAssignment a = inv.getArgument(0);
            storedAssignments.add(a);
            return a;
        });

        service.dispatchInstantBooking(booking, null);

        assertThat(booking.getStatus()).isEqualTo(BookingStage.SEARCHING);
        assertThat(storedAssignments).hasSize(1);
        BookingAssignment saved = storedAssignments.get(0);
        assertThat(saved.getWorker().getWorkerId()).isEqualTo(workerId);
        assertThat(saved.getStatus()).isEqualTo(AssignmentStatus.PENDING);

        // 3) WebSocket alerts delivered to BOTH workerId and workerUserId request topics
        verify(messagingTemplate).convertAndSend(eq("/topic/worker/" + workerId + "/requests"), anyMap());
        verify(messagingTemplate).convertAndSend(eq("/topic/worker/" + workerUserId + "/requests"), anyMap());

        // 4) REST polling recovery (GET /workers/bookings/requests) returns the saved booking
        when(assignmentRepository.findByWorker_WorkerIdAndStatus(workerId, AssignmentStatus.PENDING))
                .thenReturn(storedAssignments);
        List<WorkerBookingRequestResponse> pendingForWorker = service.getPendingRequestsForWorker(workerUserId);
        assertThat(pendingForWorker).hasSize(1);
        assertThat(pendingForWorker.get(0).getBookingId()).isEqualTo(booking.getBookingId());

        // 5) Duplicate dispatch prevention: retrying dispatch never creates a second assignment
        when(assignmentRepository.findByBooking_BookingId(booking.getBookingId())).thenReturn(storedAssignments);
        when(assignmentRepository.findByBooking_BookingIdAndStatus(booking.getBookingId(), AssignmentStatus.PENDING))
                .thenReturn(storedAssignments);
        when(assignmentRepository.findByBooking_BookingIdAndWorker_WorkerId(booking.getBookingId(), workerId))
                .thenReturn(Optional.of(saved));

        service.dispatchInstantBooking(booking, null);
        assertThat(storedAssignments).hasSize(1);
    }

    // Scenario 14b: Future scheduled booking (>60m away) does not block instant work
    @Test
    void upcomingScheduledBookingBeyond60MinutesDoesNotBlockInstantBooking() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "Cleaning");
        Worker w = makeWorker(PINCODE, CUST_LAT, CUST_LNG, true, true);
        Booking futureSlot = Booking.builder()
                .bookingId(UUID.randomUUID())
                .status(BookingStage.CONFIRMED)
                .scheduledAt(Instant.now().plus(3, ChronoUnit.HOURS))
                .build();
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(w));
        when(linkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), serviceId)).thenReturn(true);
        when(bookingRepository.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(eq(w.getWorkerId()), any()))
                .thenReturn(List.of(futureSlot));

        InstantAvailabilityResult res = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);

        assertThat(res.available()).isTrue();
    }

    // Scenario 2b: Offline worker explicitly recorded as WORKER_OFFLINE
    @Test
    void offlineWorkerInPincodeReportsWorkerOffline() {
        UUID serviceId = UUID.randomUUID();
        makeService(serviceId, "Cleaning");
        Worker offline = makeWorker(PINCODE, CUST_LAT, CUST_LNG, false, true);
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of());
        when(workerRepository.findByWorkingPincodesContaining(PINCODE)).thenReturn(List.of(offline));

        InstantAvailabilityResult res = service.evaluateInstantAvailability(
                serviceId, null, CUST_LAT, CUST_LNG, PINCODE, 30);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("WORKER_OFFLINE");
    }
}
