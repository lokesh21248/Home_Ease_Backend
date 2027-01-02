package com.homeease.backend.controller;

import com.homeease.backend.dto.AuthDto.ApiResponse;
import com.homeease.backend.dto.WorkerDto.*;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.security.SecurityUtils;
import com.homeease.backend.service.WorkerAvailabilityService;
import com.homeease.backend.service.WorkerService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping({"/api/v1/workers", "/api/workers"})
@CrossOrigin(origins = "*")
public class WorkerAvailabilityController {

    private final WorkerAvailabilityService availabilityService;
    private final WorkerRepository workerRepository;
    private final JwtService jwtService;
    private final WorkerService workerService;

    public WorkerAvailabilityController(WorkerAvailabilityService availabilityService,
                                        WorkerRepository workerRepository,
                                        JwtService jwtService) {
        this(availabilityService, workerRepository, jwtService, null);
    }

    @Autowired
    public WorkerAvailabilityController(WorkerAvailabilityService availabilityService,
                                        WorkerRepository workerRepository,
                                        JwtService jwtService,
                                        WorkerService workerService) {
        this.availabilityService = availabilityService;
        this.workerRepository = workerRepository;
        this.jwtService = jwtService;
        this.workerService = workerService;
    }

    private Optional<UUID> findExistingWorkerId(UUID headerUserId, UUID queryUserId) {
        UUID finalUserId = SecurityUtils.resolveAuthenticatedUserId(
                queryUserId,
                headerUserId != null ? headerUserId.toString() : null
        );
        return workerRepository.findByUser_UserId(finalUserId)
                .or(() -> workerRepository.findById(finalUserId))
                .map(Worker::getWorkerId);
    }

    private UUID resolveOrEnsureWorkerId(UUID headerUserId, UUID queryUserId) {
        UUID finalUserId = SecurityUtils.resolveAuthenticatedUserId(
                queryUserId,
                headerUserId != null ? headerUserId.toString() : null
        );
        if (workerService != null) {
            return workerService.ensureWorkerProfileExists(finalUserId).getWorkerId();
        }
        return workerRepository.findByUser_UserId(finalUserId)
                .or(() -> workerRepository.findById(finalUserId))
                .map(Worker::getWorkerId)
                .orElseThrow(() -> new ResourceNotFoundException("Worker profile not found for user: " + finalUserId));
    }

    private UUID resolveWorkerId(String authHeader, UUID headerUserId, UUID queryUserId) {
        UUID finalUserId = SecurityUtils.resolveAuthenticatedUserId(
                queryUserId,
                headerUserId != null ? headerUserId.toString() : null
        );
        Worker worker = workerRepository.findByUser_UserId(finalUserId)
                .or(() -> workerRepository.findById(finalUserId))
                .orElseThrow(() -> new ResourceNotFoundException("Worker profile not found for user: " + finalUserId));
        return worker.getWorkerId();
    }

    /**
     * GET /api/v1/workers/availability
     * Fetch weekly working hours, break times, and days for worker.
     */
    @GetMapping("/availability")
    public ResponseEntity<ApiResponse<List<DayScheduleDto>>> getWeeklyAvailability(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        Optional<UUID> workerIdOpt = findExistingWorkerId(headerUserId, queryUserId);
        List<DayScheduleDto> schedule = workerIdOpt
                .map(availabilityService::getWorkerAvailability)
                .orElseGet(List::of);
        return ResponseEntity.ok(ApiResponse.<List<DayScheduleDto>>builder()
                .status("SUCCESS")
                .data(schedule)
                .build());
    }

    /**
     * POST /api/v1/workers/availability
     * Update weekly working calendar, hours, and break times.
     */
    @PostMapping("/availability")
    public ResponseEntity<ApiResponse<List<DayScheduleDto>>> saveWeeklyAvailability(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @Valid @RequestBody SaveWeeklyAvailabilityRequest request) {
        UUID workerId = resolveOrEnsureWorkerId(headerUserId, queryUserId);
        List<DayScheduleDto> updated = availabilityService.saveWorkerAvailability(workerId, request.getSchedule());
        return ResponseEntity.ok(ApiResponse.<List<DayScheduleDto>>builder()
                .status("SUCCESS")
                .message("Weekly availability updated successfully.")
                .data(updated)
                .build());
    }

    /**
     * GET /api/v1/workers/availability/dates?startDate=YYYY-MM-DD&endDate=YYYY-MM-DD
     * Fetch worker's saved per-date slot selections (Morning / Afternoon / Evening windows).
     */
    @GetMapping("/availability/dates")
    public ResponseEntity<ApiResponse<List<DateAvailabilityResponse>>> getDateAvailability(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestParam(value = "startDate", required = false)
            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(value = "endDate", required = false)
            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate endDate) {
        Optional<UUID> workerIdOpt = findExistingWorkerId(headerUserId, queryUserId);
        LocalDate effectiveStart = startDate != null ? startDate : LocalDate.now(WorkerAvailabilityService.IST_ZONE);
        LocalDate effectiveEnd = endDate != null ? endDate : effectiveStart.plusDays(13);
        List<DateAvailabilityResponse> dates = workerIdOpt
                .map(wid -> availabilityService.getWorkerDateAvailability(wid, effectiveStart, effectiveEnd))
                .orElseGet(List::of);
        return ResponseEntity.ok(ApiResponse.<List<DateAvailabilityResponse>>builder()
                .status("SUCCESS")
                .data(dates)
                .build());
    }

    /**
     * PUT /api/v1/workers/availability/dates/{date}
     * Persist exact per-date Morning / Afternoon / Evening slot windows for the authenticated worker.
     */
    @PutMapping("/availability/dates/{date}")
    public ResponseEntity<ApiResponse<DateAvailabilityResponse>> saveDateAvailabilityByPath(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @PathVariable("date")
            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestBody(required = false) SaveDateAvailabilityRequest request) {
        UUID workerId = resolveOrEnsureWorkerId(headerUserId, queryUserId);
        DateAvailabilityResponse saved = availabilityService.saveWorkerDateAvailability(
                workerId,
                date,
                request != null ? request.getServiceId() : null,
                request != null ? request.getTimezone() : null,
                request != null ? request.getSlots() : List.of());
        return ResponseEntity.ok(ApiResponse.<DateAvailabilityResponse>builder()
                .status("SUCCESS")
                .message("Date availability saved successfully.")
                .data(saved)
                .build());
    }

    /**
     * POST /api/v1/workers/availability/dates
     * Persist exact per-date Morning / Afternoon / Evening slot windows (body supplies date).
     */
    @PostMapping("/availability/dates")
    public ResponseEntity<ApiResponse<DateAvailabilityResponse>> saveDateAvailability(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestBody SaveDateAvailabilityRequest request) {
        UUID workerId = resolveOrEnsureWorkerId(headerUserId, queryUserId);
        if (request == null || request.getDate() == null) {
            throw new IllegalArgumentException("date is required when saving per-date availability.");
        }
        DateAvailabilityResponse saved = availabilityService.saveWorkerDateAvailability(
                workerId,
                request.getDate(),
                request.getServiceId(),
                request.getTimezone(),
                request.getSlots());
        return ResponseEntity.ok(ApiResponse.<DateAvailabilityResponse>builder()
                .status("SUCCESS")
                .message("Date availability saved successfully.")
                .data(saved)
                .build());
    }

    /**
     * GET /api/v1/workers/time-off
     * Get blocked dates / time off.
     */
    @GetMapping("/time-off")
    public ResponseEntity<ApiResponse<List<TimeOffResponse>>> getTimeOff(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        Optional<UUID> workerIdOpt = findExistingWorkerId(headerUserId, queryUserId);
        List<TimeOffResponse> timeOffList = workerIdOpt
                .map(availabilityService::getWorkerTimeOff)
                .orElseGet(List::of);
        return ResponseEntity.ok(ApiResponse.<List<TimeOffResponse>>builder()
                .status("SUCCESS")
                .data(timeOffList)
                .build());
    }

    /**
     * POST /api/v1/workers/time-off
     * Block specific dates / request time off.
     */
    @PostMapping("/time-off")
    public ResponseEntity<ApiResponse<TimeOffResponse>> addTimeOff(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @Valid @RequestBody TimeOffRequest request) {
        UUID workerId = resolveOrEnsureWorkerId(headerUserId, queryUserId);
        TimeOffResponse created = availabilityService.addWorkerTimeOff(workerId, request);
        return ResponseEntity.ok(ApiResponse.<TimeOffResponse>builder()
                .status("SUCCESS")
                .message("Time off recorded successfully.")
                .data(created)
                .build());
    }

    /**
     * DELETE /api/v1/workers/time-off/{id}
     * Unblock dates.
     */
    @DeleteMapping("/time-off/{id}")
    public ResponseEntity<ApiResponse<String>> deleteTimeOff(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @PathVariable("id") UUID timeOffId) {
        UUID workerId = resolveWorkerId(authHeader, headerUserId, queryUserId);
        availabilityService.deleteWorkerTimeOff(workerId, timeOffId);
        return ResponseEntity.ok(ApiResponse.<String>builder()
                .status("SUCCESS")
                .message("Time off deleted successfully.")
                .build());
    }

    /**
     * GET /api/v1/workers/schedule/today
     * Display today's work schedule.
     */
    @GetMapping("/schedule/today")
    public ResponseEntity<ApiResponse<WorkerTodayScheduleResponse>> getTodaySchedule(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        Optional<UUID> workerIdOpt = findExistingWorkerId(headerUserId, queryUserId);
        WorkerTodayScheduleResponse schedule = workerIdOpt
                .map(availabilityService::getTodaySchedule)
                .orElseGet(() -> WorkerTodayScheduleResponse.builder()
                        .date(LocalDate.now(WorkerAvailabilityService.IST_ZONE).toString())
                        .totalJobsToday(0)
                        .completedCount(0)
                        .schedule(List.of())
                        .build());
        return ResponseEntity.ok(ApiResponse.<WorkerTodayScheduleResponse>builder()
                .status("SUCCESS")
                .data(schedule)
                .build());
    }

    /**
     * GET /api/v1/workers/schedule/upcoming
     * View upcoming bookings.
     */
    @GetMapping("/schedule/upcoming")
    public ResponseEntity<ApiResponse<List<WorkerScheduleSlotDto>>> getUpcomingSchedule(
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestHeader(value = "X-User-Id", required = false) UUID headerUserId,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        Optional<UUID> workerIdOpt = findExistingWorkerId(headerUserId, queryUserId);
        List<WorkerScheduleSlotDto> upcoming = workerIdOpt
                .map(availabilityService::getUpcomingSchedule)
                .orElseGet(List::of);
        return ResponseEntity.ok(ApiResponse.<List<WorkerScheduleSlotDto>>builder()
                .status("SUCCESS")
                .data(upcoming)
                .build());
    }
}
