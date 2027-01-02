package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.controller.BookingController;
import com.homeease.backend.dto.BookingDto.*;
import com.homeease.backend.dto.SlotHoldDto.*;
import com.homeease.backend.exception.RoutingException;
import com.homeease.backend.exception.TrackingApiException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import com.homeease.backend.routing.BookingRouteContextLoader;
import com.homeease.backend.routing.BookingRouteService;
import com.homeease.backend.routing.GoogleRoutesClient;
import com.homeease.backend.routing.RouteContext;
import com.homeease.backend.routing.RouteRefreshReason;
import com.homeease.backend.security.VerifiedCaller;
import com.homeease.backend.tracking.DeviceStatusStore;
import com.homeease.backend.tracking.LatestFixReader;
import com.homeease.backend.tracking.LatestFixReader.LatestFix;
import com.homeease.backend.tracking.TrackingBookingLoader;
import com.homeease.backend.tracking.TrackingBookingLoader.BookingFacts;
import com.homeease.backend.tracking.TrackingSnapshotService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ScheduledBookingEndToEndTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Mock BookingRepository bookingRepository;
    @Mock UserRepository userRepository;
    @Mock ServiceRepository serviceRepository;
    @Mock SubServiceRepository subServiceRepository;
    @Mock ServiceAddonRepository addonRepository;
    @Mock BookingServiceItemRepository bookingServiceItemRepository;
    @Mock BookingAddonItemRepository bookingAddonItemRepository;
    @Mock CouponRepository couponRepository;
    @Mock BookingSlotRepository slotRepository;
    @Mock SlotWindowCapacityRepository capacityRepository;
    @Mock WorkerRepository workerRepository;
    @Mock WorkerServiceLinkRepository workerServiceLinkRepository;
    @Mock WorkerAvailabilityRepository availabilityRepository;
    @Mock WorkerTimeOffRepository timeOffRepository;
    @Mock ServiceAreaService serviceAreaService;
    @Mock BookingNotificationService notificationService;
    @Mock BookingDomainEventService domainEventService;
    @Mock RedisTemplate<String, String> redisTemplate;
    @Mock ValueOperations<String, String> valueOps;
    @Mock UserAddressService userAddressService;
    @Mock SimpMessagingTemplate messagingTemplate;
    @Mock WorkerService workerService;
    @Mock BookingOtpService otpService;
    @Mock BookingLocationHistoryRepository historyRepository;
    @Mock DeviceStatusStore deviceStatusStore;
    @Mock LatestFixReader fixReader;
    @Mock TrackingBookingLoader trackingLoader;
    @Mock BookingRouteContextLoader routeLoader;
    @Mock GoogleRoutesClient googleRoutesClient;

    private WorkerAvailabilityService availabilityService;
    private SlotHoldService slotHoldService;
    private ScheduledBookingService scheduledBookingService;
    private TrackingService trackingService;
    private ObjectMapper objectMapper;

    private UUID customerId;
    private UUID otherCustomerId;
    private UUID serviceId;
    private UUID subServiceId;
    private UUID workerId;
    private UUID workerUserId;
    private User customer;
    private User workerUser;
    private Worker worker;
    private ServiceEntity service;
    private SubService subService;
    private LocalDate tomorrow;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        objectMapper.findAndRegisterModules();

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        customerId = UUID.randomUUID();
        otherCustomerId = UUID.randomUUID();
        serviceId = UUID.randomUUID();
        subServiceId = UUID.randomUUID();
        workerId = UUID.randomUUID();
        workerUserId = UUID.randomUUID();
        LocalDate rawTomorrow = LocalDate.now(IST).plusDays(2);
        tomorrow = rawTomorrow.getDayOfWeek() == DayOfWeek.SUNDAY ? rawTomorrow.plusDays(1) : rawTomorrow;

        customer = User.builder().userId(customerId).fullName("Priya Rao").phoneNumber("9876543210").role(UserRole.CUSTOMER).build();
        workerUser = User.builder().userId(workerUserId).fullName("Ramesh Kumar").phoneNumber("9123456789").role(UserRole.WORKER).build();
        worker = Worker.builder()
                .workerId(workerId)
                .user(workerUser)
                .isVerified(true)
                .isOnline(false) // Offline right now, but eligible for future scheduled slot!
                .workingPincodes("500072") // Kukatpally worker; must only be assigned to 500072
                .currentLat(17.4948)
                .currentLng(78.3996)
                .build();

        service = ServiceEntity.builder()
                .serviceId(serviceId)
                .name("AC Deep Cleaning")
                .isActive(true)
                .basePrice(BigDecimal.valueOf(599))
                .startingPrice(BigDecimal.valueOf(599))
                .minDurationMinutes(60)
                .defaultDurationMinutes(60)
                .durationIntervalMinutes(60)
                .bufferDurationMinutes(15)
                .minNoticeMinutes(30)
                .advanceBookingDays(14)
                .pricingType(PricingModel.FIXED)
                .bookingTypes("INSTANT,SCHEDULED")
                .genderPreference(GenderPreference.ANY)
                .build();

        subService = SubService.builder()
                .subServiceId(subServiceId)
                .service(service)
                .name("AC Deep Cleaning")
                .basePrice(BigDecimal.valueOf(599))
                .estimatedMins(60)
                .isActive(true)
                .build();

        availabilityService = new WorkerAvailabilityService(
                availabilityRepository, timeOffRepository, slotRepository, bookingRepository,
                workerRepository, workerServiceLinkRepository);

        slotHoldService = new SlotHoldService(slotRepository, capacityRepository, redisTemplate, objectMapper);
        slotHoldService.setWorkerAvailabilityService(availabilityService);
        slotHoldService.setServiceRepository(serviceRepository);

        scheduledBookingService = new ScheduledBookingService(
                bookingRepository, userRepository, serviceRepository, subServiceRepository, addonRepository,
                bookingServiceItemRepository, bookingAddonItemRepository, couponRepository, slotRepository,
                workerRepository, workerServiceLinkRepository, serviceAreaService, availabilityService,
                notificationService, domainEventService, redisTemplate, userAddressService);

        trackingService = new TrackingService(redisTemplate, objectMapper, messagingTemplate,
                bookingRepository, workerRepository, workerService);

        service.setDefaultSubServiceId(subServiceId);
        when(userRepository.findById(customerId)).thenReturn(Optional.of(customer));
        when(serviceRepository.findById(serviceId)).thenReturn(Optional.of(service));
        when(subServiceRepository.findByService_ServiceId(serviceId)).thenReturn(List.of(subService));
        when(subServiceRepository.findByService_ServiceIdAndIsActiveTrue(serviceId)).thenReturn(List.of(subService));
        when(subServiceRepository.findByService_ServiceIdOrderByIsDefaultDescIsActiveDescCreatedAtAsc(serviceId))
                .thenReturn(List.of(subService));
        when(subServiceRepository.findById(subServiceId)).thenReturn(Optional.of(subService));
        when(deviceStatusStore.read(any(UUID.class))).thenReturn(com.homeease.backend.tracking.TrackingPhaseResolver.DeviceGpsState.UNKNOWN);
        when(workerRepository.findVerifiedActiveWorkersForService(eq(serviceId), any(Instant.class)))
                .thenReturn(List.of(worker));
        when(workerServiceLinkRepository.existsByWorkerIdAndServiceId(workerId, serviceId)).thenReturn(true);
        when(workerServiceLinkRepository.findWorkerIdsByServiceId(serviceId)).thenReturn(List.of(workerId));
        when(availabilityRepository.findByWorker_WorkerIdIn(anyCollection())).thenAnswer(inv -> {
            List<WorkerAvailability> list = new java.util.ArrayList<>();
            for (int dow = 1; dow <= 7; dow++) {
                list.add(WorkerAvailability.builder()
                        .worker(worker)
                        .dayOfWeek(dow)
                        .isAvailable(true)
                        .startTime(LocalTime.of(8, 0))
                        .endTime(LocalTime.of(20, 0))
                        .breakStartTime(LocalTime.of(13, 0))
                        .breakEndTime(LocalTime.of(14, 0))
                        .slotDurationMins(60)
                        .build());
            }
            return list;
        });
        when(availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(eq(workerId), anyInt()))
                .thenAnswer(inv -> Optional.of(WorkerAvailability.builder()
                        .worker(worker)
                        .dayOfWeek(inv.getArgument(1))
                        .isAvailable(true)
                        .startTime(LocalTime.of(8, 0))
                        .endTime(LocalTime.of(20, 0))
                        .breakStartTime(LocalTime.of(13, 0))
                        .breakEndTime(LocalTime.of(14, 0))
                        .slotDurationMins(60)
                        .build()));
        when(timeOffRepository.findByWorkerAndDate(eq(workerId), any(LocalDate.class))).thenReturn(List.of());
        when(timeOffRepository.findOverlappingForWorkers(anyCollection(), any(LocalDate.class), any(LocalDate.class)))
                .thenReturn(List.of());
        when(bookingRepository.findActiveBookingsForWorkerConflictCheck(eq(workerId), anyList())).thenReturn(List.of());
        when(bookingRepository.findActiveBookingsForWorkersConflictCheck(anyCollection(), anyCollection())).thenReturn(List.of());
        when(slotRepository.findActiveHoldsForWorkersOnDate(anyList(), any(LocalDate.class), any(Instant.class)))
                .thenReturn(List.of());
        when(slotRepository.findActiveHoldsForWorkersInDateRange(anyList(), any(LocalDate.class), any(LocalDate.class), any(Instant.class)))
                .thenReturn(List.of());
        when(slotRepository.findOverlappingActiveHoldsForWorker(eq(workerId), any(), any(), any()))
                .thenReturn(List.of());
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> {
            Booking b = inv.getArgument(0);
            if (b.getBookingId() == null) b.setBookingId(UUID.randomUUID());
            return b;
        });
        when(slotRepository.save(any(BookingSlot.class))).thenAnswer(inv -> {
            BookingSlot s = inv.getArgument(0);
            if (s.getSlotId() == null) s.setSlotId(UUID.randomUUID());
            return s;
        });
        when(bookingRepository.findByIdempotencyKey(anyString())).thenReturn(Optional.empty());
    }

    @Test
    void calendarAndSlotsReflectRealWorkersWithoutPincodeFiltering() {
        List<AvailableDateDto> dates = availabilityService.getAvailableDates(serviceId, null, 3, 60);
        assertThat(dates).hasSize(3);
        assertThat(dates.stream().anyMatch(d -> Boolean.TRUE.equals(d.getAvailable()))).isTrue();

        List<AvailableSlotDto> slots = availabilityService.getAvailableTimeSlots(tomorrow, serviceId, null, null, 60);
        assertThat(slots).isNotEmpty();
        assertThat(slots.stream().anyMatch(s -> "10:00".equals(s.getStartTime()) && Boolean.TRUE.equals(s.getAvailable()))).isTrue();

        // With zero eligible workers, NO fake slots are generated
        when(workerRepository.findVerifiedActiveWorkersForService(eq(serviceId), any(Instant.class)))
                .thenReturn(List.of());
        List<AvailableSlotDto> emptySlots = availabilityService.getAvailableTimeSlots(tomorrow, serviceId, null, null, 60);
        assertThat(emptySlots).isEmpty();
        assertThat(slotHoldService.getSlots(serviceId, null, tomorrow, 60)).isEmpty();
    }

    @Test
    void crossPincodeScheduledBookingAssignsWorkerImmediatelyAndPromotesHold() {
        // 1. Hold slot WITHOUT providing any pincode
        HoldResponse hold = slotHoldService.holdSlot(HoldRequest.builder()
                .serviceId(serviceId)
                .date(tomorrow)
                .slotTime("10:00 AM - 11:00 AM")
                .userId(customerId)
                .durationMinutes(60)
                .build());

        assertThat(hold.getHoldId()).isNotNull();
        assertThat(hold.getLockToken()).isNotBlank();
        assertThat(hold.getRemainingCapacity()).isZero();

        ArgumentCaptor<BookingSlot> holdCaptor = ArgumentCaptor.forClass(BookingSlot.class);
        verify(slotRepository, atLeastOnce()).save(holdCaptor.capture());
        BookingSlot savedHold = holdCaptor.getValue();
        assertThat(savedHold.getWorker().getWorkerId()).isEqualTo(workerId);
        assertThat(savedHold.getHolderUserId()).isEqualTo(customerId);
        assertThat(savedHold.getStatus()).isEqualTo("RESERVED");

        when(slotRepository.findById(hold.getHoldId())).thenReturn(Optional.of(savedHold));
        when(slotRepository.findOverlappingActiveHoldsForWorker(eq(workerId), any(), any(), any()))
                .thenReturn(List.of(savedHold));

        // 2. Customer from SAME pincode (500072 Kukatpally) confirms using hold; cross-PIN 500085 is rejected
        ScheduledBookingRequest crossPinReq = ScheduledBookingRequest.builder()
                .serviceId(serviceId)
                .scheduledDate(tomorrow)
                .timeSlot("10:00 AM - 11:00 AM")
                .userLat(17.4849)
                .userLng(78.3880)
                .pincode("500085")
                .recipientAddress("Flat 401, KPHB Phase 3, Hyderabad")
                .paymentMethod(PaymentMode.COD)
                .holdId(hold.getHoldId())
                .lockToken(hold.getLockToken())
                .requestedDurationMinutes(60)
                .build();

        assertThatThrownBy(() -> scheduledBookingService.createScheduledBooking(customerId, crossPinReq, "idem-cross-pin-reject"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class)
                .hasMessageContaining("409");

        // Restore hold status since failed confirm releases it
        savedHold.setStatus("RESERVED");
        savedHold.setLockedUntil(Instant.now().plus(Duration.ofMinutes(10)));

        ScheduledBookingRequest req = ScheduledBookingRequest.builder()
                .serviceId(serviceId)
                .scheduledDate(tomorrow)
                .timeSlot("10:00 AM - 11:00 AM")
                .userLat(17.4948)
                .userLng(78.3996)
                .pincode("500072")
                .recipientAddress("Flat 401, Kukatpally, Hyderabad")
                .paymentMethod(PaymentMode.COD)
                .holdId(hold.getHoldId())
                .lockToken(hold.getLockToken())
                .requestedDurationMinutes(60)
                .build();

        BookingResponse resp = scheduledBookingService.createScheduledBooking(customerId, req, "idem-same-pin-1");

        assertThat(resp.getBookingType()).isEqualTo(BookingType.SCHEDULED);
        assertThat(resp.getStatus()).isEqualTo(BookingStage.CONFIRMED);
        assertThat(resp.getWorkerId()).isEqualTo(workerId);
        assertThat(resp.getWorkerName()).isEqualTo("Ramesh Kumar");
        assertThat(resp.getWorkerPhone()).isEqualTo("9123456789");
        assertThat(resp.getWorkerAssignedAt()).isNotNull();

        // Hold promoted atomically to CONFIRMED with temporary expiry cleared
        assertThat(savedHold.getStatus()).isEqualTo("CONFIRMED");
        assertThat(savedHold.getLockedUntil()).isNull();
        assertThat(savedHold.getBooking().getBookingId()).isEqualTo(resp.getBookingId());

        verify(notificationService, times(1)).notifyBookingConfirmed(any(Booking.class));
    }

    @Test
    void twoCustomersCannotReserveSameWorkerSlot() {
        Instant start = tomorrow.atTime(10, 0).atZone(IST).toInstant();
        Instant end = tomorrow.atTime(11, 0).atZone(IST).toInstant();
        BookingSlot existingHold = BookingSlot.builder()
                .slotId(UUID.randomUUID())
                .worker(worker)
                .holderUserId(customerId)
                .serviceId(serviceId)
                .slotDate(tomorrow)
                .startTime(LocalTime.of(10, 0))
                .endTime(LocalTime.of(11, 0))
                .startTimestamp(start)
                .endTimestamp(end)
                .status("RESERVED")
                .lockToken("tok-a")
                .lockedUntil(Instant.now().plusSeconds(300))
                .build();

        when(slotRepository.findActiveHoldsForWorkersOnDate(anyList(), eq(tomorrow), any(Instant.class)))
                .thenReturn(List.of(existingHold));
        when(slotRepository.findActiveHoldsForWorkersInDateRange(anyList(), eq(tomorrow), eq(tomorrow), any(Instant.class)))
                .thenReturn(List.of(existingHold));
        when(slotRepository.findOverlappingActiveHoldsForWorker(eq(workerId), any(), any(), any()))
                .thenReturn(List.of(existingHold));

        // Slot discovery shows 10:00 AM slot unavailable for other customers
        List<AvailableSlotDto> slots = availabilityService.getAvailableTimeSlots(tomorrow, serviceId, null, null, 60);
        AvailableSlotDto tenAm = slots.stream().filter(s -> "10:00".equals(s.getStartTime())).findFirst().orElseThrow();
        assertThat(tenAm.getAvailable()).isFalse();
        assertThat(tenAm.getAvailableWorkersCount()).isZero();

        // Second customer trying to hold same slot receives 409 CONFLICT
        assertThatThrownBy(() -> slotHoldService.holdSlot(HoldRequest.builder()
                .serviceId(serviceId)
                .date(tomorrow)
                .slotTime("10:00 AM - 11:00 AM")
                .userId(otherCustomerId)
                .durationMinutes(60)
                .build()))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void noEligibleWorkerRejectsWith409AndNeverCreatesUnassignedBooking() {
        UUID otherServiceId = UUID.randomUUID();
        ServiceEntity mismatchedSvc = ServiceEntity.builder()
                .serviceId(otherServiceId).name("Salon").isActive(true)
                .basePrice(BigDecimal.valueOf(499)).startingPrice(BigDecimal.valueOf(499))
                .minDurationMinutes(60).defaultDurationMinutes(60).bufferDurationMinutes(15)
                .minNoticeMinutes(30).advanceBookingDays(14)
                .pricingType(PricingModel.FIXED).bookingTypes("SCHEDULED").genderPreference(GenderPreference.ANY)
                .build();
        UUID otherSubId = UUID.randomUUID();
        SubService otherSub = SubService.builder().subServiceId(otherSubId).service(mismatchedSvc).name("Salon")
                .basePrice(BigDecimal.valueOf(499)).estimatedMins(60).isActive(true).build();
        mismatchedSvc.setDefaultSubServiceId(otherSubId);
        when(serviceRepository.findById(otherServiceId)).thenReturn(Optional.of(mismatchedSvc));
        when(subServiceRepository.findById(otherSubId)).thenReturn(Optional.of(otherSub));
        when(subServiceRepository.findByService_ServiceId(otherServiceId)).thenReturn(List.of(otherSub));
        when(subServiceRepository.findByService_ServiceIdAndIsActiveTrue(otherServiceId)).thenReturn(List.of(otherSub));
        when(subServiceRepository.findByService_ServiceIdOrderByIsDefaultDescIsActiveDescCreatedAtAsc(otherServiceId))
                .thenReturn(List.of(otherSub));
        when(workerRepository.findVerifiedActiveWorkersForService(eq(otherServiceId), any(Instant.class)))
                .thenReturn(List.of());

        ScheduledBookingRequest req = ScheduledBookingRequest.builder()
                .serviceId(otherServiceId).scheduledDate(tomorrow).timeSlot("10:00 AM - 11:00 AM")
                .userLat(17.48).userLng(78.39).pincode("500085").paymentMethod(PaymentMode.COD)
                .build();

        assertThatThrownBy(() -> scheduledBookingService.createScheduledBooking(customerId, req, "idem-mismatch"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        verify(bookingRepository, never()).save(any(Booking.class));
        verify(notificationService, never()).notifyBookingConfirmed(any(Booking.class));
    }

    @Test
    void expiredHoldAndWrongOwnerHoldAreRejected() {
        UUID holdId = UUID.randomUUID();
        BookingSlot expired = BookingSlot.builder()
                .slotId(holdId).worker(worker).holderUserId(customerId).serviceId(serviceId)
                .slotDate(tomorrow).startTime(LocalTime.of(10, 0)).endTime(LocalTime.of(11, 0))
                .startTimestamp(tomorrow.atTime(10, 0).atZone(IST).toInstant())
                .endTimestamp(tomorrow.atTime(11, 0).atZone(IST).toInstant())
                .status("RESERVED").lockToken("valid-tok")
                .lockedUntil(Instant.now().minusSeconds(30))
                .build();
        when(slotRepository.findById(holdId)).thenReturn(Optional.of(expired));
        when(slotRepository.findExpiredHolds(any(Instant.class))).thenReturn(List.of(expired));

        // Sweeper marks expired hold EXPIRED
        slotHoldService.expireAbandonedHolds();
        assertThat(expired.getStatus()).isEqualTo("EXPIRED");

        ScheduledBookingRequest req = ScheduledBookingRequest.builder()
                .serviceId(serviceId).scheduledDate(tomorrow).timeSlot("10:00 AM - 11:00 AM")
                .userLat(17.48).userLng(78.39).pincode("500085").paymentMethod(PaymentMode.COD)
                .holdId(holdId).lockToken("valid-tok")
                .build();

        assertThatThrownBy(() -> scheduledBookingService.createScheduledBooking(customerId, req, "idem-exp"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        // Wrong owner gets 403 FORBIDDEN on active hold
        expired.setStatus("RESERVED");
        expired.setLockedUntil(Instant.now().plusSeconds(300));
        when(userRepository.findById(otherCustomerId))
                .thenReturn(Optional.of(User.builder().userId(otherCustomerId).role(UserRole.CUSTOMER).build()));
        assertThatThrownBy(() -> scheduledBookingService.createScheduledBooking(otherCustomerId, req, "idem-other"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));

        assertThatThrownBy(() -> slotHoldService.releaseHold(holdId, "valid-tok", otherCustomerId))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void redisLockFailureFailsClosedInsteadOfBypassing() {
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("Redis connection refused"));

        ScheduledBookingRequest req = ScheduledBookingRequest.builder()
                .serviceId(serviceId).scheduledDate(tomorrow).timeSlot("10:00 AM - 11:00 AM")
                .userLat(17.48).userLng(78.39).pincode("500085").paymentMethod(PaymentMode.COD)
                .build();

        assertThatThrownBy(() -> scheduledBookingService.createScheduledBooking(customerId, req, "idem-redis-down"))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));

        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void idempotencyRetryReturnsExistingBookingWithoutDuplicate() {
        Booking existing = Booking.builder()
                .bookingId(UUID.randomUUID())
                .user(customer).worker(worker).service(service)
                .bookingType(BookingType.SCHEDULED).status(BookingStage.CONFIRMED)
                .scheduledAt(tomorrow.atTime(10, 0).atZone(IST).toInstant())
                .totalAmount(BigDecimal.valueOf(599)).build();
        when(bookingRepository.findByIdempotencyKey("idem-retry-1")).thenReturn(Optional.of(existing));

        BookingResponse resp = scheduledBookingService.createScheduledBooking(customerId,
                ScheduledBookingRequest.builder()
                        .serviceId(serviceId).scheduledDate(tomorrow).timeSlot("10:00 AM - 11:00 AM")
                        .userLat(17.48).userLng(78.39).pincode("500085").paymentMethod(PaymentMode.COD)
                        .build(),
                "idem-retry-1");

        assertThat(resp.getBookingId()).isEqualTo(existing.getBookingId());
        assertThat(resp.getWorkerId()).isEqualTo(workerId);
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void cancellationReleasesSlotsLinkedByBookingIdAndSlotId() {
        UUID bookingId = UUID.randomUUID();
        Booking b = Booking.builder()
                .bookingId(bookingId).user(customer).worker(worker).service(service)
                .bookingType(BookingType.SCHEDULED).status(BookingStage.CONFIRMED)
                .scheduledAt(tomorrow.atTime(10, 0).atZone(IST).toInstant())
                .build();
        BookingSlot linked = BookingSlot.builder()
                .slotId(UUID.randomUUID()).booking(b).worker(worker).serviceId(serviceId).slotDate(tomorrow)
                .startTime(LocalTime.of(10, 0)).endTime(LocalTime.of(11, 0))
                .startTimestamp(b.getScheduledAt()).endTimestamp(b.getScheduledAt().plusSeconds(3600))
                .status("CONFIRMED").build();

        when(bookingRepository.findById(bookingId)).thenReturn(Optional.of(b));
        when(bookingRepository.directCancelBooking(eq(bookingId), anyString(), any(), any())).thenReturn(1);
        when(slotRepository.findByBooking_BookingId(bookingId)).thenReturn(List.of(linked));

        BookingCancellationService cancelSvc = new BookingCancellationService(
                bookingRepository, slotRepository, userRepository, notificationService,
                domainEventService, redisTemplate, trackingService);
        cancelSvc.cancelBooking(bookingId, customerId, "Change of plans");

        assertThat(linked.getStatus()).isEqualTo("CANCELLED");
        verify(slotRepository).save(linked);
    }

    @Test
    void strictLiveTrackingSeparationBetweenScheduledAndInstant() throws Exception {
        UUID schedId = UUID.randomUUID();
        UUID instantId = UUID.randomUUID();

        Booking scheduled = Booking.builder()
                .bookingId(schedId).user(customer).worker(worker).service(service)
                .bookingType(BookingType.SCHEDULED).status(BookingStage.CONFIRMED)
                .userLat(17.4849).userLng(78.3880).build();
        Booking instant = Booking.builder()
                .bookingId(instantId).user(customer).worker(worker).service(service)
                .bookingType(BookingType.INSTANT).status(BookingStage.ON_THE_WAY)
                .userLat(17.4849).userLng(78.3880).build();

        when(bookingRepository.findById(schedId)).thenReturn(Optional.of(scheduled));
        when(bookingRepository.findById(instantId)).thenReturn(Optional.of(instant));

        // 1. TrackingService refuses session/start/GPS/latest/distance for SCHEDULED
        assertThat(trackingService.createTrackingSession(scheduled)).isNull();
        assertThatThrownBy(() -> trackingService.startTravelling(schedId, workerUserId))
                .isInstanceOf(TrackingApiException.class);
        assertThat(trackingService.getLatestLocation(schedId).getFound()).isFalse();
        assertThat(trackingService.getLatestLocation(schedId).getStatus()).isEqualTo("SCHEDULED_NO_TRACKING");
        assertThat(trackingService.getDistanceAndEta(schedId, 17.48, 78.39).getFound()).isFalse();

        // 2. Snapshot service never reads Redis fix for SCHEDULED, still serves live fix for INSTANT
        VerifiedCaller caller = new VerifiedCaller(customerId, UserRole.CUSTOMER);
        BookingFacts schedFacts = new BookingFacts(schedId, BookingStage.ON_THE_WAY, customerId,
                workerUserId, workerId, "Ramesh Kumar", "9123456789", null, 4.9, 10L,
                "AC Deep Cleaning", 17.4849, 78.3880, BookingType.SCHEDULED);
        BookingFacts instantFacts = new BookingFacts(instantId, BookingStage.ON_THE_WAY, customerId,
                workerUserId, workerId, "Ramesh Kumar", "9123456789", null, 4.9, 10L,
                "AC Deep Cleaning", 17.4849, 78.3880, BookingType.INSTANT);

        when(trackingLoader.load(schedId)).thenReturn(Optional.of(schedFacts));
        when(trackingLoader.load(instantId)).thenReturn(Optional.of(instantFacts));
        long nowMs = System.currentTimeMillis();
        when(fixReader.read(instantId)).thenReturn(Optional.of(
                new LatestFix(17.49, 78.395, nowMs - 500, nowMs - 1000, 8.0, 5.0, 90.0, 1L, true)));

        Constructor<TrackingSnapshotService> ctor = TrackingSnapshotService.class.getDeclaredConstructor(
                TrackingBookingLoader.class, LatestFixReader.class, DeviceStatusStore.class,
                BookingOtpService.class, BookingLocationHistoryRepository.class,
                com.homeease.backend.tracking.TrackingPhaseResolver.class, Clock.class);
        ctor.setAccessible(true);
        TrackingSnapshotService snapshotSvc = ctor.newInstance(
                trackingLoader, fixReader, deviceStatusStore, otpService, historyRepository,
                new com.homeease.backend.tracking.TrackingPhaseResolver(), Clock.systemUTC());

        Map<String, Object> schedSnap = snapshotSvc.snapshot(schedId, caller);
        assertThat(schedSnap.get("live")).isEqualTo(false);
        assertThat(schedSnap.get("trackingDisabled")).isEqualTo(true);
        assertThat(schedSnap.get("trackingDisabledReason")).isEqualTo("SCHEDULED_BOOKING");
        assertThat(schedSnap.get("workerLocation")).isNull();
        verify(fixReader, never()).read(schedId);

        Map<String, Object> instantSnap = snapshotSvc.snapshot(instantId, caller);
        assertThat(instantSnap.get("live")).isEqualTo(true);
        assertThat(instantSnap.get("trackingDisabled")).isEqualTo(false);
        assertThat(instantSnap.get("workerLocation")).isNotNull();

        // 3. BookingRouteService blocks SCHEDULED bookings
        BookingRouteService routeSvc = new BookingRouteService(
                routeLoader, redisTemplate, objectMapper, googleRoutesClient, 20, 8, 60, 60, 120, 20);
        when(routeLoader.load(schedId)).thenReturn(Optional.of(new RouteContext(
                schedId, BookingStage.CONFIRMED, customerId, workerUserId, workerId, 17.4849, 78.3880, BookingType.SCHEDULED)));
        assertThatThrownBy(() -> routeSvc.getRoute(schedId, customerId, false, RouteRefreshReason.INITIAL))
                .isInstanceOfSatisfying(RoutingException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(RoutingException.Code.TRACKING_NOT_ACTIVE));

        // 4. BookingController static helper marks SCHEDULED trackingActive=false even on ON_THE_WAY
        Method m = BookingController.class.getDeclaredMethod("isTravelTrackingActive", BookingType.class, BookingStage.class);
        m.setAccessible(true);
        assertThat(m.invoke(null, BookingType.SCHEDULED, BookingStage.ON_THE_WAY)).isEqualTo(false);
        assertThat(m.invoke(null, BookingType.INSTANT, BookingStage.ON_THE_WAY)).isEqualTo(true);
    }
}
