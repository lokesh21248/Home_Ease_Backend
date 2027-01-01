package com.homeease.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingDto.AvailableSlotDto;
import com.homeease.backend.dto.SlotHoldDto.*;
import com.homeease.backend.model.entity.BookingSlot;
import com.homeease.backend.model.entity.BusinessWorkingHours;
import com.homeease.backend.model.entity.CalendarDateOverride;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.repository.BookingSlotRepository;
import com.homeease.backend.repository.ServiceRepository;
import com.homeease.backend.repository.SlotWindowCapacityRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SlotHoldService {

    private static final Logger logger = LoggerFactory.getLogger(SlotHoldService.class);
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");
    private static final Duration HOLD_DURATION = Duration.ofMinutes(10);
    private static final long REDIS_CACHE_TTL_SECONDS = 45;
    private static final String GLOBAL_SCOPE = "GLOBAL";
    private static final String SCHEDULED_ASSIGNMENT_LOCK_KEY = "scheduled_assignment";
    private static final Pattern TIME_PATTERN = Pattern.compile("(\\d{1,2}):(\\d{2})\\s*(AM|PM)?", Pattern.CASE_INSENSITIVE);

    private final BookingSlotRepository slotRepository;
    private final SlotWindowCapacityRepository capacityRepository;
    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private WorkerAvailabilityService workerAvailabilityService;

    @Autowired(required = false)
    private ServiceRepository serviceRepository;

    @Autowired(required = false)
    private ServiceAreaService serviceAreaService;

    @PersistenceContext
    private EntityManager entityManager;

    public void setServiceAreaService(ServiceAreaService serviceAreaService) {
        this.serviceAreaService = serviceAreaService;
    }

    public SlotHoldService(BookingSlotRepository slotRepository,
                           SlotWindowCapacityRepository capacityRepository,
                           RedisTemplate<String, String> redisTemplate,
                           ObjectMapper objectMapper) {
        this.slotRepository = slotRepository;
        this.capacityRepository = capacityRepository;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    /** Optional test/wiring setters for unit tests without Spring context. */
    public void setWorkerAvailabilityService(WorkerAvailabilityService workerAvailabilityService) {
        this.workerAvailabilityService = workerAvailabilityService;
    }

    public void setServiceRepository(ServiceRepository serviceRepository) {
        this.serviceRepository = serviceRepository;
    }

    /**
     * Atomically reserves a real eligible worker for the requested future slot window using
     * Postgres transaction-scoped pg_advisory_xact_lock. Never relies on customer pincode or
     * generic seeded capacity fallbacks.
     */
    @Transactional
    public HoldResponse holdSlot(HoldRequest request) {
        if (request == null || request.getServiceId() == null || request.getDate() == null) {
            throw new IllegalArgumentException("serviceId and date are required to hold a slot.");
        }
        if (workerAvailabilityService == null) {
            throw new IllegalStateException("Worker availability service is unavailable; cannot hold slot.");
        }

        LocalTime startTime = parseStartTime(request.getSlotTime());
        ServiceEntity service = (serviceRepository != null)
                ? serviceRepository.findById(request.getServiceId()).orElse(null)
                : null;
        if (serviceRepository != null && service == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Service not found: " + request.getServiceId());
        }
        if (service != null && Boolean.FALSE.equals(service.getIsActive())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Selected service is currently unavailable.");
        }

        int defaultDuration = (service != null && service.getDefaultDurationMinutes() != null && service.getDefaultDurationMinutes() >= 1)
                ? service.getDefaultDurationMinutes()
                : (service != null && service.getMinDurationMinutes() != null && service.getMinDurationMinutes() >= 1
                        ? service.getMinDurationMinutes() : 60);
        int durMins = (request.getDurationMinutes() != null && request.getDurationMinutes() >= 1)
                ? request.getDurationMinutes()
                : defaultDuration;
        LocalTime endTime = startTime.plusMinutes(durMins);
        if (!endTime.isAfter(startTime)) {
            throw new IllegalArgumentException("Selected slot and duration must fit within the same calendar day.");
        }

        int minNoticeMins = (service != null && service.getMinNoticeMinutes() != null && service.getMinNoticeMinutes() >= 0)
                ? service.getMinNoticeMinutes() : 30;
        int advanceDays = (service != null && service.getAdvanceBookingDays() != null && service.getAdvanceBookingDays() >= 0)
                ? service.getAdvanceBookingDays() : 14;
        ZonedDateTime nowIst = ZonedDateTime.now(IST_ZONE);
        if (request.getDate().isBefore(nowIst.toLocalDate())) {
            throw new IllegalArgumentException("Selected date cannot be in the past.");
        }
        ZonedDateTime slotStartIst = request.getDate().atTime(startTime).atZone(IST_ZONE);
        if (minNoticeMins > 0 && slotStartIst.isBefore(nowIst.plusMinutes(Math.max(0, minNoticeMins - 1)))) {
            throw new IllegalArgumentException("Selected slot must be at least " + minNoticeMins + " minutes in the future.");
        }
        if (advanceDays > 0 && request.getDate().isAfter(nowIst.toLocalDate().plusDays(advanceDays))) {
            throw new IllegalArgumentException("Selected date cannot be more than " + advanceDays + " days in advance.");
        }

        // Validate date override & business hours
        int dayOfWeek = request.getDate().getDayOfWeek().getValue();
        CalendarDateOverride override = workerAvailabilityService.getEffectiveDateOverride(request.getServiceId(), request.getDate());
        if (override != null && Boolean.TRUE.equals(override.getIsClosed())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "No bookings are accepted on the selected date.");
        }
        BusinessWorkingHours businessHours = workerAvailabilityService.getEffectiveWorkingHours(request.getServiceId(), dayOfWeek);
        if (businessHours != null && !Boolean.TRUE.equals(businessHours.getIsOpen())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Service is closed on the selected day.");
        }
        if (businessHours != null && businessHours.getBreakStartTime() != null && businessHours.getBreakEndTime() != null
                && startTime.isBefore(businessHours.getBreakEndTime()) && endTime.isAfter(businessHours.getBreakStartTime())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Selected time overlaps business break hours.");
        }
        if (override != null && override.getBlockedStartTime() != null && override.getBlockedEndTime() != null
                && startTime.isBefore(override.getBlockedEndTime()) && endTime.isAfter(override.getBlockedStartTime())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Selected time window is blocked.");
        }

        // Serialize worker-slot reservations globally across all API instances (same lock key as ScheduledBookingService)
        if (entityManager != null) {
            entityManager.createNativeQuery("SELECT pg_advisory_xact_lock(hashtext(:lockKey))")
                    .setParameter("lockKey", SCHEDULED_ASSIGNMENT_LOCK_KEY)
                    .getSingleResult();
        }

        Instant now = Instant.now();
        Instant startTimestamp = slotStartIst.toInstant();
        Instant endTimestamp = startTimestamp.plus(Duration.ofMinutes(durMins));
        int bufferMins = workerAvailabilityService.getEffectiveBufferDurationMinutes(request.getServiceId());
        Instant bufferedEndTimestamp = endTimestamp.plus(Duration.ofMinutes(bufferMins));

        // Release any previous active hold placed by the same signed-in user for this service/date
        // so switching slots never self-exhausts worker availability.
        if (request.getUserId() != null) {
            List<BookingSlot> priorHolds = slotRepository.findActiveHoldsByHolder(
                    request.getUserId(), request.getServiceId(), request.getDate());
            if (priorHolds != null && !priorHolds.isEmpty()) {
                for (BookingSlot prior : priorHolds) {
                    prior.setStatus("CANCELLED");
                    prior.setLockedUntil(now);
                    slotRepository.save(prior);
                }
            }
        }

        // Validate customer PIN code strictly when provided (required for authoritative PIN-scoped holds)
        String rawPin = request.getPincode();
        String pinScope = GLOBAL_SCOPE;
        String cleanPin = null;
        if (rawPin != null && !rawPin.isBlank()) {
            cleanPin = PincodeUtils.normalize(rawPin);
            if (cleanPin == null) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "A valid 6-digit serviceable PIN code is required to hold a slot.");
            }
            if (serviceAreaService != null) {
                serviceAreaService.assertServiceable(cleanPin);
            }
            pinScope = cleanPin;
        }

        // Find all genuinely eligible workers for this service AND exact customer PIN code
        List<Worker> eligibleWorkers = workerAvailabilityService.findEligibleWorkersForScheduledSlot(
                request.getServiceId(), request.getSubServiceId(), cleanPin);

        List<Worker> freeWorkers = new ArrayList<>();
        for (Worker w : eligibleWorkers) {
            if (w == null || w.getWorkerId() == null) continue;
            if (!Boolean.TRUE.equals(w.getIsVerified())) continue;
            if (w.getBlockedUntil() != null && w.getBlockedUntil().isAfter(now)) continue;
            if (workerAvailabilityService.isWorkerAvailableForWindow(
                    w.getWorkerId(), startTimestamp, endTimestamp, bufferMins, null)) {
                freeWorkers.add(w);
            }
        }

        if (freeWorkers.isEmpty()) {
            logger.info("No eligible worker available to hold service={}, pincode={}, date={}, time={}",
                    request.getServiceId(), pinScope, request.getDate(), startTime);
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    cleanPin != null
                            ? "No eligible partner is available in PIN code " + cleanPin + " for " + request.getSlotTime() + ". Please select another time slot."
                            : "No eligible partner is available for " + request.getSlotTime() + ". Please select another time slot.");
        }

        // Pick first free eligible worker (deterministic by workerId order from query)
        Worker reservedWorker = freeWorkers.get(0);
        String windowKey = String.format("%s:%s:%s:%s",
                request.getServiceId(), pinScope, request.getDate(), startTime);
        String lockToken = UUID.randomUUID().toString();
        Instant lockedUntil = now.plus(HOLD_DURATION);

        BookingSlot slot = BookingSlot.builder()
                .worker(reservedWorker)
                .holderUserId(request.getUserId())
                .serviceId(request.getServiceId())
                .slotDate(request.getDate())
                .startTime(startTime)
                .endTime(endTime)
                .startTimestamp(startTimestamp)
                .endTimestamp(endTimestamp)
                .status("RESERVED")
                .windowKey(windowKey)
                .holdToken(lockToken)
                .lockToken(lockToken)
                .lockedUntil(lockedUntil)
                .build();

        slot = slotRepository.save(slot);

        invalidateCaches(request.getServiceId(), request.getDate());

        int remaining = Math.max(0, freeWorkers.size() - 1);
        logger.info("Acquired worker-slot hold: holdId={}, service={}, date={}, start={}, remainingWorkers={}",
                slot.getSlotId(), request.getServiceId(), request.getDate(), startTime, remaining);

        // Do NOT expose workerId/workerPhone before booking confirmation
        return HoldResponse.builder()
                .holdId(slot.getSlotId())
                .lockToken(lockToken)
                .windowKey(windowKey)
                .serviceId(request.getServiceId())
                .slotDate(request.getDate())
                .startTime(startTime.toString())
                .endTime(endTime.toString())
                .expiresAt(lockedUntil)
                .remainingCapacity(remaining)
                .durationMinutes(durMins)
                .message("Slot reserved for 10 minutes.")
                .build();
    }

    /**
     * Release a hold explicitly (e.g. user switched slot or navigated away).
     * Verifies lockToken and caller ownership when the hold is owned by a signed-in user.
     */
    @Transactional
    public void releaseHold(UUID holdId, String lockToken) {
        releaseHold(holdId, lockToken, null);
    }

    @Transactional
    public void releaseHold(UUID holdId, String lockToken, UUID callerUserId) {
        if (holdId == null || lockToken == null || lockToken.isBlank()) {
            return;
        }
        Optional<BookingSlot> slotOpt = slotRepository.findById(holdId);
        if (slotOpt.isEmpty()) {
            return;
        }
        BookingSlot slot = slotOpt.get();
        if (!"RESERVED".equals(slot.getStatus())) {
            return;
        }
        if (!constantTimeEquals(lockToken, slot.getLockToken())) {
            throw new SecurityException("Invalid lock token for slot hold.");
        }
        if (slot.getHolderUserId() != null && (callerUserId == null || !slot.getHolderUserId().equals(callerUserId))) {
            throw new SecurityException("You are not authorized to release this slot hold.");
        }
        slot.setStatus("CANCELLED");
        slot.setLockedUntil(Instant.now());
        slotRepository.save(slot);
        invalidateCaches(slot.getServiceId(), slot.getSlotDate());
        logger.info("Released worker-slot hold: holdId={}", holdId);
    }

    public List<SlotWindow> getSlots(UUID serviceId, String pincode, LocalDate date) {
        return getSlots(serviceId, pincode, date, null);
    }

    /**
     * Real worker-availability slot windows strictly scoped by customer PIN code when supplied.
     */
    public List<SlotWindow> getSlots(UUID serviceId, String pincode, LocalDate date, Integer durationMinutes) {
        String cleanPin = (pincode != null && !pincode.isBlank()) ? PincodeUtils.normalize(pincode) : null;
        if (pincode != null && !pincode.isBlank() && cleanPin == null) {
            return Collections.emptyList();
        }
        String pinScope = cleanPin != null ? cleanPin : GLOBAL_SCOPE;
        int durKey = (durationMinutes != null && durationMinutes >= 1) ? durationMinutes : 0;
        String cacheKey = String.format("cache:slots:%s:%s:%s:%d", serviceId, pinScope, date, durKey);

        try {
            if (redisTemplate != null) {
                String cachedJson = redisTemplate.opsForValue().get(cacheKey);
                if (cachedJson != null && !cachedJson.isBlank()) {
                    return objectMapper.readValue(cachedJson, new TypeReference<List<SlotWindow>>() {});
                }
            }
        } catch (Exception e) {
            logger.warn("Redis slot cache read error: {}", e.getMessage());
        }

        List<SlotWindow> windows = computeAvailableWindows(serviceId, cleanPin, date, durationMinutes);

        try {
            if (redisTemplate != null) {
                String json = objectMapper.writeValueAsString(windows);
                redisTemplate.opsForValue().set(cacheKey, json, REDIS_CACHE_TTL_SECONDS, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            logger.warn("Redis slot cache write error: {}", e.getMessage());
        }

        return windows;
    }

    private List<SlotWindow> computeAvailableWindows(UUID serviceId, String cleanPin, LocalDate date, Integer durationMinutes) {
        if (workerAvailabilityService == null) {
            return Collections.emptyList();
        }
        String pinScope = cleanPin != null ? cleanPin : GLOBAL_SCOPE;
        List<AvailableSlotDto> dynamic = workerAvailabilityService.getAvailableTimeSlots(
                date, serviceId, null, cleanPin, durationMinutes);
        if (dynamic == null || dynamic.isEmpty()) {
            return Collections.emptyList();
        }
        List<SlotWindow> result = new ArrayList<>();
        for (AvailableSlotDto s : dynamic) {
            int count = s.getAvailableWorkersCount() != null ? s.getAvailableWorkersCount() : 0;
            boolean avail = Boolean.TRUE.equals(s.getAvailable()) && count > 0;
            String windowKey = String.format("%s:%s:%s:%s", serviceId, pinScope, date, s.getStartTime());
            result.add(SlotWindow.builder()
                    .windowKey(windowKey)
                    .timeSlot(s.getTime())
                    .startTime(s.getStartTime())
                    .endTime(s.getEndTime())
                    .maxCapacity(count)
                    .availableCapacity(avail ? count : 0)
                    .available(avail)
                    .build());
        }
        return result;
    }

    /**
     * Background Sweeper running every 30 seconds to expire abandoned holds.
     */
    @Scheduled(fixedDelay = 30000)
    @Transactional
    public void expireAbandonedHolds() {
        Instant now = Instant.now();
        List<BookingSlot> expired = slotRepository.findExpiredHolds(now);
        if (expired != null && !expired.isEmpty()) {
            logger.info("SlotHoldSweeper: Expiring {} abandoned holds", expired.size());
            Set<String> affectedKeys = new HashSet<>();
            for (BookingSlot slot : expired) {
                slot.setStatus("EXPIRED");
                slotRepository.save(slot);
                if (slot.getServiceId() != null && slot.getSlotDate() != null) {
                    affectedKeys.add(slot.getServiceId() + "|" + slot.getSlotDate());
                } else if (slot.getWindowKey() != null) {
                    String[] parts = slot.getWindowKey().split(":");
                    if (parts.length >= 3) {
                        affectedKeys.add(parts[0] + "|" + parts[2]);
                    }
                }
            }
            for (String key : affectedKeys) {
                String[] p = key.split("\\|");
                if (p.length == 2) {
                    invalidateSlotCachePrefix(String.format("cache:slots:%s:*:%s*", p[0], p[1]));
                }
            }
            if (workerAvailabilityService != null) {
                workerAvailabilityService.invalidateCalendarCache();
            }
        }
    }

    private void invalidateCaches(UUID serviceId, LocalDate date) {
        Runnable run = () -> {
            if (serviceId != null && date != null) {
                invalidateSlotCachePrefix(String.format("cache:slots:%s:*:%s*", serviceId, date));
            }
            if (workerAvailabilityService != null) {
                workerAvailabilityService.invalidateCalendarCache();
            }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            run.run();
                        }
                    });
        } else {
            run.run();
        }
    }

    private void invalidateSlotCachePrefix(String pattern) {
        if (redisTemplate == null) return;
        try {
            org.springframework.data.redis.core.ScanOptions opts =
                    org.springframework.data.redis.core.ScanOptions.scanOptions().match(pattern).count(100).build();
            Set<String> keys = new LinkedHashSet<>();
            try (org.springframework.data.redis.core.Cursor<String> cursor = redisTemplate.scan(opts)) {
                if (cursor != null) {
                    while (cursor.hasNext()) {
                        keys.add(cursor.next());
                    }
                }
            }
            if (!keys.isEmpty()) {
                redisTemplate.delete(keys);
            }
        } catch (Exception ignored) {
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return java.security.MessageDigest.isEqual(
                a.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                b.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private LocalTime parseStartTime(String slotTime) {
        if (slotTime == null || slotTime.isBlank()) {
            throw new IllegalArgumentException("Slot time is required.");
        }
        String startPart = slotTime.contains("–")
                ? slotTime.split("–")[0].trim()
                : (slotTime.contains("-") ? slotTime.split("-")[0].trim() : slotTime.trim());
        Matcher matcher = TIME_PATTERN.matcher(startPart);
        if (matcher.find()) {
            int hrs = Integer.parseInt(matcher.group(1));
            int mins = Integer.parseInt(matcher.group(2));
            String mod = matcher.group(3);
            if (mod != null) {
                if ("PM".equalsIgnoreCase(mod) && hrs < 12) hrs += 12;
                if ("AM".equalsIgnoreCase(mod) && hrs == 12) hrs = 0;
            }
            if (hrs >= 0 && hrs <= 23 && mins >= 0 && mins <= 59) {
                return LocalTime.of(hrs, mins);
            }
        }
        throw new IllegalArgumentException("Invalid slot time format: " + slotTime);
    }
}
