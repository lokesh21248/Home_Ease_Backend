package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.exception.BookingNoLongerAvailableException;
import com.homeease.backend.exception.JobAlreadyAcceptedException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.Builder;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
public class InstantAcceptService {

    private static final Logger logger = LoggerFactory.getLogger(InstantAcceptService.class);

    private final BookingRepository bookingRepository;
    private final WorkerRepository workerRepository;
    private final BookingAssignmentRepository assignmentRepository;
    private final BookingDomainEventService domainEventService;
    private final SimpMessagingTemplate messagingTemplate;
    private final FcmNotificationService fcmNotificationService;
    private final RedisTemplate<String, String> redisTemplate;
    private final ObjectMapper objectMapper;
    private final TrackingService trackingService;

    @PersistenceContext
    private EntityManager entityManager;

    /** Optional so directly-constructed instances (unit tests) keep their previous behaviour. */
    @Autowired(required = false)
    private WorkerAcceptanceGuard acceptanceGuard;

    public void setAcceptanceGuard(WorkerAcceptanceGuard acceptanceGuard) {
        this.acceptanceGuard = acceptanceGuard;
    }

    /** Gives the post-commit customer notification its own transaction (FCM writes a row). Optional, like the guard. */
    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    @Autowired
    public InstantAcceptService(BookingRepository bookingRepository,
                                WorkerRepository workerRepository,
                                BookingAssignmentRepository assignmentRepository,
                                BookingDomainEventService domainEventService,
                                SimpMessagingTemplate messagingTemplate,
                                FcmNotificationService fcmNotificationService,
                                RedisTemplate<String, String> redisTemplate,
                                ObjectMapper objectMapper,
                                @Autowired(required = false) TrackingService trackingService) {
        this.bookingRepository = bookingRepository;
        this.workerRepository = workerRepository;
        this.assignmentRepository = assignmentRepository;
        this.domainEventService = domainEventService;
        this.messagingTemplate = messagingTemplate;
        this.fcmNotificationService = fcmNotificationService;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.trackingService = trackingService;
    }

    public InstantAcceptService(BookingRepository bookingRepository,
                                WorkerRepository workerRepository,
                                BookingAssignmentRepository assignmentRepository,
                                BookingDomainEventService domainEventService,
                                SimpMessagingTemplate messagingTemplate,
                                FcmNotificationService fcmNotificationService,
                                RedisTemplate<String, String> redisTemplate,
                                ObjectMapper objectMapper) {
        this(bookingRepository, workerRepository, assignmentRepository, domainEventService,
             messagingTemplate, fcmNotificationService, redisTemplate, objectMapper, null);
    }

    /**
     * What the accepting partner is told. It deliberately carries NO service-start PIN: that code belongs to the
     * customer, who shows it to the partner at the door (it is issued, hashed and attempt-limited on arrival).
     */
    @Getter
    @Builder
    public static class AcceptBookingResult {
        private final boolean success;
        private final UUID bookingId;
        private final UUID workerId;
        private final String workerName;
        private final int version;
        private final String message;
        /** True when this call only re-confirmed an assignment the same partner already held (a retry). */
        private final boolean alreadyAccepted;
    }

    private static boolean isHeldBy(Booking booking, UUID workerUserId) {
        Worker held = booking.getWorker();
        return held != null && held.getUser() != null && workerUserId != null
                && workerUserId.equals(held.getUser().getUserId());
    }

    /** Stages in which a partner is genuinely assigned (as opposed to cancelled/expired/completed). */
    private static boolean isActiveAssignmentStage(BookingStage stage) {
        return stage == BookingStage.ACCEPTED || stage == BookingStage.CONFIRMED
                || stage == BookingStage.ON_THE_WAY || stage == BookingStage.ARRIVED
                || stage == BookingStage.IN_PROGRESS;
    }

    /**
     * Atomically claims an instant booking for a worker.
     * Complies with Non-negotiable Rules:
     * - Rule #3: pg_advisory_xact_lock (transaction-level).
     * - Rule #8: Guarded write bumping booking.version and appending booking_event.
     * Guarantees that when multiple workers accept concurrently, exactly one succeeds
     * and all other callers receive JobAlreadyAcceptedException ("job taken").
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AcceptBookingResult acceptBooking(UUID bookingId, UUID workerUserId) {
        String lockKey = "booking_accept:" + bookingId;

        // 1. Transaction-level Postgres advisory lock
        // Serializes concurrent acceptance attempts for this specific booking across all API instances
        entityManager.createNativeQuery("SELECT pg_advisory_xact_lock(hashtext(:lockKey))")
                .setParameter("lockKey", lockKey)
                .getSingleResult();

        // 2. Pessimistic read with SELECT ... FOR UPDATE
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        // 3. Idempotency and race gate (the booking row is locked, so this decision cannot race).
        if (booking.getStatus() != BookingStage.SEARCHING &&
            booking.getStatus() != BookingStage.REQUESTED &&
            booking.getStatus() != BookingStage.PENDING) {
            if (isHeldBy(booking, workerUserId) && isActiveAssignmentStage(booking.getStatus())) {
                // A retry by the partner who already holds this booking (double tap, retried request, lost
                // response): answer with the existing assignment. No new PIN, event, tracking session or
                // notification is created.
                logger.info("Worker {} re-confirmed existing acceptance of booking {} (status {}).",
                        workerUserId, bookingId, booking.getStatus());
                Worker held = booking.getWorker();
                return AcceptBookingResult.builder()
                        .success(true)
                        .alreadyAccepted(true)
                        .bookingId(booking.getBookingId())
                        .workerId(held.getWorkerId())
                        .workerName(held.getUser().getFullName() != null ? held.getUser().getFullName() : "HomeEase Partner")
                        .version(booking.getVersion() != null ? booking.getVersion() : 0)
                        .message("Job already accepted by you.")
                        .build();
            }
            if (booking.getWorker() != null && isActiveAssignmentStage(booking.getStatus())) {
                logger.warn("Worker {} attempted to accept booking {}, but status is already {}. Rejected as JOB_TAKEN.",
                        workerUserId, bookingId, booking.getStatus());
                throw new JobAlreadyAcceptedException("This job has already been accepted by another partner.");
            }
            logger.warn("Worker {} attempted to accept booking {} in status {}. Rejected as no longer available.",
                    workerUserId, bookingId, booking.getStatus());
            throw new BookingNoLongerAvailableException(
                    "This booking is no longer available. Current status: " + booking.getStatus());
        }

        Worker worker = workerRepository.findByUser_UserId(workerUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Worker profile not found for user: " + workerUserId));

        // 3b. A worker may hold only one in-flight instant job: serialised per worker (advisory lock), checked
        // after the booking lock so the lock order is always booking -> worker
        if (acceptanceGuard != null) {
            acceptanceGuard.ensureWorkerFree(worker.getWorkerId(), booking);
            acceptanceGuard.ensureNoScheduleConflict(worker.getWorkerId(), booking);
        }

        // 4. Generate 4-digit verification PIN
        String pinCode = String.format("%04d", new SecureRandom().nextInt(10000));
        Instant now = Instant.now();

        // 5. Guarded write: Assign winning worker, bump version (Rule #8)
        int currentVersion = booking.getVersion() != null ? booking.getVersion() : 0;
        booking.setWorker(worker);
        booking.setStatus(BookingStage.ACCEPTED);
        booking.setWorkerAssignedAt(now);
        booking.setPinCode(pinCode);
        booking.setVersion(currentVersion + 1);
        booking = bookingRepository.save(booking);

        // 6. Append booking_event (Rule #8)
        try {
            domainEventService.recordEvent(
                    booking,
                    BookingEventType.PARTNER_ACCEPTED,
                    BookingStage.SEARCHING,
                    BookingStage.ACCEPTED,
                    BookingActorType.WORKER,
                    workerUserId
            );
        } catch (Exception e) {
            logger.warn("Domain event recording skipped: {}", e.getMessage());
        }

        // 7. Update winning assignment to ACCEPTED
        assignmentRepository.findByBooking_BookingIdAndWorker_WorkerId(bookingId, worker.getWorkerId())
                .ifPresent(a -> {
                    a.setStatus(AssignmentStatus.ACCEPTED);
                    a.setRespondedAt(now);
                    a.setAcceptedAt(now);
                    assignmentRepository.save(a);
                });

        // 8. Atomically DROP all competing pending assignments for this booking
        assignmentRepository.dropOtherPendingAssignments(bookingId, worker.getWorkerId(), AssignmentStatus.DROPPED, now);

        // 9. Cache active tracking in Redis (never the customer's PIN)
        cacheTrackingAssignment(booking, worker);

        // 9b. Initialize authoritative tracking session
        if (trackingService != null) {
            try {
                trackingService.createTrackingSession(booking);
            } catch (Exception e) {
                logger.warn("Tracking session creation skipped in InstantAccept: {}", e.getMessage());
            }
        }

        // 10. Notify customer & broadcast update
        notifyCustomerAndBroadcast(booking, worker);

        String workerName = worker.getUser() != null ? worker.getUser().getFullName() : "HomeEase Partner";
        logger.info("Atomic acceptance WON: Worker {} successfully assigned to booking {} (version bumped to {})",
                worker.getWorkerId(), bookingId, booking.getVersion());

        return AcceptBookingResult.builder()
                .success(true)
                .alreadyAccepted(false)
                .bookingId(booking.getBookingId())
                .workerId(worker.getWorkerId())
                .workerName(workerName)
                .version(booking.getVersion())
                .message("Job accepted successfully.")
                .build();
    }

    private void cacheTrackingAssignment(Booking booking, Worker worker) {
        if (booking == null || booking.getBookingType() == com.homeease.backend.model.enums.BookingType.SCHEDULED) {
            return;
        }
        try {
            Map<String, Object> assignment = new HashMap<>();
            assignment.put("bookingId", booking.getBookingId().toString());
            assignment.put("bookingType", booking.getBookingType() != null
                    ? booking.getBookingType().name()
                    : com.homeease.backend.model.enums.BookingType.INSTANT.name());
            assignment.put("workerId", worker.getWorkerId().toString());
            assignment.put("userId", worker.getUser() != null ? worker.getUser().getUserId().toString() : "");
            assignment.put("customerId", booking.getUser() != null ? booking.getUser().getUserId().toString() : "");
            assignment.put("status", "ACCEPTED");
            assignment.put("trackingActive", false);
            assignment.put("acceptedAt", Instant.now().toString());
            if (booking.getUserLocation() != null) {
                assignment.put("customerLat", booking.getUserLocation().getY());
                assignment.put("customerLng", booking.getUserLocation().getX());
            }

            String json = objectMapper.writeValueAsString(assignment);
            redisTemplate.opsForValue().set("tracking:assignment:" + booking.getBookingId(), json, Duration.ofHours(24));
        } catch (Exception e) {
            logger.warn("Redis tracking assignment cache error: {}", e.getMessage());
        }
    }

    private void notifyCustomerAndBroadcast(Booking booking, Worker worker) {
        String workerName = worker.getUser() != null ? worker.getUser().getFullName() : "HomeEase Partner";
        UUID customerId = booking.getUser() != null ? booking.getUser().getUserId() : null;

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "WORKER_ASSIGNED");
        payload.put("bookingId", booking.getBookingId().toString());
        payload.put("workerId", worker.getWorkerId().toString());
        payload.put("workerName", workerName);
        payload.put("workerPhone", worker.getUser() != null ? worker.getUser().getPhoneNumber() : "");
        payload.put("status", "ACCEPTED");
        // No PIN here: this payload goes to the shared booking topic. The PIN is issued on arrival and delivered
        // only on the customer's private channel.

        // Only after the acceptance has committed: if the commit fails (for example the booking changed underneath),
        // the customer must not have been told a partner is on the way.
        UUID bookingId = booking.getBookingId();
        AfterCommit.run(transactionManager, "worker-assigned notification for booking " + bookingId, () -> {
            try {
                messagingTemplate.convertAndSend("/topic/booking/" + bookingId, payload);
                if (customerId != null) {
                    messagingTemplate.convertAndSend("/topic/customer/" + customerId + "/booking", payload);
                    fcmNotificationService.sendPushNotification(
                            customerId,
                            "Partner Assigned!",
                            workerName + " has accepted your booking."
                    );
                }
            } catch (Exception e) {
                logger.debug("Customer assignment notification skipped: {}", e.getMessage());
            }
        });
    }
}

