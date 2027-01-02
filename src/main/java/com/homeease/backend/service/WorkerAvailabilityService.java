package com.homeease.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingDto.AvailableDateDto;
import com.homeease.backend.dto.BookingDto.AvailableSlotDto;
import com.homeease.backend.dto.WorkerDto.*;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
public class WorkerAvailabilityService {

    private static final Logger logger = LoggerFactory.getLogger(WorkerAvailabilityService.class);
    public static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("hh:mm a");
    private static final DateTimeFormatter TIME_24_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");
    private static final String CALENDAR_INDEX_KEY = "calendar:index:keys";
    private static final long CALENDAR_DATES_CACHE_TTL_SECONDS = 60;
    private static final long CALENDAR_SLOTS_CACHE_TTL_SECONDS = 45;
    private static final ObjectMapper FALLBACK_OBJECT_MAPPER = new ObjectMapper();

    private static final List<BookingStage> ACTIVE_STAGES = List.of(
            BookingStage.CONFIRMED,
            BookingStage.ACCEPTED,
            BookingStage.ON_THE_WAY,
            BookingStage.ARRIVED,
            BookingStage.IN_PROGRESS
    );

    private static final String[] DAY_NAMES = {
            "", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"
    };

    private final WorkerAvailabilityRepository availabilityRepository;
    private final WorkerTimeOffRepository timeOffRepository;
    private final BookingSlotRepository slotRepository;
    private final BookingRepository bookingRepository;
    private final WorkerRepository workerRepository;
    private final WorkerServiceLinkRepository workerServiceLinkRepository;
    private final BusinessWorkingHoursRepository workingHoursRepository;
    private final CalendarDateOverrideRepository overrideRepository;
    private final BookingSettingsRepository bookingSettingsRepository;
    private final org.springframework.data.redis.core.RedisTemplate<String, String> redisTemplate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SubServiceRepository subServiceRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceRepository serviceRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkerServiceEligibilityRepository eligibilityRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceDurationRepository serviceDurationRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkerDateAvailabilitySlotRepository dateSlotRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectMapper objectMapper;

    public void setDateSlotRepository(WorkerDateAvailabilitySlotRepository dateSlotRepository) {
        this.dateSlotRepository = dateSlotRepository;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public WorkerAvailabilityService(WorkerAvailabilityRepository availabilityRepository,
                                     WorkerTimeOffRepository timeOffRepository,
                                     BookingSlotRepository slotRepository,
                                     BookingRepository bookingRepository,
                                     WorkerRepository workerRepository,
                                     WorkerServiceLinkRepository workerServiceLinkRepository,
                                     BusinessWorkingHoursRepository workingHoursRepository,
                                     CalendarDateOverrideRepository overrideRepository,
                                     BookingSettingsRepository bookingSettingsRepository,
                                     org.springframework.data.redis.core.RedisTemplate<String, String> redisTemplate) {
        this.availabilityRepository = availabilityRepository;
        this.timeOffRepository = timeOffRepository;
        this.slotRepository = slotRepository;
        this.bookingRepository = bookingRepository;
        this.workerRepository = workerRepository;
        this.workerServiceLinkRepository = workerServiceLinkRepository;
        this.workingHoursRepository = workingHoursRepository;
        this.overrideRepository = overrideRepository;
        this.bookingSettingsRepository = bookingSettingsRepository;
        this.redisTemplate = redisTemplate;
    }

    // Overloaded constructor for unit test backward-compatibility
    public WorkerAvailabilityService(WorkerAvailabilityRepository availabilityRepository,
                                     WorkerTimeOffRepository timeOffRepository,
                                     BookingSlotRepository slotRepository,
                                     BookingRepository bookingRepository,
                                     WorkerRepository workerRepository,
                                     WorkerServiceLinkRepository workerServiceLinkRepository) {
        this(availabilityRepository, timeOffRepository, slotRepository, bookingRepository,
             workerRepository, workerServiceLinkRepository, null, null, null, null);
    }

    /**
     * Retrieve weekly availability for a worker.
     * If worker has no entries saved yet, returns default Monday-Saturday schedule.
     */
    @Transactional(readOnly = true)
    public List<DayScheduleDto> getWorkerAvailability(UUID workerId) {
        List<WorkerAvailability> existing = availabilityRepository.findByWorker_WorkerIdOrderByDayOfWeekAsc(workerId);
        Map<Integer, WorkerAvailability> byDay = new HashMap<>();
        for (WorkerAvailability wa : existing) {
            byDay.put(wa.getDayOfWeek(), wa);
        }

        List<DayScheduleDto> result = new ArrayList<>();
        for (int day = 1; day <= 7; day++) {
            WorkerAvailability wa = byDay.get(day);
            if (wa != null) {
                result.add(DayScheduleDto.builder()
                        .dayOfWeek(day)
                        .dayName(DAY_NAMES[day])
                        .isAvailable(wa.getIsAvailable())
                        .startTime(wa.getStartTime() != null ? wa.getStartTime().format(TIME_24_FORMATTER) : "08:00")
                        .endTime(wa.getEndTime() != null ? wa.getEndTime().format(TIME_24_FORMATTER) : "20:00")
                        .breakStartTime(wa.getBreakStartTime() != null ? wa.getBreakStartTime().format(TIME_24_FORMATTER) : null)
                        .breakEndTime(wa.getBreakEndTime() != null ? wa.getBreakEndTime().format(TIME_24_FORMATTER) : null)
                        .slotDurationMins(wa.getSlotDurationMins())
                        .build());
            } else {
                // Default fallback: Mon-Sat available (08:00 - 20:00), Sun off
                boolean defaultAvailable = day <= 6;
                result.add(DayScheduleDto.builder()
                        .dayOfWeek(day)
                        .dayName(DAY_NAMES[day])
                        .isAvailable(defaultAvailable)
                        .startTime("08:00")
                        .endTime("20:00")
                        .breakStartTime("13:00")
                        .breakEndTime("14:00")
                        .slotDurationMins(60)
                        .build());
            }
        }
        return result;
    }

    /**
     * Persist weekly schedule changes.
     */
    @Transactional
    public List<DayScheduleDto> saveWorkerAvailability(UUID workerId, List<DayScheduleDto> scheduleList) {
        Worker worker = workerRepository.findById(workerId)
                .orElseThrow(() -> new ResourceNotFoundException("Worker not found: " + workerId));

        for (DayScheduleDto dto : scheduleList) {
            if (dto == null || dto.getDayOfWeek() == null || dto.getDayOfWeek() < 1 || dto.getDayOfWeek() > 7) {
                throw new IllegalArgumentException("dayOfWeek must be between 1 (Monday) and 7 (Sunday).");
            }

            boolean isAvail = Boolean.TRUE.equals(dto.getIsAvailable());
            LocalTime start = parseTimeStrict(dto.getStartTime(), LocalTime.of(8, 0), "startTime");
            LocalTime end = parseTimeStrict(dto.getEndTime(), LocalTime.of(20, 0), "endTime");
            if (isAvail && !end.isAfter(start)) {
                throw new IllegalArgumentException(
                        "End time must be after start time for " + DAY_NAMES[dto.getDayOfWeek()] + ".");
            }

            boolean hasBreakStart = dto.getBreakStartTime() != null && !dto.getBreakStartTime().isBlank();
            boolean hasBreakEnd = dto.getBreakEndTime() != null && !dto.getBreakEndTime().isBlank();
            LocalTime breakStart = null;
            LocalTime breakEnd = null;
            if (hasBreakStart != hasBreakEnd) {
                throw new IllegalArgumentException(
                        "Both breakStartTime and breakEndTime must be provided together (or both left blank to clear the break).");
            }
            if (hasBreakStart) {
                breakStart = parseTimeStrict(dto.getBreakStartTime(), null, "breakStartTime");
                breakEnd = parseTimeStrict(dto.getBreakEndTime(), null, "breakEndTime");
                if (!breakEnd.isAfter(breakStart)) {
                    throw new IllegalArgumentException(
                            "Break end time must be after break start time for " + DAY_NAMES[dto.getDayOfWeek()] + ".");
                }
                if (isAvail && (breakStart.isBefore(start) || breakEnd.isAfter(end))) {
                    throw new IllegalArgumentException(
                            "Break window must fall within working hours for " + DAY_NAMES[dto.getDayOfWeek()] + ".");
                }
            }

            int slotDuration = dto.getSlotDurationMins() != null ? dto.getSlotDurationMins() : 60;
            if (slotDuration < 15 || slotDuration > 240) {
                throw new IllegalArgumentException("slotDurationMins must be between 15 and 240.");
            }

            WorkerAvailability wa = availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(workerId, dto.getDayOfWeek())
                    .orElseGet(() -> WorkerAvailability.builder()
                            .worker(worker)
                            .dayOfWeek(dto.getDayOfWeek())
                            .build());

            wa.setIsAvailable(isAvail);
            wa.setStartTime(start);
            wa.setEndTime(end);
            wa.setBreakStartTime(breakStart);
            wa.setBreakEndTime(breakEnd);
            wa.setSlotDurationMins(slotDuration);

            availabilityRepository.save(wa);
        }

        scheduleCalendarCacheInvalidation();
        return getWorkerAvailability(workerId);
    }

    /**
     * Fetch worker's explicit per-date availability slots (Morning / Afternoon / Evening windows)
     * across [startDate, endDate] in Asia/Kolkata.
     */
    @Transactional(readOnly = true)
    public List<DateAvailabilityResponse> getWorkerDateAvailability(UUID workerId, LocalDate startDate, LocalDate endDate) {
        if (dateSlotRepository == null || workerId == null) {
            return Collections.emptyList();
        }
        LocalDate effectiveStart = startDate != null ? startDate : LocalDate.now(IST_ZONE);
        LocalDate effectiveEnd = (endDate != null && !endDate.isBefore(effectiveStart)) ? endDate : effectiveStart.plusDays(13);
        List<WorkerDateAvailabilitySlot> rows =
                dateSlotRepository.findByWorker_WorkerIdAndSlotDateBetweenOrderBySlotDateAscStartTimeAsc(
                        workerId, effectiveStart, effectiveEnd);
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }
        Map<LocalDate, List<WorkerDateAvailabilitySlot>> byDate = new LinkedHashMap<>();
        for (WorkerDateAvailabilitySlot row : rows) {
            if (row == null || row.getSlotDate() == null) continue;
            byDate.computeIfAbsent(row.getSlotDate(), k -> new ArrayList<>()).add(row);
        }
        List<DateAvailabilityResponse> result = new ArrayList<>(byDate.size());
        for (Map.Entry<LocalDate, List<WorkerDateAvailabilitySlot>> entry : byDate.entrySet()) {
            List<WorkerDateAvailabilitySlot> dateRows = entry.getValue();
            List<TimeWindowDto> activeSlots = dateRows.stream()
                    .filter(r -> Boolean.TRUE.equals(r.getIsAvailable()))
                    .map(r -> TimeWindowDto.builder()
                            .startTime(r.getStartTime().format(TIME_24_FORMATTER))
                            .endTime(r.getEndTime().format(TIME_24_FORMATTER))
                            .build())
                    .toList();
            WorkerDateAvailabilitySlot first = dateRows.get(0);
            result.add(DateAvailabilityResponse.builder()
                    .dateAvailabilityId(first.getSlotAvailId())
                    .date(entry.getKey().toString())
                    .serviceId(first.getServiceId())
                    .timezone(first.getTimezone() != null ? first.getTimezone() : IST_ZONE.getId())
                    .isExplicitlyCleared(activeSlots.isEmpty())
                    .slots(activeSlots)
                    .updatedAt(first.getUpdatedAt())
                    .build());
        }
        return result;
    }

    /**
     * Atomically persist worker's exact per-date Morning / Afternoon / Evening slot windows.
     * Prevents duplicates, overlaps, past dates, and removing slots that hold active confirmed bookings.
     * Passing an empty slot list explicitly marks the date unavailable (does not silently fall back to weekly hours).
     */
    @Transactional
    public DateAvailabilityResponse saveWorkerDateAvailability(UUID workerId,
                                                               LocalDate date,
                                                               UUID serviceId,
                                                               String timezone,
                                                               List<TimeWindowDto> rawSlots) {
        if (dateSlotRepository == null) {
            throw new IllegalStateException("Per-date worker availability repository is not configured.");
        }
        if (date == null) {
            throw new IllegalArgumentException("date is required.");
        }
        LocalDate todayIst = LocalDate.now(IST_ZONE);
        if (date.isBefore(todayIst)) {
            throw new IllegalArgumentException("Cannot modify availability for a past date: " + date);
        }
        Worker worker = workerRepository.findById(workerId)
                .orElseThrow(() -> new ResourceNotFoundException("Worker not found: " + workerId));

        String effectiveTz = (timezone != null && !timezone.isBlank()) ? timezone.trim() : IST_ZONE.getId();
        try {
            ZoneId.of(effectiveTz);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid timezone: " + effectiveTz);
        }

        // Validate, deduplicate, sort, and reject overlapping slot windows
        TreeMap<LocalTime, LocalTime> normalized = new TreeMap<>();
        if (rawSlots != null) {
            for (TimeWindowDto w : rawSlots) {
                if (w == null) continue;
                LocalTime start = parseTimeStrict(w.getStartTime(), null, "startTime");
                LocalTime end = parseTimeStrict(w.getEndTime(), null, "endTime");
                if (start == null || end == null) {
                    throw new IllegalArgumentException("Both startTime and endTime (HH:mm) are required for each slot.");
                }
                if (!end.isAfter(start)) {
                    throw new IllegalArgumentException("Slot endTime (" + end + ") must be after startTime (" + start + ").");
                }
                LocalTime existingEnd = normalized.get(start);
                if (existingEnd != null && !existingEnd.equals(end)) {
                    throw new IllegalArgumentException("Overlapping availability slots starting at " + start + ".");
                }
                normalized.put(start, end);
            }
        }

        List<LocalTime[]> ordered = new ArrayList<>(normalized.size());
        LocalTime prevEnd = null;
        for (Map.Entry<LocalTime, LocalTime> e : normalized.entrySet()) {
            if (prevEnd != null && e.getKey().isBefore(prevEnd)) {
                throw new IllegalArgumentException(
                        "Overlapping availability slots: " + e.getKey() + " starts before previous slot ends at " + prevEnd + ".");
            }
            ordered.add(new LocalTime[]{e.getKey(), e.getValue()});
            prevEnd = e.getValue();
        }

        // Prevent removing time windows that already have active confirmed bookings on this date
        List<LocalTime[]> mergedNewWindows = mergeTimeRanges(ordered);
        if (bookingRepository != null) {
            List<Booking> activeBookings = bookingRepository.findActiveBookingsForWorkerConflictCheck(workerId, ACTIVE_STAGES);
            if (activeBookings != null && !activeBookings.isEmpty()) {
                Instant now = Instant.now();
                for (Booking b : activeBookings) {
                    if (b == null || b.getScheduledAt() == null || WorkerBusyRules.isAbandoned(b, now)) continue;
                    LocalDate bDate = b.getScheduledAt().atZone(IST_ZONE).toLocalDate();
                    if (!date.equals(bDate)) continue;
                    LocalTime bStart = b.getScheduledAt().atZone(IST_ZONE).toLocalTime();
                    Instant bEndInst = b.getScheduledEndAt() != null
                            ? b.getScheduledEndAt()
                            : b.getScheduledAt().plus(Duration.ofMinutes(b.getDurationMinutes() != null ? b.getDurationMinutes() : 60));
                    LocalTime bEnd = bEndInst.atZone(IST_ZONE).toLocalTime();
                    if (!isCoveredByWindows(mergedNewWindows, bStart, bEnd)) {
                        throw new com.homeease.backend.exception.ScheduleConflictException(
                                "Cannot remove availability covering confirmed booking (" + bStart.format(TIME_24_FORMATTER)
                                        + " - " + bEnd.format(TIME_24_FORMATTER) + ") on " + date + ".");
                    }
                }
            }
        }

        // Replace existing per-date rows atomically
        dateSlotRepository.deleteByWorkerIdAndSlotDate(workerId, date);
        dateSlotRepository.flush();

        WorkerDateAvailabilitySlot firstSaved = null;
        if (ordered.isEmpty()) {
            // Sentinel row marks this date explicitly cleared (0 slots) instead of falling back to weekly hours
            firstSaved = dateSlotRepository.save(WorkerDateAvailabilitySlot.builder()
                    .worker(worker)
                    .serviceId(serviceId)
                    .slotDate(date)
                    .startTime(LocalTime.of(0, 0))
                    .endTime(LocalTime.of(23, 59))
                    .startMinute(0)
                    .endMinute(23 * 60 + 59)
                    .timezone(effectiveTz)
                    .isAvailable(false)
                    .build());
        } else {
            for (LocalTime[] pair : ordered) {
                int startMin = pair[0].getHour() * 60 + pair[0].getMinute();
                int endMin = pair[1].getHour() * 60 + pair[1].getMinute();
                WorkerDateAvailabilitySlot savedRow = dateSlotRepository.save(WorkerDateAvailabilitySlot.builder()
                        .worker(worker)
                        .serviceId(serviceId)
                        .slotDate(date)
                        .startTime(pair[0])
                        .endTime(pair[1])
                        .startMinute(startMin)
                        .endMinute(endMin)
                        .timezone(effectiveTz)
                        .isAvailable(true)
                        .build());
                if (firstSaved == null && savedRow != null) {
                    firstSaved = savedRow;
                }
            }
        }

        scheduleCalendarCacheInvalidation();

        List<TimeWindowDto> savedDtos = ordered.stream()
                .map(pair -> TimeWindowDto.builder()
                        .startTime(pair[0].format(TIME_24_FORMATTER))
                        .endTime(pair[1].format(TIME_24_FORMATTER))
                        .build())
                .toList();
        return DateAvailabilityResponse.builder()
                .dateAvailabilityId(firstSaved != null ? firstSaved.getSlotAvailId() : null)
                .date(date.toString())
                .serviceId(serviceId)
                .timezone(effectiveTz)
                .isExplicitlyCleared(savedDtos.isEmpty())
                .slots(savedDtos)
                .updatedAt(firstSaved != null && firstSaved.getUpdatedAt() != null ? firstSaved.getUpdatedAt() : Instant.now())
                .build();
    }

    private static List<LocalTime[]> mergeTimeRanges(List<LocalTime[]> sortedRanges) {
        if (sortedRanges == null || sortedRanges.isEmpty()) return Collections.emptyList();
        List<LocalTime[]> sorted = new ArrayList<>(sortedRanges);
        sorted.sort(Comparator.comparing(a -> a[0]));
        List<LocalTime[]> merged = new ArrayList<>();
        LocalTime curStart = sorted.get(0)[0];
        LocalTime curEnd = sorted.get(0)[1];
        for (int i = 1; i < sorted.size(); i++) {
            LocalTime nextStart = sorted.get(i)[0];
            LocalTime nextEnd = sorted.get(i)[1];
            if (!nextStart.isAfter(curEnd)) {
                if (nextEnd.isAfter(curEnd)) curEnd = nextEnd;
            } else {
                merged.add(new LocalTime[]{curStart, curEnd});
                curStart = nextStart;
                curEnd = nextEnd;
            }
        }
        merged.add(new LocalTime[]{curStart, curEnd});
        return merged;
    }

    private static boolean isCoveredByWindows(List<LocalTime[]> mergedWindows, LocalTime start, LocalTime end) {
        if (mergedWindows == null || mergedWindows.isEmpty() || start == null || end == null) return false;
        for (LocalTime[] w : mergedWindows) {
            if (!start.isBefore(w[0]) && !end.isAfter(w[1])) {
                return true;
            }
        }
        return false;
    }

    /**
     * Get blocked dates / time off.
     */
    @Transactional(readOnly = true)
    public List<TimeOffResponse> getWorkerTimeOff(UUID workerId) {
        return timeOffRepository.findByWorker_WorkerIdOrderByStartDateAsc(workerId).stream()
                .map(t -> TimeOffResponse.builder()
                        .timeOffId(t.getTimeOffId())
                        .startDate(t.getStartDate())
                        .endDate(t.getEndDate())
                        .reason(t.getReason())
                        .createdAt(t.getCreatedAt())
                        .build())
                .toList();
    }

    /**
     * Add blocked dates / vacation.
     */
    @Transactional
    public TimeOffResponse addWorkerTimeOff(UUID workerId, TimeOffRequest request) {
        Worker worker = workerRepository.findById(workerId)
                .orElseThrow(() -> new ResourceNotFoundException("Worker not found: " + workerId));

        if (request.getEndDate().isBefore(request.getStartDate())) {
            throw new IllegalArgumentException("End date cannot be before start date.");
        }

        WorkerTimeOff timeOff = WorkerTimeOff.builder()
                .worker(worker)
                .startDate(request.getStartDate())
                .endDate(request.getEndDate())
                .reason(request.getReason() != null ? request.getReason().trim() : "Time Off")
                .build();

        timeOff = timeOffRepository.save(timeOff);
        scheduleCalendarCacheInvalidation();

        return TimeOffResponse.builder()
                .timeOffId(timeOff.getTimeOffId())
                .startDate(timeOff.getStartDate())
                .endDate(timeOff.getEndDate())
                .reason(timeOff.getReason())
                .createdAt(timeOff.getCreatedAt())
                .build();
    }

    /**
     * Delete blocked date.
     */
    @Transactional
    public void deleteWorkerTimeOff(UUID workerId, UUID timeOffId) {
        WorkerTimeOff timeOff = timeOffRepository.findById(timeOffId)
                .orElseThrow(() -> new ResourceNotFoundException("Time-off entry not found: " + timeOffId));
        if (!timeOff.getWorker().getWorkerId().equals(workerId)) {
            throw new SecurityException("Cannot delete time-off of another worker");
        }
        timeOffRepository.delete(timeOff);
        scheduleCalendarCacheInvalidation();
    }

    public BookingSettings getEffectiveSettings(UUID serviceId) {
        if (bookingSettingsRepository == null) {
            return BookingSettings.builder()
                    .slotDurationMins(60)
                    .bufferDurationMins(15)
                    .advanceBookingDays(14)
                    .minBookingNoticeMins(30)
                    .maxBookingCapacityPerSlot(10)
                    .build();
        }
        if (serviceId != null) {
            Optional<BookingSettings> svcSetting = bookingSettingsRepository.findByService_ServiceId(serviceId);
            if (svcSetting.isPresent() && Boolean.TRUE.equals(svcSetting.get().getIsActive())) {
                return svcSetting.get();
            }
        }
        return bookingSettingsRepository.findByServiceIsNull()
                .orElseGet(() -> BookingSettings.builder()
                        .slotDurationMins(60)
                        .bufferDurationMins(15)
                        .advanceBookingDays(14)
                        .minBookingNoticeMins(30)
                        .maxBookingCapacityPerSlot(10)
                        .build());
    }

    public CalendarDateOverride getEffectiveDateOverride(UUID serviceId, LocalDate date) {
        if (overrideRepository == null) return null;
        List<CalendarDateOverride> overrides = overrideRepository.findApplicableOverrides(serviceId, date);
        return overrides.isEmpty() ? null : overrides.get(0);
    }

    public BusinessWorkingHours getEffectiveWorkingHours(UUID serviceId, int dayOfWeek) {
        if (workingHoursRepository == null) {
            return BusinessWorkingHours.builder()
                    .dayOfWeek(dayOfWeek)
                    .isOpen(dayOfWeek <= 6)
                    .openTime(LocalTime.of(8, 0))
                    .closeTime(LocalTime.of(20, 0))
                    .breakStartTime(LocalTime.of(13, 0))
                    .breakEndTime(LocalTime.of(14, 0))
                    .build();
        }
        if (serviceId != null) {
            Optional<BusinessWorkingHours> svcHours = workingHoursRepository.findByService_ServiceIdAndDayOfWeek(serviceId, dayOfWeek);
            if (svcHours.isPresent()) return svcHours.get();
        }
        return workingHoursRepository.findByServiceIsNullAndDayOfWeek(dayOfWeek)
                .orElseGet(() -> BusinessWorkingHours.builder()
                        .dayOfWeek(dayOfWeek)
                        .isOpen(dayOfWeek <= 6)
                        .openTime(LocalTime.of(8, 0))
                        .closeTime(LocalTime.of(20, 0))
                        .breakStartTime(LocalTime.of(13, 0))
                        .breakEndTime(LocalTime.of(14, 0))
                        .build());
    }

    public void scheduleCalendarCacheInvalidation() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            invalidateCalendarCache();
                        }
                    });
        } else {
            invalidateCalendarCache();
        }
    }

    public void invalidateCalendarCache() {
        if (redisTemplate != null) {
            try {
                Set<String> indexed = redisTemplate.opsForSet().members("calendar:index:keys");
                if (indexed != null && !indexed.isEmpty()) {
                    redisTemplate.delete(indexed);
                }
                redisTemplate.delete("calendar:index:keys");

                for (String pattern : List.of("calendar:*", "cache:slots:*")) {
                    org.springframework.data.redis.core.ScanOptions options =
                            org.springframework.data.redis.core.ScanOptions.scanOptions()
                                    .match(pattern)
                                    .count(200)
                                    .build();
                    Set<String> batch = new LinkedHashSet<>();
                    try (org.springframework.data.redis.core.Cursor<String> cursor = redisTemplate.scan(options)) {
                        if (cursor != null) {
                            while (cursor.hasNext()) {
                                batch.add(cursor.next());
                                if (batch.size() >= 200) {
                                    redisTemplate.delete(batch);
                                    batch.clear();
                                }
                            }
                        }
                    }
                    if (!batch.isEmpty()) {
                        redisTemplate.delete(batch);
                    }
                }
            } catch (Exception e) {
                logger.warn("Could not invalidate Redis calendar cache: {}", e.getMessage());
            }
        }
    }

    private ObjectMapper jsonMapper() {
        return objectMapper != null ? objectMapper : FALLBACK_OBJECT_MAPPER;
    }

    private <T> T readCalendarCache(String cacheKey, TypeReference<T> typeRef) {
        if (redisTemplate == null) return null;
        try {
            String cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null && !cached.isBlank()) {
                return jsonMapper().readValue(cached, typeRef);
            }
        } catch (Exception e) {
            logger.warn("Redis calendar cache read failed for key={}: {}", cacheKey, e.getMessage());
        }
        return null;
    }

    private void writeCalendarCache(String cacheKey, Object value, long ttlSeconds) {
        if (redisTemplate == null || value == null) return;
        try {
            String json = jsonMapper().writeValueAsString(value);
            redisTemplate.opsForValue().set(cacheKey, json, ttlSeconds, java.util.concurrent.TimeUnit.SECONDS);
            redisTemplate.opsForSet().add(CALENDAR_INDEX_KEY, cacheKey);
            redisTemplate.expire(CALENDAR_INDEX_KEY, Math.max(ttlSeconds * 2, 120), java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            logger.warn("Redis calendar cache write failed for key={}: {}", cacheKey, e.getMessage());
        }
    }

    private static final class AvailabilityContext {
        final ServiceEntity targetService;
        final Map<LocalDate, CalendarDateOverride> overridesByDate;
        final Map<Integer, BusinessWorkingHours> businessHoursByDay;
        final List<Worker> eligibleWorkers;
        final Map<UUID, Map<Integer, WorkerAvailability>> workerAvailByWorkerAndDay;
        final Map<UUID, Map<LocalDate, List<WorkerDateAvailabilitySlot>>> dateSlotsByWorkerAndDate;
        final Map<UUID, List<WorkerTimeOff>> timeOffsByWorker;
        final Map<UUID, List<Booking>> bookingsByWorker;
        final Map<UUID, Map<LocalDate, List<BookingSlot>>> holdsByWorkerAndDate;
        final ZonedDateTime nowIst;
        final int effectiveServiceDurationMins;
        final int stepMinutes;
        final int bufferDurationMins;
        final int maxCapacity;
        final int minNoticeMins;

        AvailabilityContext(ServiceEntity targetService,
                            Map<LocalDate, CalendarDateOverride> overridesByDate,
                            Map<Integer, BusinessWorkingHours> businessHoursByDay,
                            List<Worker> eligibleWorkers,
                            Map<UUID, Map<Integer, WorkerAvailability>> workerAvailByWorkerAndDay,
                            Map<UUID, Map<LocalDate, List<WorkerDateAvailabilitySlot>>> dateSlotsByWorkerAndDate,
                            Map<UUID, List<WorkerTimeOff>> timeOffsByWorker,
                            Map<UUID, List<Booking>> bookingsByWorker,
                            Map<UUID, Map<LocalDate, List<BookingSlot>>> holdsByWorkerAndDate,
                            ZonedDateTime nowIst,
                            int effectiveServiceDurationMins,
                            int stepMinutes,
                            int bufferDurationMins,
                            int maxCapacity,
                            int minNoticeMins) {
            this.targetService = targetService;
            this.overridesByDate = overridesByDate;
            this.businessHoursByDay = businessHoursByDay;
            this.eligibleWorkers = eligibleWorkers;
            this.workerAvailByWorkerAndDay = workerAvailByWorkerAndDay;
            this.dateSlotsByWorkerAndDate = dateSlotsByWorkerAndDate;
            this.timeOffsByWorker = timeOffsByWorker;
            this.bookingsByWorker = bookingsByWorker;
            this.holdsByWorkerAndDate = holdsByWorkerAndDate;
            this.nowIst = nowIst;
            this.effectiveServiceDurationMins = effectiveServiceDurationMins;
            this.stepMinutes = stepMinutes;
            this.bufferDurationMins = bufferDurationMins;
            this.maxCapacity = maxCapacity;
            this.minNoticeMins = minNoticeMins;
        }
    }

    private AvailabilityContext loadAvailabilityContext(LocalDate startDate,
                                                        LocalDate endDate,
                                                        UUID serviceId,
                                                        UUID subServiceId,
                                                        String pincode,
                                                        Integer requestedDurationMinutes,
                                                        ServiceEntity preloadedService,
                                                        BookingSettings preloadedSettings) {
        ServiceEntity targetService = preloadedService != null
                ? preloadedService
                : ((serviceId != null && serviceRepository != null)
                        ? serviceRepository.findById(serviceId).orElse(null)
                        : null);
        BookingSettings settings = preloadedSettings != null ? preloadedSettings : getEffectiveSettings(serviceId);

        // 1. Batch overrides across [startDate, endDate] (1 query)
        Map<LocalDate, CalendarDateOverride> overridesByDate = new HashMap<>();
        if (overrideRepository != null) {
            List<CalendarDateOverride> overrides = (serviceId != null)
                    ? overrideRepository.findApplicableOverridesInRange(serviceId, startDate, endDate)
                    : overrideRepository.findByServiceIsNullAndOverrideDateBetweenOrderByOverrideDateAsc(startDate, endDate);
            if (overrides != null) {
                for (CalendarDateOverride ov : overrides) {
                    if (ov != null && ov.getOverrideDate() != null) {
                        // ORDER BY serviceId NULLS LAST guarantees service-specific override wins over global null
                        overridesByDate.putIfAbsent(ov.getOverrideDate(), ov);
                    }
                }
            }
        }

        // 2. Batch business working hours for all 7 weekdays (1-2 queries)
        Map<Integer, BusinessWorkingHours> businessHoursByDay = new HashMap<>();
        if (workingHoursRepository != null) {
            List<BusinessWorkingHours> globalHours = workingHoursRepository.findByServiceIsNullOrderByDayOfWeekAsc();
            if (globalHours != null) {
                for (BusinessWorkingHours h : globalHours) {
                    if (h != null && h.getDayOfWeek() != null) {
                        businessHoursByDay.put(h.getDayOfWeek(), h);
                    }
                }
            }
            if (serviceId != null) {
                List<BusinessWorkingHours> svcHours = workingHoursRepository.findByService_ServiceIdOrderByDayOfWeekAsc(serviceId);
                if (svcHours != null) {
                    for (BusinessWorkingHours h : svcHours) {
                        if (h != null && h.getDayOfWeek() != null) {
                            businessHoursByDay.put(h.getDayOfWeek(), h);
                        }
                    }
                }
            }
        }
        for (int dow = 1; dow <= 7; dow++) {
            final int d = dow;
            businessHoursByDay.computeIfAbsent(d, k -> BusinessWorkingHours.builder()
                    .dayOfWeek(d)
                    .isOpen(d <= 6)
                    .openTime(LocalTime.of(8, 0))
                    .closeTime(LocalTime.of(20, 0))
                    .breakStartTime(LocalTime.of(13, 0))
                    .breakEndTime(LocalTime.of(14, 0))
                    .build());
        }

        int defaultServiceDurationMins = settings.getSlotDurationMins() != null ? settings.getSlotDurationMins() : 60;
        if (targetService != null) {
            if (targetService.getDefaultDurationMinutes() != null && targetService.getDefaultDurationMinutes() >= 1) {
                defaultServiceDurationMins = targetService.getDefaultDurationMinutes();
            } else if (targetService.getMinDurationMinutes() != null && targetService.getMinDurationMinutes() >= 1) {
                defaultServiceDurationMins = targetService.getMinDurationMinutes();
            }
        }
        int effectiveServiceDurationMins = (requestedDurationMinutes != null && requestedDurationMinutes >= 1)
                ? requestedDurationMinutes
                : defaultServiceDurationMins;
        int stepMinutes = (targetService != null && targetService.getDurationIntervalMinutes() != null
                && targetService.getDurationIntervalMinutes() >= 1)
                ? Math.min(60, targetService.getDurationIntervalMinutes())
                : Math.min(60, defaultServiceDurationMins);
        int bufferDurationMins = (targetService != null && targetService.getBufferDurationMinutes() != null)
                ? Math.max(0, targetService.getBufferDurationMinutes())
                : (settings.getBufferDurationMins() != null ? Math.max(0, settings.getBufferDurationMins()) : 15);
        int maxCapacity = settings.getMaxBookingCapacityPerSlot() != null ? settings.getMaxBookingCapacityPerSlot() : 10;
        int minNoticeMins = (targetService != null && targetService.getMinNoticeMinutes() != null)
                ? targetService.getMinNoticeMinutes()
                : (settings.getMinBookingNoticeMins() != null ? settings.getMinBookingNoticeMins() : 30);

        ZonedDateTime nowIst = ZonedDateTime.now(IST_ZONE);

        // 3. Batch eligible workers (no per-worker DB queries)
        List<Worker> eligibleWorkers = findEligibleWorkers(serviceId, subServiceId, pincode, targetService);
        if (eligibleWorkers.isEmpty()) {
            return new AvailabilityContext(
                    targetService, overridesByDate, businessHoursByDay, Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(),
                    nowIst, effectiveServiceDurationMins, stepMinutes, bufferDurationMins, maxCapacity, minNoticeMins);
        }

        List<UUID> eligibleWorkerIds = new ArrayList<>(eligibleWorkers.size());
        for (Worker w : eligibleWorkers) {
            if (w != null && w.getWorkerId() != null) {
                eligibleWorkerIds.add(w.getWorkerId());
            }
        }

        // 4. Batch worker weekly schedules (1 query)
        Map<UUID, Map<Integer, WorkerAvailability>> workerAvailByWorkerAndDay = new HashMap<>();
        if (availabilityRepository != null && !eligibleWorkerIds.isEmpty()) {
            List<WorkerAvailability> allAvail = availabilityRepository.findByWorker_WorkerIdIn(eligibleWorkerIds);
            if (allAvail != null) {
                for (WorkerAvailability wa : allAvail) {
                    if (wa != null && wa.getWorker() != null && wa.getWorker().getWorkerId() != null && wa.getDayOfWeek() != null) {
                        workerAvailByWorkerAndDay
                                .computeIfAbsent(wa.getWorker().getWorkerId(), k -> new HashMap<>())
                                .put(wa.getDayOfWeek(), wa);
                    }
                }
            }
        }

        // 4b. Batch worker per-date slot selections across [startDate, endDate] (1 query)
        Map<UUID, Map<LocalDate, List<WorkerDateAvailabilitySlot>>> dateSlotsByWorkerAndDate = new HashMap<>();
        if (dateSlotRepository != null && !eligibleWorkerIds.isEmpty()) {
            List<WorkerDateAvailabilitySlot> allDateSlots =
                    dateSlotRepository.findForWorkersInDateRange(eligibleWorkerIds, startDate, endDate);
            if (allDateSlots != null) {
                for (WorkerDateAvailabilitySlot wds : allDateSlots) {
                    if (wds != null && wds.getWorker() != null && wds.getWorker().getWorkerId() != null && wds.getSlotDate() != null) {
                        dateSlotsByWorkerAndDate
                                .computeIfAbsent(wds.getWorker().getWorkerId(), k -> new HashMap<>())
                                .computeIfAbsent(wds.getSlotDate(), k -> new ArrayList<>())
                                .add(wds);
                    }
                }
            }
        }

        // 5. Batch worker time off across [startDate, endDate] (1 query)
        Map<UUID, List<WorkerTimeOff>> timeOffsByWorker = new HashMap<>();
        if (timeOffRepository != null && !eligibleWorkerIds.isEmpty()) {
            List<WorkerTimeOff> allLeaves = timeOffRepository.findOverlappingForWorkers(eligibleWorkerIds, startDate, endDate);
            if (allLeaves != null) {
                for (WorkerTimeOff to : allLeaves) {
                    if (to != null && to.getWorker() != null && to.getWorker().getWorkerId() != null) {
                        timeOffsByWorker
                                .computeIfAbsent(to.getWorker().getWorkerId(), k -> new ArrayList<>())
                                .add(to);
                    }
                }
            }
        }

        // 6. Batch active bookings for all eligible workers (1 query; empty list = proven idle, zero per-slot COUNT queries)
        Map<UUID, List<Booking>> bookingsByWorker = new HashMap<>();
        if (bookingRepository != null && !eligibleWorkerIds.isEmpty()) {
            List<Booking> allBookings = bookingRepository.findActiveBookingsForWorkersConflictCheck(eligibleWorkerIds, ACTIVE_STAGES);
            if (allBookings != null) {
                for (Booking b : allBookings) {
                    if (b != null && b.getWorker() != null && b.getWorker().getWorkerId() != null) {
                        bookingsByWorker
                                .computeIfAbsent(b.getWorker().getWorkerId(), k -> new ArrayList<>())
                                .add(b);
                    }
                }
            }
        }

        // 7. Batch active unexpired slot holds across [startDate, endDate] (1 query)
        Map<UUID, Map<LocalDate, List<BookingSlot>>> holdsByWorkerAndDate = new HashMap<>();
        if (slotRepository != null && !eligibleWorkerIds.isEmpty()) {
            List<BookingSlot> allHolds = slotRepository.findActiveHoldsForWorkersInDateRange(
                    eligibleWorkerIds, startDate, endDate, nowIst.toInstant());
            if (allHolds != null) {
                for (BookingSlot hold : allHolds) {
                    if (hold != null && hold.getWorker() != null && hold.getWorker().getWorkerId() != null && hold.getSlotDate() != null) {
                        holdsByWorkerAndDate
                                .computeIfAbsent(hold.getWorker().getWorkerId(), k -> new HashMap<>())
                                .computeIfAbsent(hold.getSlotDate(), k -> new ArrayList<>())
                                .add(hold);
                    }
                }
            }
        }

        return new AvailabilityContext(
                targetService, overridesByDate, businessHoursByDay, eligibleWorkers,
                workerAvailByWorkerAndDay, dateSlotsByWorkerAndDate, timeOffsByWorker, bookingsByWorker, holdsByWorkerAndDate,
                nowIst, effectiveServiceDurationMins, stepMinutes, bufferDurationMins, maxCapacity, minNoticeMins);
    }

    private List<AvailableSlotDto> computeSlotsForDate(LocalDate date, AvailabilityContext ctx) {
        int dayOfWeek = date.getDayOfWeek().getValue();

        CalendarDateOverride override = ctx.overridesByDate.get(date);
        if (override != null && Boolean.TRUE.equals(override.getIsClosed())) {
            return Collections.emptyList();
        }

        BusinessWorkingHours businessHours = ctx.businessHoursByDay.get(dayOfWeek);
        if (businessHours != null && !Boolean.TRUE.equals(businessHours.getIsOpen())) {
            return Collections.emptyList();
        }

        if (ctx.eligibleWorkers.isEmpty()) {
            return Collections.emptyList();
        }

        LocalTime minStart = (override != null && override.getCustomOpenTime() != null)
                ? override.getCustomOpenTime()
                : (businessHours != null ? businessHours.getOpenTime() : LocalTime.of(8, 0));
        LocalTime maxEnd = (override != null && override.getCustomCloseTime() != null)
                ? override.getCustomCloseTime()
                : (businessHours != null ? businessHours.getCloseTime() : LocalTime.of(20, 0));

        // Collect eligible workers scheduled & not on leave on this date (per-date slots take priority over weekly schedule)
        Map<UUID, WorkerAvailability> workerAvailMap = new HashMap<>();
        Map<UUID, List<LocalTime[]>> workerDateWindowsMap = new HashMap<>();
        UUID ctxServiceId = ctx.targetService != null ? ctx.targetService.getServiceId() : null;
        for (Worker w : ctx.eligibleWorkers) {
            UUID workerId = w.getWorkerId();
            if (workerId == null) continue;
            List<WorkerTimeOff> leaves = ctx.timeOffsByWorker.getOrDefault(workerId, Collections.emptyList());
            boolean onLeave = false;
            for (WorkerTimeOff leave : leaves) {
                if (leave.getStartDate() != null && leave.getEndDate() != null
                        && !date.isBefore(leave.getStartDate()) && !date.isAfter(leave.getEndDate())) {
                    onLeave = true;
                    break;
                }
            }
            if (onLeave) continue;

            Map<LocalDate, List<WorkerDateAvailabilitySlot>> workerDates = ctx.dateSlotsByWorkerAndDate.get(workerId);
            List<WorkerDateAvailabilitySlot> explicitDateRows = workerDates != null ? workerDates.get(date) : null;
            if (explicitDateRows != null && !explicitDateRows.isEmpty()) {
                List<LocalTime[]> matchingRanges = new ArrayList<>();
                for (WorkerDateAvailabilitySlot r : explicitDateRows) {
                    if (!Boolean.TRUE.equals(r.getIsAvailable())) continue;
                    if (r.getServiceId() != null && ctxServiceId != null && !r.getServiceId().equals(ctxServiceId)) continue;
                    if (r.getStartTime() != null && r.getEndTime() != null && r.getEndTime().isAfter(r.getStartTime())) {
                        matchingRanges.add(new LocalTime[]{r.getStartTime(), r.getEndTime()});
                    }
                }
                if (!matchingRanges.isEmpty()) {
                    workerDateWindowsMap.put(workerId, mergeTimeRanges(matchingRanges));
                }
                // Explicit rows for this date (even if cleared) override weekly fallback
                continue;
            }

            Map<Integer, WorkerAvailability> byDay = ctx.workerAvailByWorkerAndDay.get(workerId);
            WorkerAvailability wa = (byDay != null) ? byDay.get(dayOfWeek) : null;
            if (wa != null && Boolean.TRUE.equals(wa.getIsAvailable())) {
                workerAvailMap.put(workerId, wa);
            } else if (wa == null && dayOfWeek <= 6) {
                workerAvailMap.put(workerId, WorkerAvailability.builder()
                        .worker(w)
                        .dayOfWeek(dayOfWeek)
                        .isAvailable(true)
                        .startTime(LocalTime.of(8, 0))
                        .endTime(LocalTime.of(20, 0))
                        .breakStartTime(LocalTime.of(13, 0))
                        .breakEndTime(LocalTime.of(14, 0))
                        .slotDurationMins(60)
                        .build());
            }
        }

        if (workerAvailMap.isEmpty() && workerDateWindowsMap.isEmpty()) {
            return Collections.emptyList();
        }

        if (date.isBefore(ctx.nowIst.toLocalDate())) {
            return Collections.emptyList();
        }
        boolean isToday = date.equals(ctx.nowIst.toLocalDate());
        LocalTime minimumBookingTime = ctx.nowIst.toLocalTime().plusMinutes(ctx.minNoticeMins);
        Instant nowInstant = ctx.nowIst.toInstant();
        Duration holdBuf = Duration.ofMinutes(Math.max(0, ctx.bufferDurationMins));

        List<AvailableSlotDto> slots = new ArrayList<>();
        int startMinuteOfDay = minStart.getHour() * 60 + minStart.getMinute();
        int maxEndMinuteOfDay = maxEnd.getHour() * 60 + maxEnd.getMinute();
        int step = Math.max(1, ctx.stepMinutes);
        int dur = Math.max(1, ctx.effectiveServiceDurationMins);

        for (int minuteOfDay = startMinuteOfDay; minuteOfDay + dur <= maxEndMinuteOfDay && minuteOfDay + dur <= 24 * 60; minuteOfDay += step) {
            LocalTime slotStart = LocalTime.of(minuteOfDay / 60, minuteOfDay % 60);
            int endMinOfDay = minuteOfDay + dur;
            if (endMinOfDay >= 24 * 60) {
                break;
            }
            LocalTime slotEnd = LocalTime.of(endMinOfDay / 60, endMinOfDay % 60);

            boolean isBusinessBreak = false;
            if (businessHours != null && businessHours.getBreakStartTime() != null && businessHours.getBreakEndTime() != null) {
                if (slotStart.isBefore(businessHours.getBreakEndTime()) && slotEnd.isAfter(businessHours.getBreakStartTime())) {
                    isBusinessBreak = true;
                }
            }

            boolean isBlockedWindow = false;
            if (override != null && override.getBlockedStartTime() != null && override.getBlockedEndTime() != null) {
                if (slotStart.isBefore(override.getBlockedEndTime()) && slotEnd.isAfter(override.getBlockedStartTime())) {
                    isBlockedWindow = true;
                }
            }

            Instant startInstant = date.atTime(slotStart).atZone(IST_ZONE).toInstant();
            Instant endInstant = date.atTime(slotEnd).atZone(IST_ZONE).toInstant();
            Instant bufferedEndInstant = endInstant.plus(holdBuf);

            int availableCount = 0;
            if (!isBusinessBreak && !isBlockedWindow) {
                Set<UUID> scheduledWorkerIds = new LinkedHashSet<>();
                scheduledWorkerIds.addAll(workerDateWindowsMap.keySet());
                scheduledWorkerIds.addAll(workerAvailMap.keySet());

                for (UUID workerId : scheduledWorkerIds) {
                    List<LocalTime[]> dateWindows = workerDateWindowsMap.get(workerId);
                    if (dateWindows != null) {
                        if (!isCoveredByWindows(dateWindows, slotStart, slotEnd)) {
                            continue;
                        }
                    } else {
                        WorkerAvailability wa = workerAvailMap.get(workerId);
                        if (wa == null || slotStart.isBefore(wa.getStartTime()) || slotEnd.isAfter(wa.getEndTime())) {
                            continue;
                        }
                        if (wa.getBreakStartTime() != null && wa.getBreakEndTime() != null) {
                            if (slotStart.isBefore(wa.getBreakEndTime()) && slotEnd.isAfter(wa.getBreakStartTime())) {
                                continue;
                            }
                        }
                    }

                    List<Booking> workerBookings = ctx.bookingsByWorker.getOrDefault(workerId, Collections.emptyList());
                    boolean conflict = !workerBookings.isEmpty() && workerBookings.stream().anyMatch(held ->
                            !WorkerBusyRules.isAbandoned(held, nowInstant)
                                    && WorkerBusyRules.windowsOverlap(
                                            held.getScheduledAt(),
                                            WorkerBusyRules.endWithBufferOf(held),
                                            startInstant,
                                            bufferedEndInstant));

                    if (!conflict) {
                        Map<LocalDate, List<BookingSlot>> workerHoldsByDate = ctx.holdsByWorkerAndDate.get(workerId);
                        List<BookingSlot> workerHolds = (workerHoldsByDate != null)
                                ? workerHoldsByDate.getOrDefault(date, Collections.emptyList())
                                : Collections.emptyList();
                        conflict = !workerHolds.isEmpty() && workerHolds.stream().anyMatch(hold ->
                                hold.getStartTimestamp() != null && hold.getEndTimestamp() != null
                                        && WorkerBusyRules.windowsOverlap(
                                                hold.getStartTimestamp(),
                                                hold.getEndTimestamp().plus(holdBuf),
                                                startInstant,
                                                bufferedEndInstant));
                    }
                    if (!conflict) {
                        availableCount++;
                    }
                }
            }

            boolean isTimeValid = !isToday || slotStart.isAfter(minimumBookingTime);
            boolean isSlotAvailable = isTimeValid && !isBusinessBreak && !isBlockedWindow && availableCount > 0;

            String label = slotStart.format(TIME_FORMATTER) + " - " + slotEnd.format(TIME_FORMATTER);
            String period = slotStart.getHour() < 12 ? "MORNING" : (slotStart.getHour() < 16 ? "AFTERNOON" : "EVENING");

            String reason = null;
            if (!isTimeValid) {
                reason = "Time slot has passed";
            } else if (isBusinessBreak) {
                reason = "Lunch / Break time";
            } else if (isBlockedWindow) {
                reason = "Blocked window: " + (override != null ? override.getReason() : "");
            } else if (availableCount == 0) {
                reason = "All partners booked";
            }

            slots.add(AvailableSlotDto.builder()
                    .time(label)
                    .startTime(slotStart.format(TIME_24_FORMATTER))
                    .endTime(slotEnd.format(TIME_24_FORMATTER))
                    .available(isSlotAvailable)
                    .period(period)
                    .availableWorkersCount(Math.min(availableCount, ctx.maxCapacity))
                    .durationMinutes(ctx.effectiveServiceDurationMins)
                    .reason(reason)
                    .build());
        }

        return slots;
    }

    /**
     * Dynamically fetch available dates for scheduled booking.
     * Uses one batched DB context load across the entire date window plus short-TTL Redis caching
     * (invalidated immediately on holds, bookings, cancellations, reschedules, and admin overrides).
     */
    @Transactional(readOnly = true)
    public List<AvailableDateDto> getAvailableDates(UUID serviceId, UUID subServiceId, int daysAhead) {
        return getAvailableDates(serviceId, subServiceId, daysAhead, null, null);
    }

    @Transactional(readOnly = true)
    public List<AvailableDateDto> getAvailableDates(UUID serviceId, UUID subServiceId, int daysAhead, Integer durationMinutes) {
        return getAvailableDates(serviceId, subServiceId, daysAhead, durationMinutes, null);
    }

    @Transactional(readOnly = true)
    public List<AvailableDateDto> getAvailableDates(UUID serviceId, UUID subServiceId, int daysAhead, Integer durationMinutes, String pincode) {
        LocalDate today = LocalDate.now(IST_ZONE);
        ServiceEntity preloadedService = null;
        BookingSettings preloadedSettings = null;
        preloadedSettings = getEffectiveSettings(serviceId);
        preloadedService = (serviceId != null && serviceRepository != null)
                ? serviceRepository.findById(serviceId).orElse(null)
                : null;
        int defaultAdvanceDays = (preloadedService != null && preloadedService.getAdvanceBookingDays() != null
                && preloadedService.getAdvanceBookingDays() > 0)
                ? preloadedService.getAdvanceBookingDays()
                : (preloadedSettings.getAdvanceBookingDays() != null ? preloadedSettings.getAdvanceBookingDays() : 14);
        int maxDays = (daysAhead > 0 && daysAhead <= 30)
                ? Math.min(daysAhead, Math.max(1, defaultAdvanceDays))
                : defaultAdvanceDays;

        String pinKey = (pincode != null && !pincode.isBlank())
                ? (PincodeUtils.normalize(pincode) != null ? PincodeUtils.normalize(pincode) : "INVALID")
                : "GLOBAL";
        if (pincode != null && !pincode.isBlank() && PincodeUtils.normalize(pincode) == null) {
            return Collections.emptyList();
        }
        int durKey = (durationMinutes != null && durationMinutes >= 1) ? durationMinutes : 0;
        String cacheKey = String.format("calendar:dates:%s:%s:%s:%d:%d:%s",
                serviceId != null ? serviceId : "ALL",
                subServiceId != null ? subServiceId : "ALL",
                pinKey,
                maxDays,
                durKey,
                today);

        List<AvailableDateDto> cached = readCalendarCache(cacheKey, new TypeReference<List<AvailableDateDto>>() {});
        if (cached != null) {
            return cached;
        }

        long startMs = System.currentTimeMillis();
        LocalDate endDate = today.plusDays(Math.max(0, maxDays - 1));
        AvailabilityContext ctx = loadAvailabilityContext(
                today, endDate, serviceId, subServiceId, pincode, durationMinutes, preloadedService, preloadedSettings);

        List<AvailableDateDto> result = new ArrayList<>(maxDays);
        for (int i = 0; i < maxDays; i++) {
            LocalDate date = today.plusDays(i);
            List<AvailableSlotDto> slots = computeSlotsForDate(date, ctx);
            long availableSlotsCount = slots.stream().filter(s -> Boolean.TRUE.equals(s.getAvailable())).count();

            result.add(AvailableDateDto.builder()
                    .date(date.toString())
                    .dayName(date.getDayOfWeek().name().substring(0, 3))
                    .monthName(date.getMonth().name().substring(0, 3))
                    .dayOfMonth(date.getDayOfMonth())
                    .available(availableSlotsCount > 0)
                    .availableSlotsCount((int) availableSlotsCount)
                    .build());
        }

        writeCalendarCache(cacheKey, result, CALENDAR_DATES_CACHE_TTL_SECONDS);
        logger.debug("[CALENDAR_DATES_COMPUTED] serviceId={}, pincode={}, days={}, workers={}, elapsedMs={}",
                serviceId, pinKey, maxDays, ctx.eligibleWorkers.size(), System.currentTimeMillis() - startMs);
        return result;
    }

    /**
     * Dynamically calculates available time slots for a given date from actual worker schedules
     * and admin business configuration. Never returns hardcoded slots.
     * Uses batched queries + short-TTL Redis cache invalidated on every mutation.
     */
    @Transactional(readOnly = true)
    public List<AvailableSlotDto> getAvailableTimeSlots(LocalDate date, UUID serviceId, UUID subServiceId) {
        return getAvailableTimeSlots(date, serviceId, subServiceId, null);
    }

    @Transactional(readOnly = true)
    public List<AvailableSlotDto> getAvailableTimeSlots(LocalDate date, UUID serviceId, UUID subServiceId, String pincode) {
        return getAvailableTimeSlots(date, serviceId, subServiceId, pincode, null);
    }

    @Transactional(readOnly = true)
    public List<AvailableSlotDto> getAvailableTimeSlots(LocalDate date, UUID serviceId, UUID subServiceId, String pincode, Integer requestedDurationMinutes) {
        if (pincode != null && !pincode.isBlank() && PincodeUtils.normalize(pincode) == null) {
            return Collections.emptyList();
        }
        LocalDate todayIst = LocalDate.now(IST_ZONE);
        if (date == null || date.isBefore(todayIst)) {
            return Collections.emptyList();
        }
        boolean isToday = date.equals(todayIst);
        int durKey = (requestedDurationMinutes != null && requestedDurationMinutes >= 1) ? requestedDurationMinutes : 0;
        String pinKey = (pincode != null && !pincode.isBlank()) ? PincodeUtils.normalize(pincode) : "GLOBAL";
        String cacheKey = String.format("calendar:slots:%s:%s:%s:%s:%d",
                serviceId != null ? serviceId : "ALL",
                subServiceId != null ? subServiceId : "ALL",
                pinKey,
                date,
                durKey);

        if (!isToday) {
            List<AvailableSlotDto> cached = readCalendarCache(cacheKey, new TypeReference<List<AvailableSlotDto>>() {});
            if (cached != null) {
                return cached;
            }
        }

        long startMs = System.currentTimeMillis();
        AvailabilityContext ctx = loadAvailabilityContext(
                date, date, serviceId, subServiceId, pincode, requestedDurationMinutes, null, null);
        List<AvailableSlotDto> slots = computeSlotsForDate(date, ctx);

        if (!isToday) {
            writeCalendarCache(cacheKey, slots, CALENDAR_SLOTS_CACHE_TTL_SECONDS);
        }
        logger.debug("[CALENDAR_SLOTS_COMPUTED] date={}, serviceId={}, workers={}, slots={}, elapsedMs={}",
                date, serviceId, ctx.eligibleWorkers.size(), slots.size(), System.currentTimeMillis() - startMs);
        return slots;
    }

    /**
     * Checks if a worker has an overlapping booking or leave for [start, end].
     */
    @Transactional(readOnly = true)
    public boolean isWorkerAvailableForWindow(UUID workerId, Instant start, Instant end) {
        return explainWorkerConflict(workerId, start, end, 0, null, null).isEmpty();
    }

    @Transactional(readOnly = true)
    public boolean isWorkerAvailableForWindow(UUID workerId, Instant start, Instant end, int bufferMins, UUID excludeHoldId) {
        return explainWorkerConflict(workerId, start, end, bufferMins, null, excludeHoldId).isEmpty();
    }

    @Transactional(readOnly = true)
    public Optional<com.homeease.backend.exception.ScheduleConflictException> explainWorkerConflict(
            UUID workerId, Instant start, Instant end, int candidateBufferMins, UUID excludeBookingId) {
        return explainWorkerConflict(workerId, start, end, candidateBufferMins, excludeBookingId, null);
    }

    @Transactional(readOnly = true)
    public Optional<com.homeease.backend.exception.ScheduleConflictException> explainWorkerConflict(
            UUID workerId, Instant start, Instant end, int candidateBufferMins, UUID excludeBookingId, UUID excludeHoldId) {
        LocalDate date = start.atZone(IST_ZONE).toLocalDate();
        LocalTime startTime = start.atZone(IST_ZONE).toLocalTime();
        LocalTime endTime = end.atZone(IST_ZONE).toLocalTime();

        // 1. Time off
        if (!timeOffRepository.findByWorkerAndDate(workerId, date).isEmpty()) {
            return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                    "Partner has blocked time off on " + date + "."));
        }

        // 2. Per-date explicit slot availability (takes priority over weekly schedule when present)
        List<WorkerDateAvailabilitySlot> dateRows = (dateSlotRepository != null)
                ? dateSlotRepository.findByWorker_WorkerIdAndSlotDateOrderByStartTimeAsc(workerId, date)
                : Collections.emptyList();
        if (dateRows != null && !dateRows.isEmpty()) {
            List<LocalTime[]> activeRanges = dateRows.stream()
                    .filter(r -> Boolean.TRUE.equals(r.getIsAvailable())
                            && r.getStartTime() != null && r.getEndTime() != null && r.getEndTime().isAfter(r.getStartTime()))
                    .map(r -> new LocalTime[]{r.getStartTime(), r.getEndTime()})
                    .toList();
            List<LocalTime[]> merged = mergeTimeRanges(activeRanges);
            if (merged.isEmpty()) {
                return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                        "Partner has cleared availability on " + date + "."));
            }
            if (!isCoveredByWindows(merged, startTime, endTime)) {
                return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                        "Requested time falls outside partner's saved availability slots on " + date + "."));
            }
        } else {
            // 2b. Weekly schedule fallback
            int dayOfWeek = date.getDayOfWeek().getValue();
            Optional<WorkerAvailability> waOpt = availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(workerId, dayOfWeek);
            if (waOpt.isPresent()) {
                WorkerAvailability wa = waOpt.get();
                if (!Boolean.TRUE.equals(wa.getIsAvailable())) {
                    return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                            "Partner is not marked available on " + DAY_NAMES[dayOfWeek] + "."));
                }
                if (startTime.isBefore(wa.getStartTime()) || endTime.isAfter(wa.getEndTime())) {
                    return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                            "Requested time exceeds partner's working hours (" + wa.getStartTime() + " - " + wa.getEndTime() + ")."));
                }
                if (wa.getBreakStartTime() != null && wa.getBreakEndTime() != null) {
                    if (startTime.isBefore(wa.getBreakEndTime()) && endTime.isAfter(wa.getBreakStartTime())) {
                        return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                                "Requested time overlaps partner's scheduled break (" + wa.getBreakStartTime() + " - " + wa.getBreakEndTime() + ")."));
                    }
                }
            } else if (dayOfWeek > 6) {
                return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                        "Partner is not marked available on " + DAY_NAMES[dayOfWeek] + "."));
            }
        }

        // 3. Buffer-aware overlap check against existing active bookings
        Instant candidateBufferedEnd = end.plus(Duration.ofMinutes(Math.max(0, candidateBufferMins)));
        List<Booking> active = bookingRepository.findActiveBookingsForWorkerConflictCheck(workerId, ACTIVE_STAGES);
        if (active != null && !active.isEmpty()) {
            Instant now = Instant.now();
            for (Booking held : active) {
                if (held == null || (excludeBookingId != null && excludeBookingId.equals(held.getBookingId()))) {
                    continue;
                }
                if (WorkerBusyRules.isAbandoned(held, now)) {
                    continue;
                }
                Instant heldEndWithBuffer = WorkerBusyRules.endWithBufferOf(held);
                if (WorkerBusyRules.windowsOverlap(held.getScheduledAt(), heldEndWithBuffer, start, candidateBufferedEnd)) {
                    String svcName = held.getServiceNameSnapshot() != null
                            ? held.getServiceNameSnapshot()
                            : (held.getService() != null ? held.getService().getName() : "scheduled job");
                    String startStr = held.getScheduledAt().atZone(IST_ZONE).toLocalTime().format(TIME_FORMATTER);
                    String endStr = heldEndWithBuffer.atZone(IST_ZONE).toLocalTime().format(TIME_FORMATTER);
                    return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                            "Conflicts with partner's " + svcName + " (" + startStr + " - " + endStr + " incl. buffer).",
                            held.getBookingId(),
                            held.getScheduledAt(),
                            heldEndWithBuffer));
                }
            }
        } else {
            long overlaps = bookingRepository.countOverlappingBookings(workerId, start, candidateBufferedEnd, ACTIVE_STAGES);
            if (overlaps > 0) {
                return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                        "Partner already has an overlapping booking during this time window."));
            }
        }

        // 4. Active unexpired temporary slot holds (excluding the caller's own hold when confirming)
        if (slotRepository != null) {
            Instant now = Instant.now();
            List<BookingSlot> overlappingHolds = slotRepository.findOverlappingActiveHoldsForWorker(
                    workerId, start, candidateBufferedEnd, now);
            if (overlappingHolds != null) {
                for (BookingSlot hold : overlappingHolds) {
                    if (hold == null) continue;
                    if (excludeHoldId != null && excludeHoldId.equals(hold.getSlotId())) {
                        continue;
                    }
                    return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                            "Selected time slot is temporarily reserved by another customer."));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Today's schedule for worker.
     */
    @Transactional(readOnly = true)
    public WorkerTodayScheduleResponse getTodaySchedule(UUID workerId) {
        LocalDate today = LocalDate.now(IST_ZONE);
        Instant dayStart = today.atStartOfDay(IST_ZONE).toInstant();
        Instant dayEnd = today.plusDays(1).atStartOfDay(IST_ZONE).toInstant();

        List<Booking> todayBookings = bookingRepository.findByWorker_WorkerIdAndScheduledAtBetweenOrderByScheduledAtAsc(
                workerId, dayStart, dayEnd);

        List<WorkerScheduleSlotDto> slots = new ArrayList<>();
        int completed = 0;

        for (Booking b : todayBookings) {
            if (b == null || b.getScheduledAt() == null) {
                continue;
            }
            if (b.getStatus() == BookingStage.COMPLETED) {
                completed++;
            }
            LocalTime start = b.getScheduledAt().atZone(IST_ZONE).toLocalTime();
            LocalTime end = b.getScheduledEndAt() != null
                    ? b.getScheduledEndAt().atZone(IST_ZONE).toLocalTime()
                    : start.plusHours(1);

            String timeWindow = start.format(TIME_FORMATTER) + " - " + end.format(TIME_FORMATTER);

            slots.add(WorkerScheduleSlotDto.builder()
                    .bookingId(b.getBookingId())
                    .serviceId(b.getService() != null ? b.getService().getServiceId() : null)
                    .serviceName(b.getServiceNameSnapshot() != null ? b.getServiceNameSnapshot() : (b.getService() != null ? b.getService().getName() : "Service"))
                    .customerName(b.contactName() != null ? b.contactName() : "Customer")
                    .customerPhone(b.contactPhone() != null ? b.contactPhone() : "")
                    .address(b.getRecipientAddress() != null ? b.getRecipientAddress() : "Customer Doorstep")
                    .servicePincode(b.getServicePincode())
                    .timeWindow(timeWindow)
                    .status(b.getStatus() != null ? b.getStatus().name() : "CONFIRMED")
                    .scheduledAt(b.getScheduledAt())
                    .scheduledEndAt(b.getExpectedCompletionAt() != null ? b.getExpectedCompletionAt() : b.getScheduledEndAt())
                    .durationMinutes(b.getDurationMinutes())
                    .confirmedDurationMinutes(b.getConfirmedDurationMinutes() != null ? b.getConfirmedDurationMinutes() : b.getDurationMinutes())
                    .extendedDurationMinutes(b.getExtendedDurationMinutes() != null ? b.getExtendedDurationMinutes() : 0)
                    .workerBufferMinutes(b.getWorkerBufferMinutesSnapshot())
                    .workerPayout(b.getWorkerPayoutSnapshot())
                    .paymentMethod(b.getPaymentMethod() != null ? b.getPaymentMethod().name() : null)
                    .bookingType(b.getBookingType() != null ? b.getBookingType().name() : "SCHEDULED")
                    .build());
        }

        return WorkerTodayScheduleResponse.builder()
                .date(today.toString())
                .totalJobsToday(slots.size())
                .completedCount(completed)
                .schedule(slots)
                .build();
    }

    /**
     * Upcoming scheduled bookings for worker (from tomorrow onwards).
     */
    @Transactional(readOnly = true)
    public List<WorkerScheduleSlotDto> getUpcomingSchedule(UUID workerId) {
        LocalDate tomorrow = LocalDate.now(IST_ZONE).plusDays(1);
        Instant startInstant = tomorrow.atStartOfDay(IST_ZONE).toInstant();
        Instant endInstant = tomorrow.plusDays(30).atStartOfDay(IST_ZONE).toInstant();

        List<Booking> upcoming = bookingRepository.findByWorker_WorkerIdAndScheduledAtBetweenOrderByScheduledAtAsc(
                workerId, startInstant, endInstant);

        return upcoming.stream()
                .filter(b -> b != null && b.getScheduledAt() != null)
                .map(b -> {
            LocalTime start = b.getScheduledAt().atZone(IST_ZONE).toLocalTime();
            LocalTime end = b.getScheduledEndAt() != null
                    ? b.getScheduledEndAt().atZone(IST_ZONE).toLocalTime()
                    : start.plusHours(1);
            String timeWindow = b.getScheduledAt().atZone(IST_ZONE).toLocalDate() + " " +
                    start.format(TIME_FORMATTER) + " - " + end.format(TIME_FORMATTER);

            return WorkerScheduleSlotDto.builder()
                    .bookingId(b.getBookingId())
                    .serviceId(b.getService() != null ? b.getService().getServiceId() : null)
                    .serviceName(b.getServiceNameSnapshot() != null ? b.getServiceNameSnapshot() : (b.getService() != null ? b.getService().getName() : "Service"))
                    .customerName(b.contactName() != null ? b.contactName() : "Customer")
                    .customerPhone(b.contactPhone() != null ? b.contactPhone() : "")
                    .address(b.getRecipientAddress() != null ? b.getRecipientAddress() : "Customer Doorstep")
                    .servicePincode(b.getServicePincode())
                    .timeWindow(timeWindow)
                    .status(b.getStatus() != null ? b.getStatus().name() : "CONFIRMED")
                    .scheduledAt(b.getScheduledAt())
                    .scheduledEndAt(b.getExpectedCompletionAt() != null ? b.getExpectedCompletionAt() : b.getScheduledEndAt())
                    .durationMinutes(b.getDurationMinutes())
                    .confirmedDurationMinutes(b.getConfirmedDurationMinutes() != null ? b.getConfirmedDurationMinutes() : b.getDurationMinutes())
                    .extendedDurationMinutes(b.getExtendedDurationMinutes() != null ? b.getExtendedDurationMinutes() : 0)
                    .workerBufferMinutes(b.getWorkerBufferMinutesSnapshot())
                    .workerPayout(b.getWorkerPayoutSnapshot())
                    .paymentMethod(b.getPaymentMethod() != null ? b.getPaymentMethod().name() : null)
                    .bookingType(b.getBookingType() != null ? b.getBookingType().name() : "SCHEDULED")
                    .build();
        }).toList();
    }

    @Transactional(readOnly = true)
    public List<Worker> findEligibleWorkersForScheduledSlot(UUID serviceId, UUID subServiceId) {
        return findEligibleWorkers(serviceId, subServiceId, null);
    }

    @Transactional(readOnly = true)
    public List<Worker> findEligibleWorkersForScheduledSlot(UUID serviceId, UUID subServiceId, String pincode) {
        return findEligibleWorkers(serviceId, subServiceId, pincode);
    }

    public int getEffectiveBufferDurationMinutes(UUID serviceId) {
        BookingSettings settings = getEffectiveSettings(serviceId);
        ServiceEntity targetService = (serviceId != null && serviceRepository != null)
                ? serviceRepository.findById(serviceId).orElse(null) : null;
        return (targetService != null && targetService.getBufferDurationMinutes() != null)
                ? Math.max(0, targetService.getBufferDurationMinutes())
                : (settings.getBufferDurationMins() != null ? Math.max(0, settings.getBufferDurationMins()) : 15);
    }

    private List<Worker> findEligibleWorkers(UUID serviceId, UUID subServiceId, String pincode) {
        return findEligibleWorkers(serviceId, subServiceId, pincode, null);
    }

    private List<Worker> findEligibleWorkers(UUID serviceId, UUID subServiceId, String pincode, ServiceEntity preloadedService) {
        Map<UUID, Worker> matched = new LinkedHashMap<>();

        if (subServiceId != null) {
            List<WorkerServiceLink> links = workerServiceLinkRepository.findById_SubServiceId(subServiceId);
            for (WorkerServiceLink link : links) {
                Worker w = link.getWorker();
                if (w != null && w.getWorkerId() != null && Boolean.TRUE.equals(w.getIsVerified())) {
                    matched.putIfAbsent(w.getWorkerId(), w);
                }
            }
        }

        UUID effectiveServiceId = serviceId;
        if (effectiveServiceId == null && subServiceId != null && subServiceRepository != null) {
            effectiveServiceId = subServiceRepository.findById(subServiceId)
                    .map(s -> s.getService() != null ? s.getService().getServiceId() : null)
                    .orElse(null);
        }

        // Batch eligibility lookup (1 query instead of 1 + N queries)
        Map<UUID, com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus> eligibilityStatusByWorker = new HashMap<>();
        if (effectiveServiceId != null) {
            if (eligibilityRepository != null) {
                List<WorkerServiceEligibility> allEligibilities =
                        eligibilityRepository.findByService_ServiceIdOrderByUpdatedAtDesc(effectiveServiceId);
                if (allEligibilities != null) {
                    for (WorkerServiceEligibility wse : allEligibilities) {
                        if (wse == null || wse.getWorker() == null || wse.getWorker().getWorkerId() == null) continue;
                        UUID wId = wse.getWorker().getWorkerId();
                        eligibilityStatusByWorker.putIfAbsent(wId, wse.getApprovalStatus());
                        if (wse.getApprovalStatus() == com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus.APPROVED
                                && Boolean.TRUE.equals(wse.getWorker().getIsVerified())) {
                            matched.putIfAbsent(wId, wse.getWorker());
                        }
                    }
                }
            }
            List<Worker> activeForSvc = workerRepository.findVerifiedActiveWorkersForService(effectiveServiceId, Instant.now());
            if (activeForSvc != null && !activeForSvc.isEmpty()) {
                List<UUID> linkedIds = workerServiceLinkRepository.findWorkerIdsByServiceId(effectiveServiceId);
                Set<UUID> linkedWorkerIds = linkedIds != null ? new HashSet<>(linkedIds) : Collections.emptySet();
                for (Worker w : activeForSvc) {
                    if (w != null && w.getWorkerId() != null && !matched.containsKey(w.getWorkerId())
                            && Boolean.TRUE.equals(w.getIsVerified())
                            && linkedWorkerIds.contains(w.getWorkerId())) {
                        matched.put(w.getWorkerId(), w);
                    }
                }
            }
        } else if (subServiceId == null) {
            for (Worker w : workerRepository.findByIsVerifiedTrue()) {
                if (w != null && w.getWorkerId() != null && Boolean.TRUE.equals(w.getIsVerified())) {
                    matched.putIfAbsent(w.getWorkerId(), w);
                }
            }
        }

        ServiceEntity targetService = (preloadedService != null && (effectiveServiceId == null || effectiveServiceId.equals(preloadedService.getServiceId())))
                ? preloadedService
                : ((effectiveServiceId != null && serviceRepository != null)
                        ? serviceRepository.findById(effectiveServiceId).orElse(null)
                        : null);
        com.homeease.backend.model.enums.GenderPreference genderPref =
                (targetService != null && targetService.getGenderPreference() != null)
                        ? targetService.getGenderPreference()
                        : com.homeease.backend.model.enums.GenderPreference.ANY;

        final Instant eligibilityNow = Instant.now();
        final UUID filterServiceId = effectiveServiceId;
        final boolean restrictedService = ServiceQualificationPolicy.requiresExplicitApproval(targetService, false);
        List<Worker> raw = matched.values().stream()
                .filter(w -> {
                    if (w.getBlockedUntil() != null && w.getBlockedUntil().isAfter(eligibilityNow)) {
                        return false;
                    }
                    if (filterServiceId != null && eligibilityRepository != null) {
                        com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus status =
                                eligibilityStatusByWorker.get(w.getWorkerId());
                        if (status != null) {
                            if (status != com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus.APPROVED) {
                                return false;
                            }
                        } else if (restrictedService) {
                            return false;
                        }
                    } else if (restrictedService) {
                        return false;
                    }
                    if (genderPref != com.homeease.backend.model.enums.GenderPreference.ANY) {
                        String wg = w.getGender() != null ? w.getGender().trim() : "";
                        if (!genderPref.name().equalsIgnoreCase(wg)) {
                            return false;
                        }
                    }
                    return true;
                })
                .toList();

        // Strict working PIN code filtering: when customer PIN is provided, only workers
        // whose configured workingPincodes explicitly contain that exact 6-digit PIN are eligible.
        if (pincode != null && !pincode.isBlank()) {
            String cleanPin = PincodeUtils.normalize(pincode);
            if (cleanPin == null) {
                return Collections.emptyList();
            }
            return raw.stream()
                    .filter(w -> PincodeUtils.matchesWorkingPincode(w.getWorkingPincodes(), cleanPin))
                    .toList();
        }
        return raw;
    }

    private LocalTime parseTime(String str, LocalTime defaultTime) {
        if (str == null || str.isBlank()) return defaultTime;
        try {
            return LocalTime.parse(str.trim());
        } catch (Exception e) {
            return defaultTime;
        }
    }

    private LocalTime parseTimeStrict(String str, LocalTime defaultTime, String fieldName) {
        if (str == null || str.isBlank()) return defaultTime;
        try {
            return LocalTime.parse(str.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid " + fieldName + " format (expected HH:mm): " + str);
        }
    }
}

