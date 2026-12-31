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
    private ObjectMapper objectMapper;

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

        invalidateCalendarCache();
        return getWorkerAvailability(workerId);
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
        invalidateCalendarCache();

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
        invalidateCalendarCache();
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
                    Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(), Collections.emptyMap(),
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
                workerAvailByWorkerAndDay, timeOffsByWorker, bookingsByWorker, holdsByWorkerAndDate,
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

        // Collect eligible workers scheduled & not on leave on this date
        Map<UUID, WorkerAvailability> workerAvailMap = new HashMap<>();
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

        if (workerAvailMap.isEmpty()) {
            return Collections.emptyList();
        }

        boolean isToday = date.equals(ctx.nowIst.toLocalDate());
        LocalTime minimumBookingTime = ctx.nowIst.toLocalTime().plusMinutes(ctx.minNoticeMins);
        Instant nowInstant = ctx.nowIst.toInstant();
        Duration holdBuf = Duration.ofMinutes(Math.max(0, ctx.bufferDurationMins));

        List<AvailableSlotDto> slots = new ArrayList<>();
        LocalTime current = minStart;

        while (!current.plusMinutes(ctx.effectiveServiceDurationMins).isAfter(maxEnd)) {
            LocalTime slotStart = current;
            LocalTime slotEnd = current.plusMinutes(ctx.effectiveServiceDurationMins);
            LocalTime nextStep = current.plusMinutes(ctx.stepMinutes);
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

            Instant startInstant = date.atTime(slotStart).atZone(IST_ZONE).toInstant();
            Instant endInstant = date.atTime(slotEnd).atZone(IST_ZONE).toInstant();
            Instant bufferedEndInstant = endInstant.plus(holdBuf);

            int availableCount = 0;
            if (!isBusinessBreak && !isBlockedWindow) {
                for (Map.Entry<UUID, WorkerAvailability> entry : workerAvailMap.entrySet()) {
                    UUID workerId = entry.getKey();
                    WorkerAvailability wa = entry.getValue();
                    if (slotStart.isBefore(wa.getStartTime()) || slotEnd.isAfter(wa.getEndTime())) {
                        continue;
                    }
                    if (wa.getBreakStartTime() != null && wa.getBreakEndTime() != null) {
                        if (slotStart.isBefore(wa.getBreakEndTime()) && slotEnd.isAfter(wa.getBreakStartTime())) {
                            continue;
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
        int maxDays;
        if (daysAhead > 0 && daysAhead <= 30) {
            maxDays = daysAhead;
        } else {
            preloadedSettings = getEffectiveSettings(serviceId);
            preloadedService = (serviceId != null && serviceRepository != null)
                    ? serviceRepository.findById(serviceId).orElse(null)
                    : null;
            int defaultAdvanceDays = (preloadedService != null && preloadedService.getAdvanceBookingDays() != null
                    && preloadedService.getAdvanceBookingDays() > 0)
                    ? preloadedService.getAdvanceBookingDays()
                    : (preloadedSettings.getAdvanceBookingDays() != null ? preloadedSettings.getAdvanceBookingDays() : 14);
            maxDays = defaultAdvanceDays;
        }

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
        int durKey = (requestedDurationMinutes != null && requestedDurationMinutes >= 1) ? requestedDurationMinutes : 0;
        String pinKey = (pincode != null && !pincode.isBlank()) ? PincodeUtils.normalize(pincode) : "GLOBAL";
        String cacheKey = String.format("calendar:slots:%s:%s:%s:%s:%d",
                serviceId != null ? serviceId : "ALL",
                subServiceId != null ? subServiceId : "ALL",
                pinKey,
                date,
                durKey);

        List<AvailableSlotDto> cached = readCalendarCache(cacheKey, new TypeReference<List<AvailableSlotDto>>() {});
        if (cached != null) {
            return cached;
        }

        long startMs = System.currentTimeMillis();
        AvailabilityContext ctx = loadAvailabilityContext(
                date, date, serviceId, subServiceId, pincode, requestedDurationMinutes, null, null);
        List<AvailableSlotDto> slots = computeSlotsForDate(date, ctx);

        writeCalendarCache(cacheKey, slots, CALENDAR_SLOTS_CACHE_TTL_SECONDS);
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

        // 2. Weekly schedule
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

        final UUID filterServiceId = effectiveServiceId;
        final boolean restrictedService = ServiceQualificationPolicy.requiresExplicitApproval(targetService, false);
        List<Worker> raw = matched.values().stream()
                .filter(w -> {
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
}

