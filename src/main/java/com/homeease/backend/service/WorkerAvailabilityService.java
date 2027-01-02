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
    private WorkerDateAvailabilityRepository dateAvailabilityRepository;

    private final ObjectMapper dateSlotMapper = new ObjectMapper();

    void setDateAvailabilityRepository(WorkerDateAvailabilityRepository dateAvailabilityRepository) {
        this.dateAvailabilityRepository = dateAvailabilityRepository;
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
            if (dto.getDayOfWeek() == null || dto.getDayOfWeek() < 1 || dto.getDayOfWeek() > 7) continue;

            LocalTime start = parseTime(dto.getStartTime(), LocalTime.of(8, 0));
            LocalTime end = parseTime(dto.getEndTime(), LocalTime.of(20, 0));
            LocalTime breakStart = parseTime(dto.getBreakStartTime(), LocalTime.of(13, 0));
            LocalTime breakEnd = parseTime(dto.getBreakEndTime(), LocalTime.of(14, 0));

            WorkerAvailability wa = availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(workerId, dto.getDayOfWeek())
                    .orElseGet(() -> WorkerAvailability.builder()
                            .worker(worker)
                            .dayOfWeek(dto.getDayOfWeek())
                            .build());

            wa.setIsAvailable(Boolean.TRUE.equals(dto.getIsAvailable()));
            wa.setStartTime(start);
            wa.setEndTime(end);
            wa.setBreakStartTime(breakStart);
            wa.setBreakEndTime(breakEnd);
            wa.setSlotDurationMins(dto.getSlotDurationMins() != null ? dto.getSlotDurationMins() : 60);

            availabilityRepository.save(wa);
        }

        scheduleCalendarCacheInvalidationAfterCommit();
        return getWorkerAvailability(workerId);
    }

    /**
     * Get per-date slot availability overrides for a worker.
     */
    @Transactional(readOnly = true)
    public List<DateAvailabilityResponse> getWorkerDateAvailability(UUID workerId, LocalDate startDate, LocalDate endDate) {
        if (dateAvailabilityRepository == null) {
            return Collections.emptyList();
        }
        LocalDate effectiveStart = startDate != null ? startDate : LocalDate.now(IST_ZONE);
        LocalDate effectiveEnd = endDate != null ? endDate : effectiveStart.plusDays(30);
        if (effectiveEnd.isBefore(effectiveStart)) {
            throw new IllegalArgumentException("endDate cannot be before startDate.");
        }
        return dateAvailabilityRepository
                .findByWorker_WorkerIdAndAvailabilityDateBetweenOrderByAvailabilityDateAsc(
                        workerId, effectiveStart, effectiveEnd)
                .stream()
                .map(this::toDateAvailabilityResponse)
                .toList();
    }

    /**
     * Persist per-date slot windows (or explicitly clear a single date) and invalidate calendar cache after commit.
     */
    @Transactional
    public DateAvailabilityResponse saveWorkerDateAvailability(
            UUID workerId, LocalDate date, DateAvailabilityRequest request) {
        if (dateAvailabilityRepository == null) {
            throw new IllegalStateException("Per-date availability storage is not configured.");
        }
        if (date == null) {
            throw new IllegalArgumentException("Availability date is required.");
        }
        Worker worker = workerRepository.findById(workerId)
                .orElseThrow(() -> new ResourceNotFoundException("Worker not found: " + workerId));

        List<DateSlotWindowDto> rawSlots = (request != null && request.getSlots() != null)
                ? request.getSlots()
                : Collections.emptyList();

        List<DateSlotWindowDto> normalized = new ArrayList<>();
        for (DateSlotWindowDto slot : rawSlots) {
            if (slot == null) continue;
            LocalTime s = parseStrictTime(slot.getStartTime(), "startTime");
            LocalTime e = parseStrictTime(slot.getEndTime(), "endTime");
            if (!s.isBefore(e)) {
                throw new IllegalArgumentException(
                        "Invalid slot window: startTime (" + s + ") must be before endTime (" + e + ").");
            }
            normalized.add(DateSlotWindowDto.builder()
                    .startTime(s.format(TIME_24_FORMATTER))
                    .endTime(e.format(TIME_24_FORMATTER))
                    .build());
        }
        normalized.sort(Comparator.comparing(DateSlotWindowDto::getStartTime)
                .thenComparing(DateSlotWindowDto::getEndTime));

        String json;
        try {
            json = dateSlotMapper.writeValueAsString(normalized);
        } catch (Exception ex) {
            throw new IllegalStateException("Could not serialize slot windows.", ex);
        }

        WorkerDateAvailability entity = dateAvailabilityRepository
                .findByWorker_WorkerIdAndAvailabilityDate(workerId, date)
                .orElseGet(() -> WorkerDateAvailability.builder()
                        .worker(worker)
                        .availabilityDate(date)
                        .build());

        entity.setServiceId(request != null ? request.getServiceId() : null);
        entity.setTimezone((request != null && request.getTimezone() != null && !request.getTimezone().isBlank())
                ? request.getTimezone().trim()
                : "Asia/Kolkata");
        entity.setIsExplicitlyCleared(normalized.isEmpty());
        entity.setSlotsJson(json);

        WorkerDateAvailability saved = dateAvailabilityRepository.save(entity);
        scheduleCalendarCacheInvalidationAfterCommit();
        return toDateAvailabilityResponse(saved);
    }

    private DateAvailabilityResponse toDateAvailabilityResponse(WorkerDateAvailability entity) {
        return DateAvailabilityResponse.builder()
                .dateAvailabilityId(entity.getDateAvailabilityId())
                .date(entity.getAvailabilityDate().toString())
                .serviceId(entity.getServiceId())
                .timezone(entity.getTimezone())
                .isExplicitlyCleared(Boolean.TRUE.equals(entity.getIsExplicitlyCleared()))
                .slots(parseSlotWindows(entity.getSlotsJson()))
                .updatedAt(entity.getUpdatedAt())
                .build();
    }

    private List<DateSlotWindowDto> parseSlotWindows(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            List<DateSlotWindowDto> parsed = dateSlotMapper.readValue(
                    json, new TypeReference<List<DateSlotWindowDto>>() {});
            return parsed != null ? parsed : Collections.emptyList();
        } catch (Exception ex) {
            logger.warn("Could not parse worker_date_availability.slots_json: {}", ex.getMessage());
            return Collections.emptyList();
        }
    }

    private LocalTime parseStrictTime(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(fieldName + " is required in HH:mm format.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() == 5) {
            try {
                return LocalTime.parse(trimmed, TIME_24_FORMATTER);
            } catch (Exception ignored) {
                throw new IllegalArgumentException("Invalid " + fieldName + " format: " + raw + " (expected HH:mm).");
            }
        }
        try {
            return LocalTime.parse(trimmed);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid " + fieldName + " format: " + raw + " (expected HH:mm).");
        }
    }

    private boolean isWindowCoveredByDateSlots(List<DateSlotWindowDto> slots, LocalTime start, LocalTime end) {
        for (DateSlotWindowDto slot : slots) {
            if (slot == null) continue;
            LocalTime ws = parseTime(slot.getStartTime(), null);
            LocalTime we = parseTime(slot.getEndTime(), null);
            if (ws != null && we != null && !start.isBefore(ws) && !end.isAfter(we)) {
                return true;
            }
        }
        return false;
    }

    private void scheduleCalendarCacheInvalidationAfterCommit() {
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
        scheduleCalendarCacheInvalidationAfterCommit();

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
        scheduleCalendarCacheInvalidationAfterCommit();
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

    public void invalidateCalendarCache() {
        if (redisTemplate != null) {
            try {
                Set<String> indexed = redisTemplate.opsForSet().members("calendar:index:keys");
                if (indexed != null && !indexed.isEmpty()) {
                    redisTemplate.delete(indexed);
                }
                redisTemplate.delete("calendar:index:keys");

                org.springframework.data.redis.core.ScanOptions options =
                        org.springframework.data.redis.core.ScanOptions.scanOptions()
                                .match("calendar:*")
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
            } catch (Exception e) {
                logger.warn("Could not invalidate Redis calendar cache: {}", e.getMessage());
            }
        }
    }

    /**
     * Dynamically fetch available dates for scheduled booking.
     * Aggregates eligible workers for the service/sub-service, scans next N days in Asia/Kolkata,
     * factors in admin date overrides, business working hours, and worker availability.
     */
    @Transactional(readOnly = true)
    public List<AvailableDateDto> getAvailableDates(UUID serviceId, UUID subServiceId, int daysAhead) {
        return getAvailableDates(serviceId, subServiceId, daysAhead, null);
    }

    @Transactional(readOnly = true)
    public List<AvailableDateDto> getAvailableDates(UUID serviceId, UUID subServiceId, int daysAhead, Integer durationMinutes) {
        BookingSettings settings = getEffectiveSettings(serviceId);
        ServiceEntity targetService = (serviceId != null && serviceRepository != null)
                ? serviceRepository.findById(serviceId).orElse(null) : null;
        int defaultAdvanceDays = (targetService != null && targetService.getAdvanceBookingDays() != null
                && targetService.getAdvanceBookingDays() > 0)
                ? targetService.getAdvanceBookingDays()
                : (settings.getAdvanceBookingDays() != null ? settings.getAdvanceBookingDays() : 14);
        int maxDays = (daysAhead > 0 && daysAhead <= 30) ? daysAhead : defaultAdvanceDays;
        LocalDate today = LocalDate.now(IST_ZONE);

        List<AvailableDateDto> result = new ArrayList<>();

        for (int i = 0; i < maxDays; i++) {
            LocalDate date = today.plusDays(i);
            int dayOfWeek = date.getDayOfWeek().getValue(); // 1 = Monday ... 7 = Sunday

            // 1. Check Date Override (Blocked, Holiday)
            CalendarDateOverride override = getEffectiveDateOverride(serviceId, date);
            if (override != null && Boolean.TRUE.equals(override.getIsClosed())) {
                result.add(AvailableDateDto.builder()
                        .date(date.toString())
                        .dayName(date.getDayOfWeek().name().substring(0, 3))
                        .monthName(date.getMonth().name().substring(0, 3))
                        .dayOfMonth(date.getDayOfMonth())
                        .available(false)
                        .availableSlotsCount(0)
                        .build());
                continue;
            }

            // 2. Check Business Working Hours (Closed on this day)
            BusinessWorkingHours hours = getEffectiveWorkingHours(serviceId, dayOfWeek);
            if (hours != null && !Boolean.TRUE.equals(hours.getIsOpen())) {
                result.add(AvailableDateDto.builder()
                        .date(date.toString())
                        .dayName(date.getDayOfWeek().name().substring(0, 3))
                        .monthName(date.getMonth().name().substring(0, 3))
                        .dayOfMonth(date.getDayOfMonth())
                        .available(false)
                        .availableSlotsCount(0)
                        .build());
                continue;
            }

            // 3. Check open slots count for this date
            List<AvailableSlotDto> slots = getAvailableTimeSlots(date, serviceId, subServiceId, null, durationMinutes);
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

        return result;
    }

    /**
     * Dynamically calculates available time slots for a given date from actual worker schedules
     * and admin business configuration. Never returns hardcoded slots.
     * Validates:
     *  - Admin date overrides (holidays, special hours, blocked windows)
     *  - Business working hours & business lunch breaks
     *  - Worker weekly shift availability
     *  - Worker vacations/time-off
     *  - Worker overlapping bookings in database
     *  - Maximum booking capacity per slot
     *  - Minimum booking notice buffer for same-day bookings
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
        int dayOfWeek = date.getDayOfWeek().getValue();

        // 1. Check Date Override (completely closed)
        CalendarDateOverride override = getEffectiveDateOverride(serviceId, date);
        if (override != null && Boolean.TRUE.equals(override.getIsClosed())) {
            return Collections.emptyList();
        }

        // 2. Check Business Working Hours (business closed on this weekday)
        BusinessWorkingHours businessHours = getEffectiveWorkingHours(serviceId, dayOfWeek);
        if (businessHours != null && !Boolean.TRUE.equals(businessHours.getIsOpen())) {
            return Collections.emptyList();
        }

        // 3. Find eligible active workers (filtered by pincode when supplied)
        List<Worker> eligibleWorkers = findEligibleWorkers(serviceId, subServiceId, pincode);
        if (eligibleWorkers.isEmpty()) {
            return Collections.emptyList();
        }

        // 4. Booking Settings (merged with V29/V30 ServiceEntity duration + buffer overrides)
        BookingSettings settings = getEffectiveSettings(serviceId);
        ServiceEntity targetService = (serviceId != null && serviceRepository != null)
                ? serviceRepository.findById(serviceId).orElse(null) : null;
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

        // 5. Operating Window Boundaries
        LocalTime minStart = (override != null && override.getCustomOpenTime() != null)
                ? override.getCustomOpenTime()
                : (businessHours != null ? businessHours.getOpenTime() : LocalTime.of(8, 0));
        LocalTime maxEnd = (override != null && override.getCustomCloseTime() != null)
                ? override.getCustomCloseTime()
                : (businessHours != null ? businessHours.getCloseTime() : LocalTime.of(20, 0));

        // 6. Collect worker availability rules for this day of week
        Map<UUID, WorkerAvailability> workerAvailMap = new HashMap<>();
        Map<UUID, WorkerDateAvailability> workerDateOverrideMap = new HashMap<>();
        if (dateAvailabilityRepository != null && !eligibleWorkers.isEmpty()) {
            List<UUID> eligibleIds = eligibleWorkers.stream()
                    .map(Worker::getWorkerId)
                    .filter(Objects::nonNull)
                    .toList();
            List<WorkerDateAvailability> overrides = dateAvailabilityRepository
                    .findByWorker_WorkerIdInAndAvailabilityDate(eligibleIds, date);
            if (overrides != null) {
                for (WorkerDateAvailability wda : overrides) {
                    if (wda != null && wda.getWorker() != null && wda.getWorker().getWorkerId() != null) {
                        workerDateOverrideMap.put(wda.getWorker().getWorkerId(), wda);
                    }
                }
            }
        }
        for (Worker w : eligibleWorkers) {
            UUID wId = w.getWorkerId();
            WorkerDateAvailability dateOverride = workerDateOverrideMap.get(wId);
            if (dateOverride != null) {
                if (!Boolean.TRUE.equals(dateOverride.getIsExplicitlyCleared())
                        && !parseSlotWindows(dateOverride.getSlotsJson()).isEmpty()) {
                    workerAvailMap.put(wId, WorkerAvailability.builder()
                            .worker(w)
                            .dayOfWeek(dayOfWeek)
                            .isAvailable(true)
                            .build());
                }
                continue;
            }
            Optional<WorkerAvailability> waOpt = availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(wId, dayOfWeek);
            if (waOpt.isPresent() && Boolean.TRUE.equals(waOpt.get().getIsAvailable())) {
                workerAvailMap.put(wId, waOpt.get());
            } else if (waOpt.isEmpty() && dayOfWeek <= 6) {
                // Default schedule if unconfigured
                workerAvailMap.put(wId, WorkerAvailability.builder()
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

        // 7. Filter out workers who have time off on this date
        Set<UUID> workersOnLeave = new HashSet<>();
        for (UUID workerId : workerAvailMap.keySet()) {
            List<WorkerTimeOff> leaves = timeOffRepository.findByWorkerAndDate(workerId, date);
            if (!leaves.isEmpty()) {
                workersOnLeave.add(workerId);
            }
        }

        Set<UUID> activeWorkerIds = new HashSet<>(workerAvailMap.keySet());
        activeWorkerIds.removeAll(workersOnLeave);

        if (activeWorkerIds.isEmpty()) {
            return Collections.emptyList();
        }

        // 8. Current IST timestamp buffer check for same-day bookings
        ZonedDateTime nowIst = ZonedDateTime.now(IST_ZONE);
        boolean isToday = date.equals(nowIst.toLocalDate());
        LocalTime minimumBookingTime = nowIst.toLocalTime().plusMinutes(minNoticeMins);

        // Preload active bookings for eligible workers in one pass for accurate buffered overlap detection
        Map<UUID, List<Booking>> workerBookingsMap = new HashMap<>();
        for (UUID wId : activeWorkerIds) {
            List<Booking> list = bookingRepository.findActiveBookingsForWorkerConflictCheck(wId, ACTIVE_STAGES);
            workerBookingsMap.put(wId, list != null ? list : Collections.emptyList());
        }

        // Preload active unexpired temporary slot holds for these workers on this date so held slots are reflected immediately
        Map<UUID, List<BookingSlot>> workerHoldsMap = new HashMap<>();
        if (slotRepository != null && !activeWorkerIds.isEmpty()) {
            List<BookingSlot> activeHolds = slotRepository.findActiveHoldsForWorkersOnDate(
                    new ArrayList<>(activeWorkerIds), date, nowIst.toInstant());
            if (activeHolds != null) {
                for (BookingSlot hold : activeHolds) {
                    if (hold.getWorker() != null && hold.getWorker().getWorkerId() != null) {
                        workerHoldsMap.computeIfAbsent(hold.getWorker().getWorkerId(), k -> new ArrayList<>()).add(hold);
                    }
                }
            }
        }

        List<AvailableSlotDto> slots = new ArrayList<>();
        LocalTime current = minStart;

        while (!current.plusMinutes(effectiveServiceDurationMins).isAfter(maxEnd)) {
            LocalTime slotStart = current;
            LocalTime slotEnd = current.plusMinutes(effectiveServiceDurationMins);
            LocalTime nextStep = current.plusMinutes(stepMinutes);
            if (!nextStep.isAfter(current)) {
                break;
            }
            current = nextStep;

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

            // Compute Instant window for this slot in IST including worker buffer
            Instant startInstant = date.atTime(slotStart).atZone(IST_ZONE).toInstant();
            Instant endInstant = date.atTime(slotEnd).atZone(IST_ZONE).toInstant();
            Instant bufferedEndInstant = endInstant.plus(Duration.ofMinutes(bufferDurationMins));

            // Count eligible available workers for this specific slot
            int availableCount = 0;
            if (!isBusinessBreak && !isBlockedWindow) {
                for (UUID workerId : activeWorkerIds) {
                    WorkerDateAvailability dateOverride = workerDateOverrideMap.get(workerId);
                    if (dateOverride != null) {
                        List<DateSlotWindowDto> savedWindows = parseSlotWindows(dateOverride.getSlotsJson());
                        if (Boolean.TRUE.equals(dateOverride.getIsExplicitlyCleared())
                                || savedWindows.isEmpty()
                                || !isWindowCoveredByDateSlots(savedWindows, slotStart, slotEnd)) {
                            continue;
                        }
                    } else {
                        WorkerAvailability wa = workerAvailMap.get(workerId);
                        // Check if slot falls in worker's shift
                        if (slotStart.isBefore(wa.getStartTime()) || slotEnd.isAfter(wa.getEndTime())) {
                            continue;
                        }
                        // Check if slot overlaps with worker's break
                        if (wa.getBreakStartTime() != null && wa.getBreakEndTime() != null) {
                            if (slotStart.isBefore(wa.getBreakEndTime()) && slotEnd.isAfter(wa.getBreakStartTime())) {
                                continue;
                            }
                        }
                    }
                    // Buffer-aware check against worker's active bookings
                    List<Booking> workerBookings = workerBookingsMap.getOrDefault(workerId, Collections.emptyList());
                    boolean conflict;
                    if (!workerBookings.isEmpty()) {
                        conflict = workerBookings.stream().anyMatch(held ->
                                !WorkerBusyRules.isAbandoned(held, nowIst.toInstant())
                                        && WorkerBusyRules.windowsOverlap(
                                                held.getScheduledAt(),
                                                WorkerBusyRules.endWithBufferOf(held),
                                                startInstant,
                                                bufferedEndInstant));
                    } else {
                        conflict = bookingRepository.countOverlappingBookings(workerId, startInstant, bufferedEndInstant, ACTIVE_STAGES) > 0;
                    }
                    if (!conflict) {
                        List<BookingSlot> workerHolds = workerHoldsMap.getOrDefault(workerId, Collections.emptyList());
                        Duration holdBuf = Duration.ofMinutes(Math.max(0, bufferDurationMins));
                        conflict = workerHolds.stream().anyMatch(hold ->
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

            // Slot is available if at least 1 worker is free AND (if today) slot hasn't passed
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
                    .availableWorkersCount(Math.min(availableCount, maxCapacity))
                    .durationMinutes(effectiveServiceDurationMins)
                    .reason(reason)
                    .build());
        }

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

        // 1b. Per-date slot override (takes precedence over recurring weekly schedule for this specific date)
        boolean matchedDateOverride = false;
        if (dateAvailabilityRepository != null) {
            Optional<WorkerDateAvailability> dateOverrideOpt =
                    dateAvailabilityRepository.findByWorker_WorkerIdAndAvailabilityDate(workerId, date);
            if (dateOverrideOpt.isPresent()) {
                WorkerDateAvailability wda = dateOverrideOpt.get();
                List<DateSlotWindowDto> windows = parseSlotWindows(wda.getSlotsJson());
                if (Boolean.TRUE.equals(wda.getIsExplicitlyCleared()) || windows.isEmpty()) {
                    return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                            "Partner has no available slots configured on " + date + "."));
                }
                if (!isWindowCoveredByDateSlots(windows, startTime, endTime)) {
                    return Optional.of(new com.homeease.backend.exception.ScheduleConflictException(
                            "Requested time is outside partner's selected slots on " + date + "."));
                }
                matchedDateOverride = true;
            }
        }

        // 2. Weekly schedule (used when no per-date override exists for this date)
        int dayOfWeek = date.getDayOfWeek().getValue();
        Optional<WorkerAvailability> waOpt = matchedDateOverride
                ? Optional.empty()
                : availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(workerId, dayOfWeek);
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
                    .serviceName(b.getServiceNameSnapshot() != null ? b.getServiceNameSnapshot() : (b.getService() != null ? b.getService().getName() : "Service"))
                    .customerName(b.contactName() != null ? b.contactName() : "Customer")
                    .customerPhone(b.contactPhone() != null ? b.contactPhone() : "")
                    .address(b.getRecipientAddress() != null ? b.getRecipientAddress() : "Customer Doorstep")
                    .timeWindow(timeWindow)
                    .status(b.getStatus().name())
                    .scheduledAt(b.getScheduledAt())
                    .scheduledEndAt(b.getExpectedCompletionAt() != null ? b.getExpectedCompletionAt() : b.getScheduledEndAt())
                    .durationMinutes(b.getDurationMinutes())
                    .workerBufferMinutes(b.getWorkerBufferMinutesSnapshot())
                    .workerPayout(b.getWorkerPayoutSnapshot())
                    .bookingType(b.getBookingType() != null ? b.getBookingType().name() : "SCHEDULED")
                    .build());
        }

        return WorkerTodayScheduleResponse.builder()
                .date(today.toString())
                .totalJobsToday(todayBookings.size())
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

        return upcoming.stream().map(b -> {
            LocalTime start = b.getScheduledAt().atZone(IST_ZONE).toLocalTime();
            LocalTime end = b.getScheduledEndAt() != null
                    ? b.getScheduledEndAt().atZone(IST_ZONE).toLocalTime()
                    : start.plusHours(1);
            String timeWindow = b.getScheduledAt().atZone(IST_ZONE).toLocalDate() + " " +
                    start.format(TIME_FORMATTER) + " - " + end.format(TIME_FORMATTER);

            return WorkerScheduleSlotDto.builder()
                    .bookingId(b.getBookingId())
                    .serviceName(b.getServiceNameSnapshot() != null ? b.getServiceNameSnapshot() : (b.getService() != null ? b.getService().getName() : "Service"))
                    .customerName(b.contactName() != null ? b.contactName() : "Customer")
                    .customerPhone(b.contactPhone() != null ? b.contactPhone() : "")
                    .address(b.getRecipientAddress() != null ? b.getRecipientAddress() : "Customer Doorstep")
                    .timeWindow(timeWindow)
                    .status(b.getStatus().name())
                    .scheduledAt(b.getScheduledAt())
                    .scheduledEndAt(b.getExpectedCompletionAt() != null ? b.getExpectedCompletionAt() : b.getScheduledEndAt())
                    .durationMinutes(b.getDurationMinutes())
                    .workerBufferMinutes(b.getWorkerBufferMinutesSnapshot())
                    .workerPayout(b.getWorkerPayoutSnapshot())
                    .bookingType(b.getBookingType() != null ? b.getBookingType().name() : "SCHEDULED")
                    .build();
        }).toList();
    }

    @Transactional(readOnly = true)
    public List<Worker> findEligibleWorkersForScheduledSlot(UUID serviceId, UUID subServiceId) {
        return findEligibleWorkers(serviceId, subServiceId, null);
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

        if (effectiveServiceId != null) {
            if (eligibilityRepository != null) {
                for (WorkerServiceEligibility wse : eligibilityRepository.findByService_ServiceIdAndApprovalStatus(
                        effectiveServiceId, com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus.APPROVED)) {
                    Worker w = wse.getWorker();
                    if (w != null && w.getWorkerId() != null && Boolean.TRUE.equals(w.getIsVerified())) {
                        matched.putIfAbsent(w.getWorkerId(), w);
                    }
                }
            }
            for (Worker w : workerRepository.findVerifiedActiveWorkersForService(effectiveServiceId, Instant.now())) {
                if (w != null && w.getWorkerId() != null && !matched.containsKey(w.getWorkerId())
                        && Boolean.TRUE.equals(w.getIsVerified())
                        && workerServiceLinkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), effectiveServiceId)) {
                    matched.put(w.getWorkerId(), w);
                }
            }
        } else if (subServiceId == null) {
            for (Worker w : workerRepository.findByIsVerifiedTrue()) {
                if (w != null && w.getWorkerId() != null && Boolean.TRUE.equals(w.getIsVerified())) {
                    matched.putIfAbsent(w.getWorkerId(), w);
                }
            }
        }

        ServiceEntity targetService = (effectiveServiceId != null && serviceRepository != null)
                ? serviceRepository.findById(effectiveServiceId).orElse(null) : null;
        com.homeease.backend.model.enums.GenderPreference genderPref =
                (targetService != null && targetService.getGenderPreference() != null)
                        ? targetService.getGenderPreference()
                        : com.homeease.backend.model.enums.GenderPreference.ANY;

        final UUID filterServiceId = effectiveServiceId;
        final boolean restrictedService = ServiceQualificationPolicy.requiresExplicitApproval(targetService, false);
        List<Worker> raw = matched.values().stream()
                .filter(w -> {
                    if (filterServiceId != null && eligibilityRepository != null) {
                        Optional<WorkerServiceEligibility> wse =
                                eligibilityRepository.findByWorker_WorkerIdAndService_ServiceId(w.getWorkerId(), filterServiceId);
                        if (wse.isPresent()) {
                            if (wse.get().getApprovalStatus()
                                    != com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus.APPROVED) {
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

        // Worker-side pincodes are optional preferences; do not exclude otherwise eligible
        // nearby partners from scheduled slot availability based on configured workingPincodes.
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
}

