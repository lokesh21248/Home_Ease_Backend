package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingDto.AvailableDateDto;
import com.homeease.backend.dto.BookingDto.AvailableSlotDto;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus;
import com.homeease.backend.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScheduledDatePerformanceAndCachingTest {

    private WorkerAvailabilityRepository availabilityRepo;
    private WorkerTimeOffRepository timeOffRepo;
    private BookingSlotRepository slotRepo;
    private BookingRepository bookingRepo;
    private WorkerRepository workerRepo;
    private WorkerServiceLinkRepository linkRepo;
    private BusinessWorkingHoursRepository hoursRepo;
    private CalendarDateOverrideRepository overrideRepo;
    private BookingSettingsRepository settingsRepo;
    private WorkerServiceEligibilityRepository eligibilityRepo;
    private ServiceRepository serviceRepo;
    private RedisTemplate<String, String> redisTemplate;
    private ValueOperations<String, String> valueOps;
    private SetOperations<String, String> setOps;

    private WorkerAvailabilityService service;
    private UUID serviceId;
    private UUID workerId;
    private Worker worker;
    private ServiceEntity serviceEntity;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        availabilityRepo = mock(WorkerAvailabilityRepository.class);
        timeOffRepo = mock(WorkerTimeOffRepository.class);
        slotRepo = mock(BookingSlotRepository.class);
        bookingRepo = mock(BookingRepository.class);
        workerRepo = mock(WorkerRepository.class);
        linkRepo = mock(WorkerServiceLinkRepository.class);
        hoursRepo = mock(BusinessWorkingHoursRepository.class);
        overrideRepo = mock(CalendarDateOverrideRepository.class);
        settingsRepo = mock(BookingSettingsRepository.class);
        eligibilityRepo = mock(WorkerServiceEligibilityRepository.class);
        serviceRepo = mock(ServiceRepository.class);
        redisTemplate = mock(RedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        setOps = mock(SetOperations.class);

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);

        service = new WorkerAvailabilityService(
                availabilityRepo, timeOffRepo, slotRepo, bookingRepo, workerRepo, linkRepo,
                hoursRepo, overrideRepo, settingsRepo, redisTemplate);
        ReflectionTestUtils.setField(service, "eligibilityRepository", eligibilityRepo);
        ReflectionTestUtils.setField(service, "serviceRepository", serviceRepo);
        ReflectionTestUtils.setField(service, "objectMapper", new ObjectMapper());

        serviceId = UUID.randomUUID();
        workerId = UUID.randomUUID();
        worker = Worker.builder().workerId(workerId).isVerified(true).isOnline(true).build();
        serviceEntity = ServiceEntity.builder()
                .serviceId(serviceId)
                .name("AC Service & Repair")
                .defaultDurationMinutes(60)
                .durationIntervalMinutes(60)
                .bufferDurationMinutes(15)
                .minNoticeMinutes(30)
                .advanceBookingDays(14)
                .build();

        when(serviceRepo.findById(serviceId)).thenReturn(Optional.of(serviceEntity));
        when(settingsRepo.findByService_ServiceId(serviceId)).thenReturn(Optional.empty());
        when(settingsRepo.findByServiceIsNull()).thenReturn(Optional.of(
                BookingSettings.builder()
                        .slotDurationMins(60)
                        .bufferDurationMins(15)
                        .advanceBookingDays(14)
                        .minBookingNoticeMins(30)
                        .maxBookingCapacityPerSlot(10)
                        .build()));

        when(hoursRepo.findByServiceIsNullOrderByDayOfWeekAsc()).thenReturn(List.of(
                BusinessWorkingHours.builder().dayOfWeek(1).isOpen(true).openTime(LocalTime.of(9, 0)).closeTime(LocalTime.of(13, 0)).build(),
                BusinessWorkingHours.builder().dayOfWeek(2).isOpen(true).openTime(LocalTime.of(9, 0)).closeTime(LocalTime.of(13, 0)).build(),
                BusinessWorkingHours.builder().dayOfWeek(3).isOpen(true).openTime(LocalTime.of(9, 0)).closeTime(LocalTime.of(13, 0)).build(),
                BusinessWorkingHours.builder().dayOfWeek(4).isOpen(true).openTime(LocalTime.of(9, 0)).closeTime(LocalTime.of(13, 0)).build(),
                BusinessWorkingHours.builder().dayOfWeek(5).isOpen(true).openTime(LocalTime.of(9, 0)).closeTime(LocalTime.of(13, 0)).build(),
                BusinessWorkingHours.builder().dayOfWeek(6).isOpen(true).openTime(LocalTime.of(9, 0)).closeTime(LocalTime.of(13, 0)).build(),
                BusinessWorkingHours.builder().dayOfWeek(7).isOpen(false).openTime(LocalTime.of(9, 0)).closeTime(LocalTime.of(13, 0)).build()
        ));
        when(hoursRepo.findByService_ServiceIdOrderByDayOfWeekAsc(serviceId)).thenReturn(Collections.emptyList());

        WorkerServiceEligibility eligibility = WorkerServiceEligibility.builder()
                .worker(worker)
                .service(serviceEntity)
                .approvalStatus(WorkerEligibilityApprovalStatus.APPROVED)
                .build();
        when(eligibilityRepo.findByService_ServiceIdOrderByUpdatedAtDesc(serviceId)).thenReturn(List.of(eligibility));
        when(workerRepo.findVerifiedActiveWorkersForService(eq(serviceId), any())).thenReturn(List.of(worker));
        when(linkRepo.findWorkerIdsByServiceId(serviceId)).thenReturn(List.of(workerId));
    }

    @Test
    void getAvailableDates_batchesAll14DaysOnce_andSkipsIdleCountQueries_andPreservesLeaveAndOverrides() {
        LocalDate today = LocalDate.now(WorkerAvailabilityService.IST_ZONE);
        LocalDate leaveDay = today.plusDays(2);
        LocalDate holidayDay = today.plusDays(4);
        LocalDate bookedDay = today.plusDays(1);

        when(overrideRepo.findApplicableOverridesInRange(eq(serviceId), eq(today), eq(today.plusDays(13))))
                .thenReturn(List.of(CalendarDateOverride.builder()
                        .overrideDate(holidayDay)
                        .isClosed(true)
                        .reason("Holiday")
                        .build()));

        when(availabilityRepo.findByWorker_WorkerIdIn(anyCollection())).thenReturn(Collections.emptyList());
        when(timeOffRepo.findOverlappingForWorkers(anyCollection(), eq(today), eq(today.plusDays(13))))
                .thenReturn(List.of(WorkerTimeOff.builder()
                        .worker(worker)
                        .startDate(leaveDay)
                        .endDate(leaveDay)
                        .reason("Leave")
                        .build()));

        // One booked slot (09:00-10:00) on bookedDay + one active hold (11:00-12:00) on bookedDay
        Instant bStart = bookedDay.atTime(9, 0).atZone(WorkerAvailabilityService.IST_ZONE).toInstant();
        Instant bEnd = bookedDay.atTime(10, 0).atZone(WorkerAvailabilityService.IST_ZONE).toInstant();
        when(bookingRepo.findActiveBookingsForWorkersConflictCheck(anyCollection(), anyCollection()))
                .thenReturn(List.of(Booking.builder()
                        .bookingId(UUID.randomUUID())
                        .worker(worker)
                        .status(BookingStage.CONFIRMED)
                        .scheduledAt(bStart)
                        .scheduledEndAt(bEnd)
                        .workerBufferMinutesSnapshot(15)
                        .build()));

        Instant hStart = bookedDay.atTime(11, 0).atZone(WorkerAvailabilityService.IST_ZONE).toInstant();
        Instant hEnd = bookedDay.atTime(12, 0).atZone(WorkerAvailabilityService.IST_ZONE).toInstant();
        when(slotRepo.findActiveHoldsForWorkersInDateRange(anyList(), eq(today), eq(today.plusDays(13)), any()))
                .thenReturn(List.of(BookingSlot.builder()
                        .slotId(UUID.randomUUID())
                        .worker(worker)
                        .slotDate(bookedDay)
                        .status("RESERVED")
                        .startTimestamp(hStart)
                        .endTimestamp(hEnd)
                        .lockedUntil(Instant.now().plusSeconds(600))
                        .build()));

        List<AvailableDateDto> dates = service.getAvailableDates(serviceId, null, 14, 60);

        assertThat(dates).hasSize(14);
        // Leave day and holiday override must be unavailable
        assertThat(dates.get(2).getAvailable()).isFalse();
        assertThat(dates.get(2).getAvailableSlotsCount()).isZero();
        assertThat(dates.get(4).getAvailable()).isFalse();
        assertThat(dates.get(4).getAvailableSlotsCount()).isZero();

        // Booked day (if not Sunday): 09:00-10:00 booking (+15m buf -> 10:15) blocks 09:00 & 10:00;
        // 11:00-12:00 hold (+15m buf -> 12:15) blocks 11:00 & 12:00 -> 0 slots open within 09:00-13:00!
        // Widening to 13:00-14:00 would leave 1 slot open.
        if (bookedDay.getDayOfWeek().getValue() <= 6) {
            assertThat(dates.get(1).getAvailable()).isFalse();
            assertThat(dates.get(1).getAvailableSlotsCount()).isZero();
        }
        // An unaffected weekday (e.g. day 3 if not Sunday/leave/holiday) stays open with 4 slots.
        LocalDate openDay = today.plusDays(3);
        if (openDay.getDayOfWeek().getValue() <= 6) {
            assertThat(dates.get(3).getAvailable()).isTrue();
            assertThat(dates.get(3).getAvailableSlotsCount()).isEqualTo(4);
        }

        // Strict query-count verification: each batched repository called AT MOST ONCE across 14 days
        verify(overrideRepo, times(1)).findApplicableOverridesInRange(eq(serviceId), eq(today), eq(today.plusDays(13)));
        verify(hoursRepo, times(1)).findByServiceIsNullOrderByDayOfWeekAsc();
        verify(hoursRepo, times(1)).findByService_ServiceIdOrderByDayOfWeekAsc(serviceId);
        verify(eligibilityRepo, times(1)).findByService_ServiceIdOrderByUpdatedAtDesc(serviceId);
        verify(availabilityRepo, times(1)).findByWorker_WorkerIdIn(anyCollection());
        verify(timeOffRepo, times(1)).findOverlappingForWorkers(anyCollection(), eq(today), eq(today.plusDays(13)));
        verify(bookingRepo, times(1)).findActiveBookingsForWorkersConflictCheck(anyCollection(), anyCollection());
        verify(slotRepo, times(1)).findActiveHoldsForWorkersInDateRange(anyList(), eq(today), eq(today.plusDays(13)), any());

        // Zero N+1 per-day / per-worker / per-slot queries!
        verify(overrideRepo, never()).findApplicableOverrides(any(), any());
        verify(availabilityRepo, never()).findByWorker_WorkerIdAndDayOfWeek(any(), anyInt());
        verify(timeOffRepo, never()).findByWorkerAndDate(any(), any());
        verify(bookingRepo, never()).findActiveBookingsForWorkerConflictCheck(any(), anyCollection());
        verify(bookingRepo, never()).countOverlappingBookings(any(), any(), any(), anyCollection());
        verify(eligibilityRepo, never()).findByWorker_WorkerIdAndService_ServiceId(any(), any());
        verify(linkRepo, never()).existsByWorkerIdAndServiceId(any(), any());

        // Cached in Redis and tracked for instant invalidation
        verify(valueOps, times(1)).set(startsWith("calendar:dates:"), anyString(), eq(60L), any());
        verify(setOps, times(1)).add(eq("calendar:index:keys"), startsWith("calendar:dates:"));
    }

    @Test
    void getAvailableDates_cacheHit_runsZeroDatabaseQueries() throws Exception {
        String cachedJson = new ObjectMapper().writeValueAsString(List.of(
                AvailableDateDto.builder().date("2026-12-31").dayName("THU").monthName("DEC").dayOfMonth(31).available(true).availableSlotsCount(4).build()
        ));
        when(valueOps.get(startsWith("calendar:dates:"))).thenReturn(cachedJson);

        List<AvailableDateDto> result = service.getAvailableDates(serviceId, null, 14, 60);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).getAvailableSlotsCount()).isEqualTo(4);
        verifyNoInteractions(overrideRepo, hoursRepo, eligibilityRepo, availabilityRepo, timeOffRepo, bookingRepo, slotRepo);
    }

    @Test
    void getAvailableDates_redisFailure_fallsBackGracefullyAndReportsZeroEligibleWorkers() {
        when(valueOps.get(anyString())).thenThrow(new RuntimeException("Redis timeout"));
        when(eligibilityRepo.findByService_ServiceIdOrderByUpdatedAtDesc(serviceId)).thenReturn(Collections.emptyList());
        when(workerRepo.findVerifiedActiveWorkersForService(eq(serviceId), any())).thenReturn(Collections.emptyList());
        when(overrideRepo.findApplicableOverridesInRange(any(), any(), any())).thenReturn(Collections.emptyList());

        List<AvailableDateDto> result = service.getAvailableDates(serviceId, null, 5, 60);

        assertThat(result).hasSize(5);
        assertThat(result).allMatch(d -> Boolean.FALSE.equals(d.getAvailable()) && d.getAvailableSlotsCount() == 0);
        verifyNoInteractions(availabilityRepo, timeOffRepo, bookingRepo, slotRepo);
    }

    @Test
    void getAvailableTimeSlots_skipsIdleCountQueries_andUsesRedisCache() throws Exception {
        LocalDate tomorrow = LocalDate.now(WorkerAvailabilityService.IST_ZONE).plusDays(1);
        if (tomorrow.getDayOfWeek().getValue() == 7) tomorrow = tomorrow.plusDays(1);

        when(overrideRepo.findApplicableOverridesInRange(eq(serviceId), eq(tomorrow), eq(tomorrow))).thenReturn(Collections.emptyList());
        when(availabilityRepo.findByWorker_WorkerIdIn(anyCollection())).thenReturn(Collections.emptyList());
        when(timeOffRepo.findOverlappingForWorkers(anyCollection(), eq(tomorrow), eq(tomorrow))).thenReturn(Collections.emptyList());
        when(bookingRepo.findActiveBookingsForWorkersConflictCheck(anyCollection(), anyCollection())).thenReturn(Collections.emptyList());
        when(slotRepo.findActiveHoldsForWorkersInDateRange(anyList(), eq(tomorrow), eq(tomorrow), any())).thenReturn(Collections.emptyList());

        List<AvailableSlotDto> slots = service.getAvailableTimeSlots(tomorrow, serviceId, null, null, 60);

        assertThat(slots).hasSize(4); // 09:00, 10:00, 11:00, 12:00
        assertThat(slots).allMatch(s -> Boolean.TRUE.equals(s.getAvailable()) && s.getAvailableWorkersCount() == 1);
        verify(bookingRepo, never()).countOverlappingBookings(any(), any(), any(), anyCollection());
        verify(valueOps, times(1)).set(startsWith("calendar:slots:"), anyString(), eq(45L), any());
    }
}
