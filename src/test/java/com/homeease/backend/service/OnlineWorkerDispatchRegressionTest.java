package com.homeease.backend.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.WorkerDto.WorkerBookingRequestResponse;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.JobAlreadyAcceptedException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.AssignmentStatus;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.repository.*;
import com.homeease.backend.service.BookingAssignmentService.InstantAvailabilityResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Comprehensive Phase 6 Regression Suite verifying end-to-end online worker eligibility,
 * Redis GEO synchronization, structured per-worker diagnostics, and dispatch delivery:
 *
 *  1. Online and verified worker in the same pincode.
 *  2. Online worker with valid GPS (even when optional workingPincodes is empty).
 *  3. Online worker with matching service.
 *  4. Worker with stale GPS (reports LOCATION_STALE instead of misleading OUTSIDE_ALLOWED_DISTANCE).
 *  5. Worker outside dispatch radius (including same-pincode worker beyond max 20 km dispatch radius).
 *  6. Worker marked busy with active booking.
 *  7. Worker offline.
 *  8. Worker with mismatched service.
 *  9. Multiple workers competing for one booking (ranked by proximity + atomic single winner).
 * 10. Redis temporarily unavailable (graceful DB fallback + accurate presence state).
 * 11. Fraud baseline re-seeding when worker goes online at new GPS coordinates after offline travel.
 * 12. Structured [WORKER_DISPATCH_DIAG] logs emitted without leaking worker details in customer verdicts.
 */
class OnlineWorkerDispatchRegressionTest {

    private static final double BOMMARASIPET_LAT = 17.5960;
    private static final double BOMMARASIPET_LNG = 78.5670;
    private static final double MADHAPUR_LAT = 17.4485;
    private static final double MADHAPUR_LNG = 78.3748; // ~26.2 km from Bommarasipet (> 20 km max radius)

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
    private FcmNotificationService fcmService;
    private RedisTemplate<String, String> redisTemplate;
    private GeoOperations<String, String> geoOperations;
    private ValueOperations<String, String> valueOperations;
    private BookingAssignmentService assignmentService;

    private ServiceEntity electricianService;
    private UUID electricianSubServiceId;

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
        fcmService = mock(FcmNotificationService.class);
        redisTemplate = mock(RedisTemplate.class);
        geoOperations = mock(GeoOperations.class);
        valueOperations = mock(ValueOperations.class);

        when(redisTemplate.opsForGeo()).thenReturn(geoOperations);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(geoOperations.radius(anyString(), any(Circle.class))).thenReturn(new GeoResults<>(List.of()));

        assignmentService = new BookingAssignmentService(
                workerRepository,
                linkRepository,
                bookingRepository,
                assignmentRepository,
                mock(ReviewRepository.class),
                mock(NotificationDeliveryRepository.class),
                redisTemplate,
                fcmService,
                mock(BookingDomainEventService.class),
                messagingTemplate,
                mock(BookingOtpService.class),
                new ObjectMapper(),
                auditLogRepository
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

        UUID svcId = UUID.randomUUID();
        electricianSubServiceId = UUID.randomUUID();
        electricianService = ServiceEntity.builder()
                .serviceId(svcId)
                .name("Electrician")
                .defaultSubServiceId(electricianSubServiceId)
                .defaultDurationMinutes(60)
                .isActive(true)
                .build();
        when(serviceRepository.findById(svcId)).thenReturn(Optional.of(electricianService));
    }

    private Worker buildWorker(String pincodes, double lat, double lng, boolean online, boolean verified, Instant gpsUpdatedAt) {
        UUID workerId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        return Worker.builder()
                .workerId(workerId)
                .user(User.builder().userId(userId).fullName("Partner " + workerId.toString().substring(0, 6)).phoneNumber("+919800000001").build())
                .isOnline(online)
                .isVerified(verified)
                .kycStatus(verified ? "APPROVED" : "PENDING")
                .workingPincodes(pincodes)
                .currentLat(lat)
                .currentLng(lng)
                .lastLocationUpdatedAt(gpsUpdatedAt)
                .build();
    }

    private Booking buildCustomerBooking(String pincode, double lat, double lng) {
        return Booking.builder()
                .bookingId(UUID.randomUUID())
                .service(electricianService)
                .servicePincode(pincode)
                .bookingType(BookingType.INSTANT)
                .status(BookingStage.REQUESTED)
                .userLat(lat)
                .userLng(lng)
                .durationMinutes(60)
                .totalAmount(BigDecimal.valueOf(499))
                .user(User.builder().userId(UUID.randomUUID()).fullName("Customer").phoneNumber("+919900000001").build())
                .build();
    }

    @Test
    @DisplayName("1. Online and verified worker in the same pincode receives booking immediately")
    void scenario1_onlineVerifiedWorkerInSamePincodeReceivesBooking() {
        Worker worker = buildWorker("500078", BOMMARASIPET_LAT + 0.004, BOMMARASIPET_LNG + 0.003, true, true, Instant.now());
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(worker));
        when(workerRepository.findByUser_UserId(worker.getUser().getUserId())).thenReturn(Optional.of(worker));
        when(linkRepository.existsByWorkerIdAndServiceId(worker.getWorkerId(), electricianService.getServiceId())).thenReturn(true);

        InstantAvailabilityResult availability = assignmentService.evaluateInstantAvailability(
                electricianService.getServiceId(), electricianSubServiceId,
                BOMMARASIPET_LAT, BOMMARASIPET_LNG, "500078", 60);
        assertThat(availability.available()).isTrue();
        assertThat(availability.availableWorkersCount()).isEqualTo(1);

        List<BookingAssignment> savedOffers = new ArrayList<>();
        when(assignmentRepository.save(any(BookingAssignment.class))).thenAnswer(inv -> {
            BookingAssignment offer = inv.getArgument(0);
            savedOffers.add(offer);
            return offer;
        });

        Booking booking = buildCustomerBooking("500078", BOMMARASIPET_LAT, BOMMARASIPET_LNG);
        assignmentService.dispatchInstantBooking(booking, electricianSubServiceId);

        assertThat(booking.getStatus()).isEqualTo(BookingStage.SEARCHING);
        assertThat(savedOffers).hasSize(1);
        assertThat(savedOffers.get(0).getWorker().getWorkerId()).isEqualTo(worker.getWorkerId());
        verify(messagingTemplate).convertAndSend(eq("/topic/worker/" + worker.getWorkerId() + "/requests"), anyMap());
        verify(messagingTemplate).convertAndSend(eq("/topic/worker/" + worker.getUser().getUserId() + "/requests"), anyMap());

        when(assignmentRepository.findByWorker_WorkerIdAndStatus(worker.getWorkerId(), AssignmentStatus.PENDING))
                .thenReturn(savedOffers);
        List<WorkerBookingRequestResponse> pending = assignmentService.getPendingRequestsForWorker(worker.getUser().getUserId());
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).getBookingId()).isEqualTo(booking.getBookingId());
    }

    @Test
    @DisplayName("2. Online worker with valid GPS but NO configured working PIN code is strictly excluded as PINCODE_NOT_SERVICED")
    void scenario2_onlineWorkerWithMissingPincodeIsStrictlyExcluded() {
        Worker workerNoPincode = buildWorker(null, BOMMARASIPET_LAT + 0.008, BOMMARASIPET_LNG + 0.005, true, true, Instant.now());
        GeoResult<RedisGeoCommands.GeoLocation<String>> hit = new GeoResult<>(
                new RedisGeoCommands.GeoLocation<>(
                        workerNoPincode.getWorkerId().toString(),
                        new Point(workerNoPincode.getCurrentLng(), workerNoPincode.getCurrentLat())),
                new Distance(1.1));
        when(geoOperations.radius(eq("active_workers_geo"), any(Circle.class))).thenReturn(new GeoResults<>(List.of(hit)));
        when(workerRepository.findById(workerNoPincode.getWorkerId())).thenReturn(Optional.of(workerNoPincode));
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(workerNoPincode));
        when(linkRepository.existsByWorkerIdAndServiceId(workerNoPincode.getWorkerId(), electricianService.getServiceId())).thenReturn(true);

        InstantAvailabilityResult availability = assignmentService.evaluateInstantAvailability(
                electricianService.getServiceId(), null,
                BOMMARASIPET_LAT, BOMMARASIPET_LNG, "500078", 60);

        assertThat(availability.available()).isFalse();
        assertThat(availability.reasonCode()).isEqualTo("PINCODE_NOT_SERVICED");
    }

    @Test
    @DisplayName("3. Online worker with matching PIN code and service (sub-service or canonical service link) is matched")
    void scenario3_onlineWorkerWithMatchingServiceIsMatched() {
        Worker worker = buildWorker("500078", BOMMARASIPET_LAT, BOMMARASIPET_LNG, true, true, Instant.now());
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(worker));
        when(linkRepository.existsById_WorkerIdAndId_SubServiceId(worker.getWorkerId(), electricianSubServiceId)).thenReturn(true);

        Booking booking = buildCustomerBooking("500078", BOMMARASIPET_LAT, BOMMARASIPET_LNG);
        assignmentService.dispatchInstantBooking(booking, electricianSubServiceId);

        assertThat(booking.getStatus()).isEqualTo(BookingStage.SEARCHING);
        verify(assignmentRepository).save(argThat(a -> a.getWorker().getWorkerId().equals(worker.getWorkerId())));
    }

    @Test
    @DisplayName("4. Worker with stale GPS (>30m) in matching PIN reports LOCATION_STALE instead of misleading OUTSIDE_ALLOWED_DISTANCE")
    void scenario4_workerWithStaleGpsAtOldCoordinatesReportsLocationStale() {
        // Worker serves 500078, stored coordinates are old (Madhapur) and >24h stale
        Worker staleWorker = buildWorker("500078", MADHAPUR_LAT, MADHAPUR_LNG, true, true,
                Instant.now().minus(25, ChronoUnit.HOURS));
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(staleWorker));
        when(linkRepository.existsByWorkerIdAndServiceId(staleWorker.getWorkerId(), electricianService.getServiceId())).thenReturn(true);

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                electricianService.getServiceId(), electricianSubServiceId,
                BOMMARASIPET_LAT, BOMMARASIPET_LNG, "500078", 60);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("LOCATION_STALE");
    }

    @Test
    @DisplayName("5. Worker with fresh GPS outside dispatch radius (>20km) is rejected even if workingPincodes matches")
    void scenario5_workerOutsideDispatchRadiusIsRejectedWithoutBypassingRadius() {
        // Same pincode configured, but worker is physically 26.2 km away with a fresh GPS fix -> must NOT bypass radius
        Worker distantWorker = buildWorker("500078", MADHAPUR_LAT, MADHAPUR_LNG, true, true, Instant.now());
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(distantWorker));
        when(linkRepository.existsByWorkerIdAndServiceId(distantWorker.getWorkerId(), electricianService.getServiceId())).thenReturn(true);

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                electricianService.getServiceId(), electricianSubServiceId,
                BOMMARASIPET_LAT, BOMMARASIPET_LNG, "500078", 60);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("OUTSIDE_ALLOWED_DISTANCE");
    }

    @Test
    @DisplayName("6. Worker marked busy with active booking is excluded as WORKER_ALREADY_BUSY")
    void scenario6_busyWorkerExcluded() {
        Worker busyWorker = buildWorker("500078", BOMMARASIPET_LAT, BOMMARASIPET_LNG, true, true, Instant.now());
        Booking activeJob = Booking.builder()
                .bookingId(UUID.randomUUID())
                .status(BookingStage.IN_PROGRESS)
                .scheduledAt(Instant.now().minus(15, ChronoUnit.MINUTES))
                .build();

        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(busyWorker));
        when(bookingRepository.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(eq(busyWorker.getWorkerId()), anyList()))
                .thenReturn(List.of(activeJob));
        when(linkRepository.existsByWorkerIdAndServiceId(busyWorker.getWorkerId(), electricianService.getServiceId())).thenReturn(true);

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                electricianService.getServiceId(), electricianSubServiceId,
                BOMMARASIPET_LAT, BOMMARASIPET_LNG, "500078", 60);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("WORKER_ALREADY_BUSY");
    }

    @Test
    @DisplayName("7. Offline worker is excluded as WORKER_OFFLINE")
    void scenario7_offlineWorkerExcluded() {
        Worker offlineWorker = buildWorker("500078", BOMMARASIPET_LAT, BOMMARASIPET_LNG, false, true, Instant.now());
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of());
        when(workerRepository.findByWorkingPincodesContaining("500078")).thenReturn(List.of(offlineWorker));

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                electricianService.getServiceId(), electricianSubServiceId,
                BOMMARASIPET_LAT, BOMMARASIPET_LNG, "500078", 60);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("WORKER_OFFLINE");
    }

    @Test
    @DisplayName("8. Online worker with mismatched service is excluded as SERVICE_NOT_SUPPORTED")
    void scenario8_mismatchedServiceExcluded() {
        Worker plumberOnly = buildWorker("500078", BOMMARASIPET_LAT, BOMMARASIPET_LNG, true, true, Instant.now());
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(plumberOnly));
        when(linkRepository.existsById_WorkerIdAndId_SubServiceId(plumberOnly.getWorkerId(), electricianSubServiceId)).thenReturn(false);
        when(linkRepository.existsByWorkerIdAndSubServiceOrServiceId(plumberOnly.getWorkerId(), electricianSubServiceId)).thenReturn(false);
        when(linkRepository.existsByWorkerIdAndServiceId(plumberOnly.getWorkerId(), electricianService.getServiceId())).thenReturn(false);

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                electricianService.getServiceId(), electricianSubServiceId,
                BOMMARASIPET_LAT, BOMMARASIPET_LNG, "500078", 60);

        assertThat(res.available()).isFalse();
        assertThat(res.reasonCode()).isEqualTo("SERVICE_NOT_SUPPORTED");
    }

    @Test
    @DisplayName("9. Multiple eligible workers are ranked by proximity and only one can win acceptance")
    void scenario9_multipleWorkersRankedByProximityAndSingleWinnerOnAccept() {
        // Worker A is 3.2 km away ( only in Redis GEO ), Worker B is 0.4 km away ( in DB, missing from Redis GEO )
        Worker fartherInRedis = buildWorker("500078", BOMMARASIPET_LAT + 0.028, BOMMARASIPET_LNG, true, true, Instant.now());
        Worker nearerInDb = buildWorker("500078", BOMMARASIPET_LAT + 0.003, BOMMARASIPET_LNG, true, true, Instant.now());

        GeoResult<RedisGeoCommands.GeoLocation<String>> redisHit = new GeoResult<>(
                new RedisGeoCommands.GeoLocation<>(
                        fartherInRedis.getWorkerId().toString(),
                        new Point(fartherInRedis.getCurrentLng(), fartherInRedis.getCurrentLat())),
                new Distance(3.1));
        when(geoOperations.radius(eq("active_workers_geo"), any(Circle.class))).thenReturn(new GeoResults<>(List.of(redisHit)));
        when(workerRepository.findById(fartherInRedis.getWorkerId())).thenReturn(Optional.of(fartherInRedis));
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(fartherInRedis, nearerInDb));
        when(linkRepository.existsByWorkerIdAndServiceId(any(), eq(electricianService.getServiceId()))).thenReturn(true);

        List<Worker> ranked = assignmentService.findEligibleCandidateWorkers(
                electricianService.getServiceId(), electricianSubServiceId,
                BOMMARASIPET_LAT, BOMMARASIPET_LNG, 5000.0, "500078", new LinkedHashMap<>());

        assertThat(ranked).hasSize(2);
        assertThat(ranked.get(0).getWorkerId())
                .as("nearest eligible worker must be ranked first even when Redis GEO only had the farther worker")
                .isEqualTo(nearerInDb.getWorkerId());

        // First worker accepts -> wins; second worker accepts -> JobAlreadyAcceptedException
        Booking booking = buildCustomerBooking("500078", BOMMARASIPET_LAT, BOMMARASIPET_LNG);
        booking.setStatus(BookingStage.SEARCHING);
        when(bookingRepository.findByIdForUpdate(booking.getBookingId())).thenReturn(Optional.of(booking));
        when(workerRepository.findByUser_UserId(nearerInDb.getUser().getUserId())).thenReturn(Optional.of(nearerInDb));
        when(workerRepository.findByUser_UserId(fartherInRedis.getUser().getUserId())).thenReturn(Optional.of(fartherInRedis));

        Booking accepted = assignmentService.handleWorkerAcceptance(booking.getBookingId(), nearerInDb.getUser().getUserId());
        assertThat(accepted.getStatus()).isEqualTo(BookingStage.ACCEPTED);
        assertThat(accepted.getWorker().getWorkerId()).isEqualTo(nearerInDb.getWorkerId());

        assertThatThrownBy(() -> assignmentService.handleWorkerAcceptance(
                booking.getBookingId(), fartherInRedis.getUser().getUserId()))
                .isInstanceOf(JobAlreadyAcceptedException.class);
    }

    @Test
    @DisplayName("10. Redis temporarily unavailable falls back to PostgreSQL for fresh online workers")
    void scenario10_redisTemporarilyUnavailableFallsBackCleanly() {
        Worker worker = buildWorker("500078", BOMMARASIPET_LAT + 0.002, BOMMARASIPET_LNG + 0.002, true, true, Instant.now());
        when(geoOperations.radius(anyString(), any(Circle.class)))
                .thenThrow(new RedisConnectionFailureException("Redis temporarily unreachable"));
        when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(worker));
        when(linkRepository.existsByWorkerIdAndServiceId(worker.getWorkerId(), electricianService.getServiceId())).thenReturn(true);

        InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                electricianService.getServiceId(), electricianSubServiceId,
                BOMMARASIPET_LAT, BOMMARASIPET_LNG, "500078", 60);

        assertThat(res.available()).isTrue();
        assertThat(res.availableWorkersCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("11. Fraud baseline re-seeds on duty location write & WorkerService reports ONLINE_NOT_READY when DB GPS is stale")
    @SuppressWarnings("unchecked")
    void scenario11_fraudBaselineSeedsOnDutyUpdateAndStaleOnlineReportsNotReady() {
        FraudDetectionService fraud = new FraudDetectionService(
                redisTemplate, mock(ServiceSessionRepository.class), mock(AssignmentWeightConfigRepository.class));
        WorkerPresenceService nonEnforcedPresence = mock(WorkerPresenceService.class);
        when(nonEnforcedPresence.isEnforced()).thenReturn(false);
        when(nonEnforcedPresence.isAlive(any())).thenReturn(false);
        when(nonEnforcedPresence.heartbeatTtl()).thenReturn(Duration.ofSeconds(60));

        WorkerService workerService = new WorkerService(
                workerRepository, mock(UserRepository.class), mock(SubServiceRepository.class), linkRepository,
                mock(PaymentRepository.class), mock(ReviewRepository.class), redisTemplate, nonEnforcedPresence);
        workerService.setFraudDetectionService(fraud);

        Worker worker = buildWorker("500078", MADHAPUR_LAT, MADHAPUR_LNG, true, true,
                Instant.now().minus(90, ChronoUnit.MINUTES));
        UUID userId = worker.getUser().getUserId();
        when(workerRepository.findByUser_UserId(userId)).thenReturn(Optional.of(worker));
        when(workerRepository.save(any(Worker.class))).thenAnswer(inv -> inv.getArgument(0));
        when(linkRepository.findById_WorkerId(worker.getWorkerId())).thenReturn(List.of(WorkerServiceLink.builder().build()));

        // Before GPS refresh: heartbeat dead + DB fix 90m old -> must NOT report false ONLINE_READY
        Map<String, Object> before = workerService.getEligibilityStatus(userId);
        assertThat(before.get("state")).isEqualTo("ONLINE_NOT_READY");
        assertThat(before.get("readyForBookings")).isEqualTo(false);

        // Invalid (0,0) coordinates must be rejected so Postgres is never poisoned
        assertThatThrownBy(() -> workerService.updateLiveLocation(userId, 0.0, 0.0))
                .isInstanceOf(BadRequestException.class);

        // Fresh GPS update in Bommarasipet updates DB, registers Redis GEO presence, and seeds fraud baseline
        workerService.updateLiveLocation(userId, BOMMARASIPET_LAT, BOMMARASIPET_LNG);
        verify(nonEnforcedPresence).registerPresence(
                eq(worker.getWorkerId()), eq(BOMMARASIPET_LAT), eq(BOMMARASIPET_LNG), eq("500078"), eq("ALIVE"));
        verify(valueOperations).set(
                eq("worker:last_geo:" + worker.getWorkerId()),
                startsWith(BOMMARASIPET_LAT + ":" + BOMMARASIPET_LNG + ":"),
                eq(Duration.ofMinutes(10)));

        Map<String, Object> after = workerService.getEligibilityStatus(userId);
        assertThat(after.get("state")).isEqualTo("ONLINE_READY");
        assertThat(after.get("readyForBookings")).isEqualTo(true);
    }

    @Test
    @DisplayName("12. Structured [WORKER_DISPATCH_DIAG] logs emit all required fields without leaking PII in customer result")
    void scenario12_structuredDiagnosticsLoggedAndCustomerResponseSafe() {
        Logger logger = (Logger) LoggerFactory.getLogger(BookingAssignmentService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            Worker excludedWorker = buildWorker("500078", BOMMARASIPET_LAT, BOMMARASIPET_LNG, true, true, Instant.now());
            when(workerRepository.findByIsOnlineTrueAndIsVerifiedTrue()).thenReturn(List.of(excludedWorker));
            when(linkRepository.existsByWorkerIdAndServiceId(excludedWorker.getWorkerId(), electricianService.getServiceId()))
                    .thenReturn(false);

            InstantAvailabilityResult res = assignmentService.evaluateInstantAvailability(
                    electricianService.getServiceId(), electricianSubServiceId,
                    BOMMARASIPET_LAT, BOMMARASIPET_LNG, "500078", 60);

            assertThat(res.available()).isFalse();
            assertThat(res.message()).doesNotContain(excludedWorker.getWorkerId().toString());
            assertThat(res.message()).doesNotContain(excludedWorker.getUser().getPhoneNumber());

            boolean foundStructuredLog = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .anyMatch(msg -> msg.contains("[WORKER_DISPATCH_DIAG]")
                            && msg.contains("WORKER_ID=" + excludedWorker.getWorkerId())
                            && msg.contains("ONLINE=true")
                            && msg.contains("VERIFIED=true")
                            && msg.contains("AVAILABLE=true")
                            && msg.contains("SERVICE_MATCH=false")
                            && msg.contains("PINCODE_MATCH=true")
                            && msg.contains("GPS_VALID=true")
                            && msg.contains("WITHIN_RADIUS=true")
                            && msg.contains("DISPATCH_ELIGIBLE=false"));
            assertThat(foundStructuredLog).isTrue();
        } finally {
            logger.detachAppender(appender);
        }
    }
}
