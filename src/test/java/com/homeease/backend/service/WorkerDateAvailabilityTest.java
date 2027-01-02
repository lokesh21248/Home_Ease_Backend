package com.homeease.backend.service;

import com.homeease.backend.dto.BookingDto.AvailableSlotDto;
import com.homeease.backend.dto.WorkerDto.*;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WorkerDateAvailabilityTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Mock private WorkerAvailabilityRepository availabilityRepository;
    @Mock private WorkerTimeOffRepository timeOffRepository;
    @Mock private BookingSlotRepository slotRepository;
    @Mock private BookingRepository bookingRepository;
    @Mock private WorkerRepository workerRepository;
    @Mock private WorkerServiceLinkRepository workerServiceLinkRepository;
    @Mock private WorkerDateAvailabilitySlotRepository dateSlotRepository;
    @Mock private RedisTemplate<String, String> redisTemplate;
    @Mock private SetOperations<String, String> setOperations;
    @Mock private ValueOperations<String, String> valueOperations;

    private WorkerAvailabilityService service;
    private UUID workerId;
    private Worker worker;
    private LocalDate targetDate;

    @BeforeEach
    void setUp() {
        service = new WorkerAvailabilityService(
                availabilityRepository,
                timeOffRepository,
                slotRepository,
                bookingRepository,
                workerRepository,
                workerServiceLinkRepository,
                null,
                null,
                null,
                redisTemplate
        );
        service.setDateSlotRepository(dateSlotRepository);

        workerId = UUID.randomUUID();
        worker = Worker.builder()
                .workerId(workerId)
                .isVerified(true)
                .isOnline(true)
                .build();
        LocalDate candidate = LocalDate.now(IST).plusDays(3);
        targetDate = candidate.getDayOfWeek().getValue() == 7 ? candidate.plusDays(1) : candidate;

        lenient().when(redisTemplate.opsForSet()).thenReturn(setOperations);
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(valueOperations.get(anyString())).thenReturn(null);
        lenient().when(setOperations.members("calendar:index:keys")).thenReturn(Collections.emptySet());
        lenient().when(redisTemplate.scan(any(ScanOptions.class))).thenReturn(mock(Cursor.class));
        lenient().when(workerRepository.findById(workerId)).thenReturn(Optional.of(worker));
        lenient().when(workerRepository.findByIsVerifiedTrue()).thenReturn(List.of(worker));
        lenient().when(timeOffRepository.findByWorkerAndDate(eq(workerId), any())).thenReturn(Collections.emptyList());
        lenient().when(timeOffRepository.findOverlappingForWorkers(anyCollection(), any(), any()))
                .thenReturn(Collections.emptyList());
        lenient().when(bookingRepository.findActiveBookingsForWorkerConflictCheck(eq(workerId), anyList()))
                .thenReturn(Collections.emptyList());
        lenient().when(bookingRepository.findActiveBookingsForWorkersInRange(anyCollection(), any(), any(), anyList()))
                .thenReturn(Collections.emptyList());
        lenient().when(bookingRepository.countOverlappingBookings(eq(workerId), any(), any(), anyList())).thenReturn(0L);
        lenient().when(slotRepository.findActiveHoldsForWorkersOnDate(anyList(), any(), any()))
                .thenReturn(Collections.emptyList());
        lenient().when(slotRepository.findActiveHoldsForWorkersInDateRange(anyCollection(), any(), any(), any()))
                .thenReturn(Collections.emptyList());
        lenient().when(slotRepository.findOverlappingActiveHoldsForWorker(any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());
    }

    @Test
    void saveWorkerDateAvailabilityPersistsSortedWindowsAndInvalidatesCacheAfterCommit() {
        when(dateSlotRepository.save(any(WorkerDateAvailabilitySlot.class))).thenAnswer(inv -> {
            WorkerDateAvailabilitySlot saved = inv.getArgument(0);
            saved.setSlotAvailId(UUID.randomUUID());
            saved.setUpdatedAt(Instant.now());
            return saved;
        });

        TransactionSynchronizationManager.initSynchronization();
        try {
            DateAvailabilityResponse res = service.saveWorkerDateAvailability(
                    workerId,
                    targetDate,
                    null,
                    "Asia/Kolkata",
                    List.of(
                            TimeWindowDto.builder().startTime("14:00").endTime("16:00").build(),
                            TimeWindowDto.builder().startTime("08:00").endTime("10:00").build()
                    )
            );

            assertThat(res.getDate()).isEqualTo(targetDate.toString());
            assertThat(res.getIsExplicitlyCleared()).isFalse();
            assertThat(res.getDateAvailabilityId()).isNotNull();
            assertThat(res.getSlots()).extracting(TimeWindowDto::getStartTime)
                    .containsExactly("08:00", "14:00");

            // Cache must NOT be touched inside active transaction
            verify(redisTemplate, never()).delete(anyString());

            // Simulate commit
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCommit();
            }
            verify(redisTemplate).delete("calendar:index:keys");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void saveWorkerDateAvailabilityRejectsInvalidWindow() {
        assertThatThrownBy(() -> service.saveWorkerDateAvailability(
                workerId,
                targetDate,
                null,
                "Asia/Kolkata",
                List.of(TimeWindowDto.builder().startTime("14:00").endTime("12:00").build())
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("startTime");
    }

    @Test
    void availableSlotsAndConflictCheckHonorPerDateOverrideAndClearedDate() {
        // Override worker to ONLY 10:00-12:00 on targetDate (even though recurring weekly shift is 08:00-20:00)
        WorkerDateAvailabilitySlot onlyMorning = WorkerDateAvailabilitySlot.builder()
                .worker(worker)
                .slotDate(targetDate)
                .startTime(LocalTime.of(10, 0))
                .endTime(LocalTime.of(12, 0))
                .startMinute(600)
                .endMinute(720)
                .isAvailable(true)
                .build();
        when(dateSlotRepository.findForWorkersInDateRange(anyCollection(), eq(targetDate), eq(targetDate)))
                .thenReturn(List.of(onlyMorning));
        when(dateSlotRepository.findByWorker_WorkerIdAndSlotDateOrderByStartTimeAsc(workerId, targetDate))
                .thenReturn(List.of(onlyMorning));

        List<AvailableSlotDto> slots = service.getAvailableTimeSlots(targetDate, null, null);
        List<AvailableSlotDto> openSlots = slots.stream()
                .filter(s -> Boolean.TRUE.equals(s.getAvailable()))
                .toList();
        assertThat(openSlots).isNotEmpty();
        assertThat(openSlots).allMatch(s -> s.getStartTime().equals("10:00") || s.getStartTime().equals("11:00"));

        // Inside window -> allowed
        Instant okStart = targetDate.atTime(LocalTime.of(10, 0)).atZone(IST).toInstant();
        Instant okEnd = targetDate.atTime(LocalTime.of(11, 0)).atZone(IST).toInstant();
        assertThat(service.explainWorkerConflict(workerId, okStart, okEnd, 0, null)).isEmpty();

        // Outside window -> rejected
        Instant badStart = targetDate.atTime(LocalTime.of(15, 0)).atZone(IST).toInstant();
        Instant badEnd = targetDate.atTime(LocalTime.of(16, 0)).atZone(IST).toInstant();
        assertThat(service.explainWorkerConflict(workerId, badStart, badEnd, 0, null)).isPresent();

        // Cleared date (sentinel row with isAvailable = false) -> 0 slots & rejected
        WorkerDateAvailabilitySlot cleared = WorkerDateAvailabilitySlot.builder()
                .worker(worker)
                .slotDate(targetDate)
                .startTime(LocalTime.of(0, 0))
                .endTime(LocalTime.of(23, 59))
                .startMinute(0)
                .endMinute(1439)
                .isAvailable(false)
                .build();
        when(dateSlotRepository.findForWorkersInDateRange(anyCollection(), eq(targetDate), eq(targetDate)))
                .thenReturn(List.of(cleared));
        when(dateSlotRepository.findByWorker_WorkerIdAndSlotDateOrderByStartTimeAsc(workerId, targetDate))
                .thenReturn(List.of(cleared));

        assertThat(service.getAvailableTimeSlots(targetDate, null, null)).isEmpty();
        assertThat(service.explainWorkerConflict(workerId, okStart, okEnd, 0, null)).isPresent();
    }

    @Test
    void weeklyAndTimeOffMutationsInvalidateCalendarCache() {
        when(availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(eq(workerId), anyInt()))
                .thenReturn(Optional.empty());
        when(availabilityRepository.save(any(WorkerAvailability.class))).thenAnswer(inv -> inv.getArgument(0));
        service.saveWorkerAvailability(workerId, List.of(
                DayScheduleDto.builder()
                        .dayOfWeek(1)
                        .isAvailable(true)
                        .startTime("09:00")
                        .endTime("18:00")
                        .breakStartTime("00:00")
                        .breakEndTime("00:00")
                        .slotDurationMins(60)
                        .build()
        ));
        verify(redisTemplate, times(1)).delete("calendar:index:keys");

        when(timeOffRepository.save(any(WorkerTimeOff.class))).thenAnswer(inv -> {
            WorkerTimeOff t = inv.getArgument(0);
            t.setTimeOffId(UUID.randomUUID());
            return t;
        });
        TimeOffResponse created = service.addWorkerTimeOff(workerId, TimeOffRequest.builder()
                .startDate(targetDate)
                .endDate(targetDate)
                .reason("Leave")
                .build());
        verify(redisTemplate, times(2)).delete("calendar:index:keys");

        WorkerTimeOff entity = WorkerTimeOff.builder()
                .timeOffId(created.getTimeOffId())
                .worker(worker)
                .startDate(targetDate)
                .endDate(targetDate)
                .build();
        when(timeOffRepository.findById(created.getTimeOffId())).thenReturn(Optional.of(entity));
        service.deleteWorkerTimeOff(workerId, created.getTimeOffId());
        verify(redisTemplate, times(3)).delete("calendar:index:keys");
    }
}
