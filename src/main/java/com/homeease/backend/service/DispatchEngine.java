package com.homeease.backend.service;

import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.BookingActorType;
import com.homeease.backend.model.enums.BookingEventType;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class DispatchEngine {

    private static final Logger logger = LoggerFactory.getLogger(DispatchEngine.class);

    private final WorkerRepository workerRepository;
    private final BookingRepository bookingRepository;
    private final AssignmentAttemptRepository assignmentAttemptRepository;
    private final RedisTemplate<String, String> redisTemplate;
    private final FcmNotificationService fcmNotificationService;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final BookingDomainEventService domainEventService;
    private final SimpMessagingTemplate messagingTemplate;
    private final BookingAssignmentService bookingAssignmentService;

    @Value("${homeease.dispatch.radius-meters:5000}")
    private double radiusMeters;

    @org.springframework.beans.factory.annotation.Autowired
    public DispatchEngine(WorkerRepository workerRepository,
                          BookingRepository bookingRepository,
                          AssignmentAttemptRepository assignmentAttemptRepository,
                          RedisTemplate<String, String> redisTemplate,
                          FcmNotificationService fcmNotificationService,
                          com.fasterxml.jackson.databind.ObjectMapper objectMapper,
                          BookingDomainEventService domainEventService,
                          SimpMessagingTemplate messagingTemplate,
                          @org.springframework.context.annotation.Lazy @org.springframework.beans.factory.annotation.Autowired(required = false) BookingAssignmentService bookingAssignmentService) {
        this.messagingTemplate = messagingTemplate;
        this.workerRepository = workerRepository;
        this.bookingRepository = bookingRepository;
        this.assignmentAttemptRepository = assignmentAttemptRepository;
        this.redisTemplate = redisTemplate;
        this.fcmNotificationService = fcmNotificationService;
        this.objectMapper = objectMapper;
        this.domainEventService = domainEventService;
        this.bookingAssignmentService = bookingAssignmentService;
    }

    public DispatchEngine(WorkerRepository workerRepository,
                          BookingRepository bookingRepository,
                          AssignmentAttemptRepository assignmentAttemptRepository,
                          RedisTemplate<String, String> redisTemplate,
                          FcmNotificationService fcmNotificationService,
                          com.fasterxml.jackson.databind.ObjectMapper objectMapper,
                          BookingDomainEventService domainEventService,
                          SimpMessagingTemplate messagingTemplate) {
        this(workerRepository, bookingRepository, assignmentAttemptRepository, redisTemplate,
             fcmNotificationService, objectMapper, domainEventService, messagingTemplate, null);
    }

    @Transactional
    public void triggerSpatialDispatch(Booking booking, UUID targetSubServiceId) {
        if (bookingAssignmentService != null) {
            logger.info("Delegating spatial dispatch for Booking {} to BookingAssignmentService", booking.getBookingId());
            bookingAssignmentService.dispatchInstantBooking(booking, targetSubServiceId);
            return;
        }

        logger.info("Initiating 5km spatial candidate matching engine for Booking {}", booking.getBookingId());

        List<Worker> candidates = new ArrayList<>();

        // 1. Attempt Redis GEOSEARCH first
        try {
            double radiusKm = radiusMeters > 0 ? radiusMeters / 1000.0 : 5.0;
            Circle area = new Circle(new org.springframework.data.geo.Point(booking.getUserLng(), booking.getUserLat()), new Distance(radiusKm, Metrics.KILOMETERS));
            GeoResults<RedisGeoCommands.GeoLocation<String>> results = redisTemplate.opsForGeo().radius("active_workers_geo", area);
            if (results != null && !results.getContent().isEmpty()) {
                for (var result : results.getContent()) {
                    UUID workerId = UUID.fromString(result.getContent().getName());
                    workerRepository.findById(workerId).ifPresent(candidates::add);
                }
            }
        } catch (Exception e) {
            logger.warn("Redis GEOSEARCH query fallback to PostGIS native SQL: {}", e.getMessage());
        }

        // 2. Spatial / Candidate Query
        if (candidates.isEmpty()) {
            try {
                if (targetSubServiceId != null) {
                    candidates = workerRepository.findCandidateWorkersNearby(
                            targetSubServiceId.toString(),
                            booking.getUserLat(),
                            booking.getUserLng(),
                            radiusMeters
                    );
                } else if (booking.getService() != null) {
                    candidates = workerRepository.findCandidateWorkersNearbyByServiceId(
                            booking.getService().getServiceId().toString(),
                            booking.getUserLat(),
                            booking.getUserLng(),
                            radiusMeters
                    );
                }
            } catch (Exception e) {
                logger.warn("Spatial candidate query fallback: {}", e.getMessage());
                candidates = workerRepository.findByIsOnlineTrueAndIsVerifiedTrue();
            }
        }

        if (candidates.isEmpty()) {
            logger.warn("No available candidate workers found within 5km for booking {}", booking.getBookingId());
            booking.setStatus(BookingStage.WORKER_NOT_FOUND);
            bookingRepository.save(booking);

            domainEventService.recordEvent(
                    booking,
                    BookingEventType.DISPATCH_UNSUCCESSFUL,
                    BookingStage.SEARCHING,
                    BookingStage.WORKER_NOT_FOUND,
                    BookingActorType.SYSTEM,
                    null
            );
            return;
        }

        // 3. Dispatch candidate alerts
        for (Worker candidate : candidates) {
            AssignmentAttempt attempt = AssignmentAttempt.builder()
                    .booking(booking)
                    .worker(candidate)
                    .accepted(null)
                    .build();
            assignmentAttemptRepository.save(attempt);

            fcmNotificationService.sendPushNotification(
                    candidate.getUser().getUserId(),
                    "New Nearby Job Request!",
                    "A customer requested " + booking.getService().getName() + " near your location. Accept now!"
            );

            try {
                String serviceName = booking.getService() != null ? booking.getService().getName() : "Home Service";
                String customerName = booking.getRecipientName() != null && !booking.getRecipientName().isBlank()
                        ? booking.getRecipientName()
                        : (booking.getUser() != null ? booking.getUser().getFullName() : "Customer");
                String customerPhone = booking.getRecipientPhone() != null && !booking.getRecipientPhone().isBlank()
                        ? booking.getRecipientPhone()
                        : (booking.getUser() != null ? booking.getUser().getPhoneNumber() : "");
                String customerAddress = booking.getRecipientAddress() != null && !booking.getRecipientAddress().isBlank()
                        ? booking.getRecipientAddress()
                        : "Customer Location";

                Map<String, Object> payload = new HashMap<>();
                payload.put("type", "NEW_JOB_REQUEST");
                payload.put("bookingId", booking.getBookingId().toString());
                payload.put("serviceName", serviceName);
                payload.put("subServiceName", serviceName);
                payload.put("bookingType", booking.getBookingType() != null ? booking.getBookingType().name() : "INSTANT");
                payload.put("totalAmount", booking.getTotalAmount());
                payload.put("customerName", customerName);
                payload.put("customerPhone", customerPhone);
                payload.put("customerAddress", customerAddress);
                payload.put("customerLat", booking.getUserLat());
                payload.put("customerLng", booking.getUserLng());
                payload.put("userLat", booking.getUserLat());
                payload.put("userLng", booking.getUserLng());
                payload.put("status", booking.getStatus() != null ? booking.getStatus().name() : "SEARCHING");
                if (booking.getScheduledAt() != null) {
                    payload.put("scheduledAt", booking.getScheduledAt().toString());
                }
                if (booking.getCreatedAt() != null) {
                    payload.put("createdAt", booking.getCreatedAt().toString());
                }

                messagingTemplate.convertAndSend("/topic/worker/" + candidate.getWorkerId() + "/requests", payload);
                if (candidate.getUser() != null && candidate.getUser().getUserId() != null) {
                    messagingTemplate.convertAndSend("/topic/worker/" + candidate.getUser().getUserId() + "/requests", payload);
                }
            } catch (Exception e) {
                logger.debug("WebSocket broadcast skipped in DispatchEngine: {}", e.getMessage());
            }
        }
    }

    @Transactional
    public Booking handleWorkerAcceptance(UUID bookingId, UUID workerUserId) {
        if (bookingAssignmentService != null) {
            return bookingAssignmentService.handleWorkerAcceptance(bookingId, workerUserId);
        }

        // P0-1: Pessimistic write lock — SELECT ... FOR UPDATE ensures only one concurrent
        // worker acceptance wins. The second caller blocks here, then re-reads ACCEPTED
        // and falls through to the status check below.
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new RuntimeException("Booking not found"));

        if (booking.getStatus() != BookingStage.SEARCHING &&
            booking.getStatus() != BookingStage.REQUESTED &&
            booking.getStatus() != BookingStage.PENDING) {
            throw new RuntimeException("Booking is no longer searching for workers");
        }

        Worker worker = workerRepository.findByUser_UserId(workerUserId)
                .orElseThrow(() -> new RuntimeException("Worker profile not found"));

        // Generate 4-digit PIN code for service verification
        String pinCode = String.format("%04d", new SecureRandom().nextInt(10000));

        booking.setWorker(worker);
        booking.setStatus(BookingStage.ACCEPTED);
        booking.setPinCode(pinCode);
        bookingRepository.save(booking);

        // Record authoritative domain event
        domainEventService.recordEvent(
                booking,
                BookingEventType.PARTNER_ACCEPTED,
                BookingStage.SEARCHING,
                BookingStage.ACCEPTED,
                BookingActorType.WORKER,
                worker.getUser() != null ? worker.getUser().getUserId() : workerUserId
        );

        // Record attempt acceptance
        assignmentAttemptRepository.findByBooking_BookingIdAndWorker_WorkerId(bookingId, worker.getWorkerId())
                .ifPresent(attempt -> {
                    attempt.setAccepted(true);
                    attempt.setRespondedAt(Instant.now());
                    assignmentAttemptRepository.save(attempt);
                });

        fcmNotificationService.sendPushNotification(
                booking.getUser().getUserId(),
                "Worker Assigned!",
                "Worker " + worker.getUser().getFullName() + " accepted your booking request. Your 4-digit start PIN appears in the app when your partner arrives."
        );

        // Cache active tracking assignment in Redis for live tracking verification (INSTANT bookings only)
        if (booking.getBookingType() != com.homeease.backend.model.enums.BookingType.SCHEDULED) {
            try {
                Map<String, Object> assignment = new HashMap<>();
                assignment.put("bookingId", bookingId.toString());
                assignment.put("bookingType", booking.getBookingType() != null
                        ? booking.getBookingType().name()
                        : com.homeease.backend.model.enums.BookingType.INSTANT.name());
                assignment.put("workerId", worker.getWorkerId().toString());
                assignment.put("userId", worker.getUser().getUserId().toString());
                assignment.put("customerId", booking.getUser().getUserId().toString());
                assignment.put("status", "ACCEPTED");
                assignment.put("trackingActive", false);
                assignment.put("acceptedAt", Instant.now().toString());
                if (booking.getUserLocation() != null) {
                    assignment.put("customerLat", booking.getUserLocation().getY());
                    assignment.put("customerLng", booking.getUserLocation().getX());
                }

                String json = objectMapper.writeValueAsString(assignment);
                redisTemplate.opsForValue().set("tracking:assignment:" + bookingId, json, java.time.Duration.ofHours(24));
            } catch (Exception e) {
                logger.warn("Could not cache active booking tracking assignment in Redis for booking {}: {}", bookingId, e.getMessage());
            }
        }

        return booking;
    }

    @Transactional
    public void handleWorkerRejection(UUID bookingId, UUID workerUserId, UUID targetSubServiceId) {
        if (bookingAssignmentService != null) {
            bookingAssignmentService.handleWorkerRejection(bookingId, workerUserId, targetSubServiceId);
            return;
        }

        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new RuntimeException("Booking not found"));

        Worker worker = workerRepository.findByUser_UserId(workerUserId)
                .orElseThrow(() -> new RuntimeException("Worker profile not found"));

        // Auth: only a worker who was actually dispatched to this booking may reject it.
        // This prevents a malicious worker from triggering the lockout penalty on another
        // worker, or causing unnecessary re-dispatch cycles.
        assignmentAttemptRepository
                .findByBooking_BookingIdAndWorker_WorkerId(bookingId, worker.getWorkerId())
                .orElseThrow(() -> new SecurityException(
                        "Worker " + workerUserId + " was not dispatched to booking " + bookingId));

        // Apply 1-Hour Disciplinary Lockout Penalty
        worker.setBlockedUntil(Instant.now().plus(1, ChronoUnit.HOURS));
        worker.setIsOnline(false);
        workerRepository.save(worker);

        try {
            redisTemplate.opsForGeo().remove("active_workers_geo", worker.getWorkerId().toString());
        } catch (Exception ignored) {}

        logger.info("Worker {} penalized with 1-hour lockout block for rejecting booking {}", worker.getWorkerId(), bookingId);

        // Record attempt rejection
        assignmentAttemptRepository.findByBooking_BookingIdAndWorker_WorkerId(bookingId, worker.getWorkerId())
                .ifPresent(attempt -> {
                    attempt.setAccepted(false);
                    attempt.setRespondedAt(Instant.now());
                    assignmentAttemptRepository.save(attempt);
                });

        // Re-trigger spatial matching for remaining candidates
        triggerSpatialDispatch(booking, targetSubServiceId);
    }

    @Transactional(readOnly = true)
    public List<com.homeease.backend.dto.WorkerDto.WorkerBookingRequestResponse> getPendingRequestsForWorker(UUID userId) {
        if (bookingAssignmentService != null) {
            return bookingAssignmentService.getPendingRequestsForWorker(userId);
        }

        Worker worker = workerRepository.findByUser_UserId(userId).orElse(null);
        if (worker == null) {
            return Collections.emptyList();
        }

        List<AssignmentAttempt> attempts = assignmentAttemptRepository.findByWorker_WorkerIdAndAcceptedIsNull(worker.getWorkerId());
        List<com.homeease.backend.dto.WorkerDto.WorkerBookingRequestResponse> requests = new ArrayList<>();

        for (AssignmentAttempt attempt : attempts) {
            Booking booking = attempt.getBooking();
            if (booking != null && (booking.getStatus() == BookingStage.SEARCHING ||
                                    booking.getStatus() == BookingStage.REQUESTED ||
                                    booking.getStatus() == BookingStage.PENDING)) {
                String serviceName = booking.getService() != null ? booking.getService().getName() : "Home Service";
                String customerName = booking.getRecipientName() != null && !booking.getRecipientName().isBlank()
                        ? booking.getRecipientName()
                        : (booking.getUser() != null ? booking.getUser().getFullName() : "Customer");
                String customerPhone = booking.getRecipientPhone() != null && !booking.getRecipientPhone().isBlank()
                        ? booking.getRecipientPhone()
                        : (booking.getUser() != null ? booking.getUser().getPhoneNumber() : "");
                String customerAddress = booking.getRecipientAddress() != null && !booking.getRecipientAddress().isBlank()
                        ? booking.getRecipientAddress()
                        : "Customer Location";

                requests.add(com.homeease.backend.dto.WorkerDto.WorkerBookingRequestResponse.builder()
                        .bookingId(booking.getBookingId())
                        .bookingType(booking.getBookingType() != null ? booking.getBookingType().name() : "INSTANT")
                        .status(booking.getStatus().name())
                        .serviceName(serviceName)
                        .subServiceName(serviceName)
                        .customerName(customerName)
                        .customerPhone(customerPhone)
                        .customerAddress(customerAddress)
                        .userLat(booking.getUserLat())
                        .userLng(booking.getUserLng())
                        .totalAmount(booking.getTotalAmount())
                        .scheduledAt(booking.getScheduledAt())
                        .scheduledEndAt(booking.getScheduledEndAt())
                        .estimatedArrivalMinutes(booking.getEstimatedArrivalMinutes())
                        .createdAt(booking.getCreatedAt())
                        .build());
            }
        }
        return requests;
    }
}
