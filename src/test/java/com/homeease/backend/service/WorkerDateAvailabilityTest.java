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
    @Mock private WorkerDateAvailabilityRepository dateAvailabilityRepository;
    @Mock private RedisTemplate<String, String> redisTemplate;
    @Mock private SetOperations<String, String> setOperations;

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
        service.setDateAvailabilityRepository(dateAvailabilityRepository);

        workerId = UUID.randomUUID();
        worker = Worker.builder()
                .workerId(workerId)
                .isVerified(true)
                .isOnline(true)
                .build();
        LocalDate candidate = LocalDate.now(IST).plusDays(3);
        targetDate = candidate.getDayOfWeek().getValue() == 7 ? candidate.plusDays(1) : candidate;

        lenient().when(redisTemplate.opsForSet()).thenReturn(setOperations);
        lenient().when(setOperations.members("calendar:index:keys")).thenReturn(Collections.emptySet());
        lenient().when(redisTemplate.scan(any(ScanOptions.class))).thenReturn(mock(Cursor.class));
        lenient().when(workerRepository.findById(workerId)).thenReturn(Optional.of(worker));
        lenient().when(workerRepository.findByIsVerifiedTrue()).thenReturn(List.of(worker));
        lenient().when(timeOffRepository.findByWorkerAndDate(eq(workerId), any())).thenReturn(Collections.emptyList());
        lenient().when(bookingRepository.findActiveBookingsForWorkerConflictCheck(eq(workerId), anyList()))
                .thenReturn(Collections.emptyList());
        lenient().when(bookingRepository.countOverlappingBookings(eq(workerId), any(), any(), anyList())).thenReturn(0L);
        lenient().when(slotRepository.findActiveHoldsForWorkersOnDate(anyList(), any(), any()))
                .thenReturn(Collections.emptyList());
        lenient().when(slotRepository.findOverlappingActiveHoldsForWorker(any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());
    }

    @Test
    void saveWorkerDateAvailabilityPersistsSortedWindowsAndInvalidatesCacheAfterCommit() {
        when(dateAvailabilityRepository.findByWorker_WorkerIdAndAvailabilityDate(workerId, targetDate))
                .thenReturn(Optional.empty());
        when(dateAvailabilityRepository.save(any(WorkerDateAvailability.class))).thenAnswer(inv -> {
            WorkerDateAvailability saved = inv.getArgument(0);
            saved.setDateAvailabilityId(UUID.randomUUID());
            return saved;
        });

        TransactionSynchronizationManager.initSynchronization();
        try {
            DateAvailabilityResponse res = service.saveWorkerDateAvailability(
                    workerId,
                    targetDate,
                    DateAvailabilityRequest.builder()
                            .date(targetDate.toString())
                            .slots(List.of(
                                    DateSlotWindowDto.builder().startTime("14:00").endTime("16:00").build(),
                                    DateSlotWindowDto.builder().startTime("08:00").endTime("10:00").build()
                            ))
                            .build()
            );

            assertThat(res.getDate()).isEqualTo(targetDate.toString());
            assertThat(res.getIsExplicitlyCleared()).isFalse();
            assertThat(res.getSlots()).extracting(DateSlotWindowDto::getStartTime)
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
                DateAvailabilityRequest.builder()
                        .slots(List.of(DateSlotWindowDto.builder().startTime("14:00").endTime("12:00").build()))
                        .build()
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("startTime");
    }

    @Test
    void availableSlotsAndConflictCheckHonorPerDateOverrideAndClearedDate() {
        // Override worker to ONLY 10:00-12:00 on targetDate (even though recurring weekly shift is 08:00-20:00)
        WorkerDateAvailability onlyMorning = WorkerDateAvailability.builder()
                .worker(worker)
                .availabilityDate(targetDate)
                .isExplicitlyCleared(false)
                .slotsJson("[{\"startTime\":\"10:00\",\"endTime\":\"12:00\"}]")
                .build();
        when(dateAvailabilityRepository.findByWorker_WorkerIdInAndAvailabilityDate(anyList(), eq(targetDate)))
                .thenReturn(List.of(onlyMorning));
        when(dateAvailabilityRepository.findByWorker_WorkerIdAndAvailabilityDate(workerId, targetDate))
                .thenReturn(Optional.of(onlyMorning));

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

        // Cleared date -> 0 slots & rejected
        WorkerDateAvailability cleared = WorkerDateAvailability.builder()
                .worker(worker)
                .availabilityDate(targetDate)
                .isExplicitlyCleared(true)
                .slotsJson("[]")
                .build();
        when(dateAvailabilityRepository.findByWorker_WorkerIdInAndAvailabilityDate(anyList(), eq(targetDate)))
                .thenReturn(List.of(cleared));
        when(dateAvailabilityRepository.findByWorker_WorkerIdAndAvailabilityDate(workerId, targetDate))
                .thenReturn(Optional.of(cleared));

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
