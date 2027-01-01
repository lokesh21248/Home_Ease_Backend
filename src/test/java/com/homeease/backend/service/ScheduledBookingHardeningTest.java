package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.controller.BookingController;
import com.homeease.backend.controller.SlotHoldController;
import com.homeease.backend.dto.AdminCalendarDto.RescheduleBookingRequest;
import com.homeease.backend.dto.BookingDto.AvailableDateDto;
import com.homeease.backend.dto.BookingDto.AvailableSlotDto;
import com.homeease.backend.dto.BookingDto.ValidateBookingRequest;
import com.homeease.backend.dto.BookingDto.ValidateBookingResponse;
import com.homeease.backend.dto.SlotHoldDto.HoldRequest;
import com.homeease.backend.dto.WorkerDto.DateAvailabilityResponse;
import com.homeease.backend.dto.WorkerDto.DayScheduleDto;
import com.homeease.backend.dto.WorkerDto.TimeWindowDto;
import com.homeease.backend.exception.ScheduleConflictException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus;
import com.homeease.backend.repository.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScheduledBookingHardeningTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private WorkerAvailabilityService newAvailabilityService(
            WorkerAvailabilityRepository availRepo,
            WorkerTimeOffRepository timeOffRepo,
            BookingSlotRepository slotRepo,
            BookingRepository bookingRepo,
            WorkerRepository workerRepo,
            WorkerServiceLinkRepository linkRepo,
            BusinessWorkingHoursRepository hoursRepo,
            CalendarDateOverrideRepository overrideRepo,
            BookingSettingsRepository settingsRepo,
            RedisTemplate<String, String> redisTemplate) {
        WorkerAvailabilityService svc = new WorkerAvailabilityService(
                availRepo, timeOffRepo, slotRepo, bookingRepo, workerRepo, linkRepo,
                hoursRepo, overrideRepo, settingsRepo, redisTemplate);
        ReflectionTestUtils.setField(svc, "objectMapper", new ObjectMapper());
        return svc;
    }

    @Test
    void saveWorkerAvailability_preservesClearedBreak_andValidatesRanges() {
        WorkerAvailabilityRepository availRepo = mock(WorkerAvailabilityRepository.class);
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        UUID workerId = UUID.randomUUID();
        Worker worker = Worker.builder().workerId(workerId).isVerified(true).build();
        when(workerRepo.findById(workerId)).thenReturn(Optional.of(worker));
        when(availRepo.findByWorker_WorkerIdAndDayOfWeek(workerId, 1)).thenReturn(Optional.empty());
        when(availRepo.findByWorker_WorkerIdOrderByDayOfWeekAsc(workerId)).thenReturn(Collections.emptyList());

        WorkerAvailabilityService svc = newAvailabilityService(
                availRepo, mock(WorkerTimeOffRepository.class), mock(BookingSlotRepository.class),
                mock(BookingRepository.class), workerRepo, mock(WorkerServiceLinkRepository.class),
                mock(BusinessWorkingHoursRepository.class), mock(CalendarDateOverrideRepository.class),
                mock(BookingSettingsRepository.class), null);

        svc.saveWorkerAvailability(workerId, List.of(
                DayScheduleDto.builder()
                        .dayOfWeek(1).dayName("Monday").isAvailable(true)
                        .startTime("08:00").endTime("18:00")
                        .breakStartTime(null).breakEndTime(null)
                        .slotDurationMins(60)
                        .build()));

        ArgumentCaptor<WorkerAvailability> saved = ArgumentCaptor.forClass(WorkerAvailability.class);
        verify(availRepo).save(saved.capture());
        assertThat(saved.getValue().getBreakStartTime()).isNull();
        assertThat(saved.getValue().getBreakEndTime()).isNull();

        assertThatThrownBy(() -> svc.saveWorkerAvailability(workerId, List.of(
                DayScheduleDto.builder()
                        .dayOfWeek(1).dayName("Monday").isAvailable(true)
                        .startTime("18:00").endTime("08:00").slotDurationMins(60)
                        .build())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("End time must be after start time");

        assertThatThrownBy(() -> svc.saveWorkerAvailability(workerId, List.of(
                DayScheduleDto.builder()
                        .dayOfWeek(1).dayName("Monday").isAvailable(true)
                        .startTime("08:00").endTime("18:00")
                        .breakStartTime("13:00").breakEndTime(null)
                        .slotDurationMins(60)
                        .build())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Both breakStartTime and breakEndTime");

        assertThatThrownBy(() -> svc.saveWorkerAvailability(workerId, List.of(
                DayScheduleDto.builder()
                        .dayOfWeek(1).dayName("Monday").isAvailable(true)
                        .startTime("08:00").endTime("18:00")
                        .breakStartTime("07:00").breakEndTime("09:00")
                        .slotDurationMins(60)
                        .build())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("within working hours");
    }

    @Test
    void blockedWorkersExcluded_andPastDatesAndLateNightWindowHandled() {
        WorkerAvailabilityRepository availRepo = mock(WorkerAvailabilityRepository.class);
        WorkerTimeOffRepository timeOffRepo = mock(WorkerTimeOffRepository.class);
        BookingSlotRepository slotRepo = mock(BookingSlotRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        WorkerServiceLinkRepository linkRepo = mock(WorkerServiceLinkRepository.class);
        BusinessWorkingHoursRepository hoursRepo = mock(BusinessWorkingHoursRepository.class);
        CalendarDateOverrideRepository overrideRepo = mock(CalendarDateOverrideRepository.class);
        BookingSettingsRepository settingsRepo = mock(BookingSettingsRepository.class);
        WorkerServiceEligibilityRepository eligRepo = mock(WorkerServiceEligibilityRepository.class);
        ServiceRepository serviceRepo = mock(ServiceRepository.class);

        UUID serviceId = UUID.randomUUID();
        UUID blockedWorkerId = UUID.randomUUID();
        Worker blocked = Worker.builder()
                .workerId(blockedWorkerId)
                .isVerified(true)
                .workingPincodes("500072")
                .blockedUntil(Instant.now().plus(Duration.ofHours(6)))
                .build();
        ServiceEntity svcEntity = ServiceEntity.builder()
                .serviceId(serviceId)
                .name("AC Repair")
                .defaultDurationMinutes(60)
                .durationIntervalMinutes(60)
                .advanceBookingDays(5)
                .minNoticeMinutes(30)
                .build();

        when(serviceRepo.findById(serviceId)).thenReturn(Optional.of(svcEntity));
        when(eligRepo.findByService_ServiceIdOrderByUpdatedAtDesc(serviceId)).thenReturn(List.of(
                WorkerServiceEligibility.builder()
                        .worker(blocked).service(svcEntity)
                        .approvalStatus(WorkerEligibilityApprovalStatus.APPROVED).build()));
        when(workerRepo.findVerifiedActiveWorkersForService(eq(serviceId), any())).thenReturn(List.of(blocked));
        when(linkRepo.findWorkerIdsByServiceId(serviceId)).thenReturn(List.of(blockedWorkerId));
        when(settingsRepo.findByServiceIsNull()).thenReturn(Optional.of(
                BookingSettings.builder().slotDurationMins(60).bufferDurationMins(15).advanceBookingDays(14).minBookingNoticeMins(30).build()));
        when(hoursRepo.findByServiceIsNullOrderByDayOfWeekAsc()).thenReturn(List.of(
                BusinessWorkingHours.builder().dayOfWeek(1).isOpen(true).openTime(LocalTime.of(22, 0)).closeTime(LocalTime.of(23, 59)).build()));

        WorkerAvailabilityService svc = newAvailabilityService(
                availRepo, timeOffRepo, slotRepo, bookingRepo, workerRepo, linkRepo,
                hoursRepo, overrideRepo, settingsRepo, null);
        ReflectionTestUtils.setField(svc, "eligibilityRepository", eligRepo);
        ReflectionTestUtils.setField(svc, "serviceRepository", serviceRepo);

        LocalDate future = LocalDate.now(IST).plusDays(2);
        List<AvailableSlotDto> blockedSlots = svc.getAvailableTimeSlots(future, serviceId, null, "500072", 60);
        assertThat(blockedSlots).isEmpty();

        List<AvailableSlotDto> pastSlots = svc.getAvailableTimeSlots(LocalDate.now(IST).minusDays(1), serviceId, null, "500072", 60);
        assertThat(pastSlots).isEmpty();

        // Days ahead capped to service.advanceBookingDays (5)
        List<AvailableDateDto> dates = svc.getAvailableDates(serviceId, null, 14, 60, "500072");
        assertThat(dates).hasSize(5);

        // Unblock and verify late-night window terminates cleanly without LocalTime midnight wrap loop
        blocked.setBlockedUntil(null);
        LocalDate monday = LocalDate.now(IST).plusDays(1);
        while (monday.getDayOfWeek() != DayOfWeek.MONDAY) {
            monday = monday.plusDays(1);
        }
        when(timeOffRepo.findOverlappingForWorkers(anyCollection(), any(), any())).thenReturn(Collections.emptyList());
        when(availRepo.findByWorker_WorkerIdIn(anyCollection())).thenReturn(List.of(
                WorkerAvailability.builder()
                        .worker(blocked).dayOfWeek(1).isAvailable(true)
                        .startTime(LocalTime.of(22, 0)).endTime(LocalTime.of(23, 59))
                        .slotDurationMins(60).build()));
        List<AvailableSlotDto> lateSlots = svc.getAvailableTimeSlots(monday, serviceId, null, "500072", 60);
        assertThat(lateSlots).hasSize(1);
        assertThat(lateSlots.get(0).getStartTime()).isEqualTo("22:00");
        assertThat(lateSlots.get(0).getEndTime()).isEqualTo("23:00");
    }

    @Test
    void explainWorkerConflict_marksUnconfiguredSundayUnavailable() {
        WorkerAvailabilityRepository availRepo = mock(WorkerAvailabilityRepository.class);
        WorkerTimeOffRepository timeOffRepo = mock(WorkerTimeOffRepository.class);
        UUID workerId = UUID.randomUUID();
        LocalDate sunday = LocalDate.now(IST).plusDays(1);
        while (sunday.getDayOfWeek() != DayOfWeek.SUNDAY) {
            sunday = sunday.plusDays(1);
        }
        when(timeOffRepo.findByWorkerAndDate(workerId, sunday)).thenReturn(Collections.emptyList());
        when(availRepo.findByWorker_WorkerIdAndDayOfWeek(workerId, 7)).thenReturn(Optional.empty());

        WorkerAvailabilityService svc = newAvailabilityService(
                availRepo, timeOffRepo, mock(BookingSlotRepository.class), mock(BookingRepository.class),
                mock(WorkerRepository.class), mock(WorkerServiceLinkRepository.class),
                mock(BusinessWorkingHoursRepository.class), mock(CalendarDateOverrideRepository.class),
                mock(BookingSettingsRepository.class), null);

        Instant start = sunday.atTime(10, 0).atZone(IST).toInstant();
        Instant end = sunday.atTime(11, 0).atZone(IST).toInstant();
        Optional<ScheduleConflictException> conflict = svc.explainWorkerConflict(workerId, start, end, 0, null, null);
        assertThat(conflict).isPresent();
        assertThat(conflict.get().getMessage()).contains("Sunday");
    }

    @SuppressWarnings("unchecked")
    @Test
    void invalidateCalendarCache_clearsSlotHoldCacheToo_andAdminVerifyInvalidates() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        SetOperations<String, String> setOps = mock(SetOperations.class);
        when(redis.opsForSet()).thenReturn(setOps);
        when(setOps.members("calendar:index:keys")).thenReturn(Set.of("calendar:dates:1"));
        Cursor<String> calCursor = mock(Cursor.class);
        when(calCursor.hasNext()).thenReturn(true, false);
        when(calCursor.next()).thenReturn("calendar:slots:1");
        Cursor<String> slotCursor = mock(Cursor.class);
        when(slotCursor.hasNext()).thenReturn(true, false);
        when(slotCursor.next()).thenReturn("cache:slots:1:500072:2027-01-02:60");
        when(redis.scan(any(ScanOptions.class))).thenReturn(calCursor, slotCursor);

        WorkerAvailabilityService availSvc = newAvailabilityService(
                mock(WorkerAvailabilityRepository.class), mock(WorkerTimeOffRepository.class),
                mock(BookingSlotRepository.class), mock(BookingRepository.class),
                mock(WorkerRepository.class), mock(WorkerServiceLinkRepository.class),
                mock(BusinessWorkingHoursRepository.class), mock(CalendarDateOverrideRepository.class),
                mock(BookingSettingsRepository.class), redis);

        availSvc.invalidateCalendarCache();
        verify(redis).delete(Set.of("calendar:slots:1"));
        verify(redis).delete(Set.of("cache:slots:1:500072:2027-01-02:60"));

        WorkerRepository workerRepo = mock(WorkerRepository.class);
        WorkerAvailabilityService spyAvail = mock(WorkerAvailabilityService.class);
        AdminService adminService = new AdminService(
                mock(UserRepository.class), workerRepo, mock(BookingRepository.class),
                mock(PaymentRepository.class), mock(NotificationRepository.class),
                mock(FcmNotificationService.class), mock(BookingDomainEventService.class));
        ReflectionTestUtils.setField(adminService, "workerAvailabilityService", spyAvail);
        UUID wId = UUID.randomUUID();
        Worker w = Worker.builder().workerId(wId).build();
        when(workerRepo.findById(wId)).thenReturn(Optional.of(w));
        when(workerRepo.save(any(Worker.class))).thenAnswer(inv -> inv.getArgument(0));

        adminService.verifyWorkerKyc(wId);
        adminService.blockWorker(wId, 12);
        adminService.unblockWorker(wId);
        verify(spyAvail, times(3)).scheduleCalendarCacheInvalidation();
    }

    @Test
    void slotHoldController_rejectsUnserviceablePincode_andSlotHoldServiceRejectsPastDate() {
        SlotHoldService holdSvc = mock(SlotHoldService.class);
        ServiceAreaService areaSvc = mock(ServiceAreaService.class);
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY, "AREA_NOT_SERVICEABLE"))
                .when(areaSvc).assertServiceable("500081");

        SlotHoldController ctrl = new SlotHoldController(holdSvc);
        ctrl.setServiceAreaService(areaSvc);

        assertThatThrownBy(() -> ctrl.getSlots(UUID.randomUUID(), "500081", LocalDate.now(IST).plusDays(1), 60))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("AREA_NOT_SERVICEABLE");
        verifyNoInteractions(holdSvc);

        WorkerAvailabilityService availSvc = mock(WorkerAvailabilityService.class);
        SlotHoldService realHoldSvc = new SlotHoldService(
                mock(BookingSlotRepository.class),
                mock(SlotWindowCapacityRepository.class),
                null,
                new ObjectMapper());
        realHoldSvc.setWorkerAvailabilityService(availSvc);

        assertThatThrownBy(() -> realHoldSvc.holdSlot(HoldRequest.builder()
                .serviceId(UUID.randomUUID())
                .date(LocalDate.now(IST).minusDays(1))
                .slotTime("10:00 AM - 11:00 AM")
                .durationMinutes(60)
                .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("past");

        assertThatThrownBy(() -> realHoldSvc.holdSlot(HoldRequest.builder()
                .serviceId(UUID.randomUUID())
                .date(LocalDate.now(IST).plusDays(1))
                .slotTime("23:30")
                .durationMinutes(60)
                .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("same calendar day");
    }

    @Test
    void rescheduleBooking_updatesSlotTimestampsAndWorker() {
        BookingRepository bookingRepo = mock(BookingRepository.class);
        BookingSlotRepository slotRepo = mock(BookingSlotRepository.class);
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        WorkerAvailabilityService availSvc = mock(WorkerAvailabilityService.class);
        BookingAuditService auditSvc = mock(BookingAuditService.class);
        BookingNotificationService notifSvc = mock(BookingNotificationService.class);

        UUID bookingId = UUID.randomUUID();
        UUID slotId = UUID.randomUUID();
        UUID oldWorkerId = UUID.randomUUID();
        UUID newWorkerId = UUID.randomUUID();
        Worker oldWorker = Worker.builder().workerId(oldWorkerId).build();
        Worker newWorker = Worker.builder().workerId(newWorkerId).build();
        ServiceEntity svc = ServiceEntity.builder().serviceId(UUID.randomUUID()).name("Cleaning").build();
        LocalDate future = LocalDate.now(IST).plusDays(2);
        Instant oldStart = future.atTime(10, 0).atZone(IST).toInstant();
        Instant newStart = future.atTime(14, 0).atZone(IST).toInstant();
        Instant newEnd = future.atTime(15, 0).atZone(IST).toInstant();

        Booking booking = Booking.builder()
                .bookingId(bookingId).slotId(slotId).worker(oldWorker).service(svc)
                .bookingType(BookingType.SCHEDULED).status(BookingStage.CONFIRMED)
                .scheduledAt(oldStart).scheduledEndAt(oldStart.plus(Duration.ofHours(1)))
                .build();
        BookingSlot slot = BookingSlot.builder()
                .slotId(slotId).worker(oldWorker).slotDate(future)
                .startTime(LocalTime.of(10, 0)).endTime(LocalTime.of(11, 0))
                .startTimestamp(oldStart).endTimestamp(oldStart.plus(Duration.ofHours(1)))
                .status("CONFIRMED").build();

        when(bookingRepo.findByIdForUpdate(bookingId)).thenReturn(Optional.of(booking));
        when(workerRepo.findById(newWorkerId)).thenReturn(Optional.of(newWorker));
        when(bookingRepo.countOverlappingBookings(eq(newWorkerId), eq(newStart), eq(newEnd), anyList())).thenReturn(0L);
        when(availSvc.explainWorkerConflict(eq(newWorkerId), eq(newStart), eq(newEnd), eq(0), eq(bookingId), eq(slotId)))
                .thenReturn(Optional.empty());
        when(bookingRepo.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));
        when(slotRepo.findById(slotId)).thenReturn(Optional.of(slot));

        AdminCalendarService calSvc = new AdminCalendarService(
                bookingRepo, workerRepo, mock(ServiceRepository.class), mock(WorkerServiceLinkRepository.class),
                mock(BusinessWorkingHoursRepository.class), mock(CalendarDateOverrideRepository.class),
                mock(BookingSettingsRepository.class), slotRepo, mock(UserRepository.class),
                availSvc, notifSvc, auditSvc);

        calSvc.rescheduleBooking(bookingId,
                RescheduleBookingRequest.builder().newScheduledAt(newStart).newScheduledEndAt(newEnd).workerId(newWorkerId).build(),
                UUID.randomUUID());

        verify(workerRepo).lockWorkerAcceptance("scheduled_assignment");
        assertThat(slot.getStartTimestamp()).isEqualTo(newStart);
        assertThat(slot.getEndTimestamp()).isEqualTo(newEnd);
        assertThat(slot.getWorker()).isEqualTo(newWorker);
        verify(slotRepo).save(slot);
    }

    @Test
    void validateBeforeBooking_honorsCallersActiveHoldWithoutSelfConflict() {
        ServiceRepository serviceRepo = mock(ServiceRepository.class);
        ServiceDetailService detailSvc = mock(ServiceDetailService.class);
        ServiceAreaService areaSvc = mock(ServiceAreaService.class);
        WorkerAvailabilityService availSvc = mock(WorkerAvailabilityService.class);
        BookingSlotRepository slotRepo = mock(BookingSlotRepository.class);

        UUID serviceId = UUID.randomUUID();
        UUID holdId = UUID.randomUUID();
        LocalDate future = LocalDate.now(IST).plusDays(2);
        Instant start = future.atTime(10, 0).atZone(IST).toInstant();
        Instant end = future.atTime(11, 0).atZone(IST).toInstant();
        Worker w = Worker.builder().workerId(UUID.randomUUID()).workingPincodes("500072").isVerified(true).build();
        BookingSlot hold = BookingSlot.builder()
                .slotId(holdId).serviceId(serviceId).worker(w).slotDate(future)
                .startTime(LocalTime.of(10, 0)).endTime(LocalTime.of(11, 0))
                .startTimestamp(start).endTimestamp(end)
                .status("RESERVED").lockToken("tok-123").lockedUntil(Instant.now().plus(Duration.ofMinutes(8)))
                .build();

        when(serviceRepo.findById(serviceId)).thenReturn(Optional.of(
                ServiceEntity.builder().serviceId(serviceId).name("AC").defaultDurationMinutes(60).bufferDurationMinutes(15).build()));
        when(detailSvc.calculateQuote(eq(serviceId), any())).thenReturn(
                com.homeease.backend.dto.ServiceDetailDto.ServiceQuoteResponse.builder()
                        .serviceId(serviceId).estimatedMinutes(60).totalPayable(new BigDecimal("499.00")).priceChanged(false).build());
        when(slotRepo.findById(holdId)).thenReturn(Optional.of(hold));

        BookingController ctrl = new BookingController(
                null, null, null, null, availSvc, null, null, null, null,
                null, null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(ctrl, "serviceRepository", serviceRepo);
        ReflectionTestUtils.setField(ctrl, "serviceDetailService", detailSvc);
        ReflectionTestUtils.setField(ctrl, "serviceAreaService", areaSvc);
        ReflectionTestUtils.setField(ctrl, "bookingSlotRepository", slotRepo);

        ResponseEntity<ValidateBookingResponse> resp = ctrl.validateBeforeBooking(
                ValidateBookingRequest.builder()
                        .serviceId(serviceId).bookingType("SCHEDULED").pincode("500072")
                        .scheduledDate(future).timeSlot("10:00 AM - 11:00 AM")
                        .requestedDurationMinutes(60).holdId(holdId).lockToken("tok-123")
                        .build());

        assertThat(resp.getBody()).isNotNull();
        assertThat(resp.getBody().isValid()).isTrue();
        assertThat(resp.getBody().getSlotAvailable()).isTrue();
        verifyNoInteractions(availSvc);
    }

    @Test
    void scheduledBookingService_rejectsMalformedSlotString() {
        ScheduledBookingService svc = new ScheduledBookingService(
                mock(BookingRepository.class), mock(UserRepository.class),
                mock(ServiceRepository.class), mock(SubServiceRepository.class),
                mock(ServiceAddonRepository.class), mock(BookingServiceItemRepository.class),
                mock(BookingAddonItemRepository.class), mock(CouponRepository.class),
                mock(BookingSlotRepository.class), mock(WorkerRepository.class),
                mock(WorkerServiceLinkRepository.class), mock(ServiceAreaService.class),
                mock(WorkerAvailabilityService.class), mock(BookingNotificationService.class),
                mock(BookingDomainEventService.class), null, mock(UserAddressService.class));

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(svc, "parseSlotStartTime", "INVALID_SLOT"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid time slot format");
    }

    @Test
    void perDateWorkerSlots_supportDisjointMorningAndEvening_rejectOverlaps_andClearOverridesWeekly() {
        WorkerAvailabilityRepository availRepo = mock(WorkerAvailabilityRepository.class);
        WorkerTimeOffRepository timeOffRepo = mock(WorkerTimeOffRepository.class);
        BookingSlotRepository slotRepo = mock(BookingSlotRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        WorkerServiceLinkRepository linkRepo = mock(WorkerServiceLinkRepository.class);
        BusinessWorkingHoursRepository hoursRepo = mock(BusinessWorkingHoursRepository.class);
        CalendarDateOverrideRepository overrideRepo = mock(CalendarDateOverrideRepository.class);
        BookingSettingsRepository settingsRepo = mock(BookingSettingsRepository.class);
        WorkerServiceEligibilityRepository eligRepo = mock(WorkerServiceEligibilityRepository.class);
        ServiceRepository serviceRepo = mock(ServiceRepository.class);
        WorkerDateAvailabilitySlotRepository dateSlotRepo = mock(WorkerDateAvailabilitySlotRepository.class);

        UUID serviceId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        Worker worker = Worker.builder()
                .workerId(workerId).isVerified(true).isOnline(false).workingPincodes("500072").build();
        ServiceEntity svcEntity = ServiceEntity.builder()
                .serviceId(serviceId).name("AC Repair")
                .defaultDurationMinutes(60).durationIntervalMinutes(60)
                .advanceBookingDays(14).minNoticeMinutes(30).build();

        when(workerRepo.findById(workerId)).thenReturn(Optional.of(worker));
        when(serviceRepo.findById(serviceId)).thenReturn(Optional.of(svcEntity));
        when(eligRepo.findByService_ServiceIdOrderByUpdatedAtDesc(serviceId)).thenReturn(List.of(
                WorkerServiceEligibility.builder()
                        .worker(worker).service(svcEntity)
                        .approvalStatus(WorkerEligibilityApprovalStatus.APPROVED).build()));
        when(workerRepo.findVerifiedActiveWorkersForService(eq(serviceId), any())).thenReturn(List.of(worker));
        when(linkRepo.findWorkerIdsByServiceId(serviceId)).thenReturn(List.of(workerId));
        when(settingsRepo.findByServiceIsNull()).thenReturn(Optional.of(
                BookingSettings.builder().slotDurationMins(60).bufferDurationMins(15).advanceBookingDays(14).minBookingNoticeMins(30).build()));
        when(hoursRepo.findByServiceIsNullOrderByDayOfWeekAsc()).thenReturn(List.of(
                BusinessWorkingHours.builder().dayOfWeek(1).isOpen(true).openTime(LocalTime.of(8, 0)).closeTime(LocalTime.of(20, 0)).build()));
        when(timeOffRepo.findOverlappingForWorkers(anyCollection(), any(), any())).thenReturn(Collections.emptyList());
        when(timeOffRepo.findByWorkerAndDate(eq(workerId), any())).thenReturn(Collections.emptyList());
        when(bookingRepo.findActiveBookingsForWorkerConflictCheck(eq(workerId), anyList())).thenReturn(Collections.emptyList());

        WorkerAvailabilityService svc = newAvailabilityService(
                availRepo, timeOffRepo, slotRepo, bookingRepo, workerRepo, linkRepo,
                hoursRepo, overrideRepo, settingsRepo, null);
        ReflectionTestUtils.setField(svc, "eligibilityRepository", eligRepo);
        ReflectionTestUtils.setField(svc, "serviceRepository", serviceRepo);
        ReflectionTestUtils.setField(svc, "dateSlotRepository", dateSlotRepo);

        LocalDate monday = LocalDate.now(IST).plusDays(1);
        while (monday.getDayOfWeek() != DayOfWeek.MONDAY) {
            monday = monday.plusDays(1);
        }

        // 1. Rejects overlapping windows and past dates
        final LocalDate targetMonday = monday;
        assertThatThrownBy(() -> svc.saveWorkerDateAvailability(workerId, targetMonday, null, "Asia/Kolkata", List.of(
                TimeWindowDto.builder().startTime("08:00").endTime("11:00").build(),
                TimeWindowDto.builder().startTime("10:00").endTime("12:00").build())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Overlapping");

        assertThatThrownBy(() -> svc.saveWorkerDateAvailability(workerId, LocalDate.now(IST).minusDays(1), null, "Asia/Kolkata", List.of(
                TimeWindowDto.builder().startTime("08:00").endTime("10:00").build())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("past date");

        // 2. Saves disjoint Morning (08-10) + Evening (17-19) windows cleanly
        List<WorkerDateAvailabilitySlot> savedRows = new ArrayList<>();
        when(dateSlotRepo.save(any(WorkerDateAvailabilitySlot.class))).thenAnswer(inv -> {
            WorkerDateAvailabilitySlot s = inv.getArgument(0);
            savedRows.add(s);
            return s;
        });

        DateAvailabilityResponse saved = svc.saveWorkerDateAvailability(workerId, targetMonday, null, "Asia/Kolkata", List.of(
                TimeWindowDto.builder().startTime("08:00").endTime("10:00").build(),
                TimeWindowDto.builder().startTime("17:00").endTime("19:00").build()));
        assertThat(saved.getIsExplicitlyCleared()).isFalse();
        assertThat(saved.getTimezone()).isEqualTo("Asia/Kolkata");
        assertThat(saved.getSlots()).hasSize(2);
        assertThat(savedRows).hasSize(2);

        // 3. Customer sees ONLY Morning (08:00, 09:00) and Evening (17:00, 18:00) — Afternoon (14:00) is excluded!
        when(dateSlotRepo.findForWorkersInDateRange(anyCollection(), eq(targetMonday), eq(targetMonday))).thenReturn(savedRows);
        when(dateSlotRepo.findByWorker_WorkerIdAndSlotDateOrderByStartTimeAsc(workerId, targetMonday)).thenReturn(savedRows);

        List<AvailableSlotDto> customerSlots = svc.getAvailableTimeSlots(targetMonday, serviceId, null, "500072", 60);
        List<String> openStarts = customerSlots.stream()
                .filter(s -> Boolean.TRUE.equals(s.getAvailable()))
                .map(AvailableSlotDto::getStartTime)
                .toList();
        assertThat(openStarts).containsExactly("08:00", "09:00", "17:00", "18:00");
        assertThat(openStarts).doesNotContain("14:00", "15:00", "16:00");

        // explainWorkerConflict matches exact same disjoint rule
        assertThat(svc.explainWorkerConflict(
                workerId,
                targetMonday.atTime(14, 0).atZone(IST).toInstant(),
                targetMonday.atTime(15, 0).atZone(IST).toInstant(),
                0, null, null)).isPresent();
        assertThat(svc.explainWorkerConflict(
                workerId,
                targetMonday.atTime(17, 0).atZone(IST).toInstant(),
                targetMonday.atTime(18, 0).atZone(IST).toInstant(),
                0, null, null)).isEmpty();

        // 4. Clearing date saves isAvailable=false sentinel so Customer sees 0 open slots (does NOT fall back to weekly Mon-Sat 08-20)
        savedRows.clear();
        DateAvailabilityResponse cleared = svc.saveWorkerDateAvailability(workerId, targetMonday, null, "Asia/Kolkata", List.of());
        assertThat(cleared.getIsExplicitlyCleared()).isTrue();
        assertThat(savedRows).hasSize(1);
        assertThat(savedRows.get(0).getIsAvailable()).isFalse();

        when(dateSlotRepo.findForWorkersInDateRange(anyCollection(), eq(targetMonday), eq(targetMonday))).thenReturn(savedRows);
        when(dateSlotRepo.findByWorker_WorkerIdAndSlotDateOrderByStartTimeAsc(workerId, targetMonday)).thenReturn(savedRows);
        List<AvailableSlotDto> afterClear = svc.getAvailableTimeSlots(targetMonday, serviceId, null, "500072", 60);
        assertThat(afterClear).isEmpty();
        assertThat(svc.explainWorkerConflict(
                workerId,
                targetMonday.atTime(9, 0).atZone(IST).toInstant(),
                targetMonday.atTime(10, 0).atZone(IST).toInstant(),
                0, null, null)).isPresent();
    }
}
