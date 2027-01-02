package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingDto.NearbyWorkerDto;
import com.homeease.backend.dto.WorkerDto.WorkerBookingRequestResponse;
import com.homeease.backend.exception.BookingNoLongerAvailableException;
import com.homeease.backend.exception.JobAlreadyAcceptedException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import jakarta.persistence.EntityManager;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class BookingAssignmentService {

    private static final Logger logger = LoggerFactory.getLogger(BookingAssignmentService.class);

    private final WorkerRepository workerRepository;
    private final WorkerServiceLinkRepository workerServiceLinkRepository;
    private final BookingRepository bookingRepository;
    private final BookingAssignmentRepository assignmentRepository;
    private final ReviewRepository reviewRepository;
    private final NotificationDeliveryRepository deliveryRepository;
    private final RedisTemplate<String, String> redisTemplate;
    private final FcmNotificationService fcmNotificationService;
    private final BookingDomainEventService domainEventService;
    private final SimpMessagingTemplate messagingTemplate;
    private final BookingOtpService bookingOtpService;
    private final ObjectMapper objectMapper;
    private final DispatchAuditLogRepository auditLogRepository;
    private final TrackingService trackingService;

    @Value("${homeease.dispatch.radius-meters:5000}")
    private double radiusMeters = 5000.0;

    // Radius expansion tiers (meters): 5km → 10km → 15km → 20km (Task 4)
    private static final double[] RADIUS_EXPANSION_TIERS = { 5000.0, 10000.0, 15000.0, 20000.0 };

    @Value("${homeease.dispatch.location-max-age-minutes:30}")
    private long locationMaxAgeMinutes = 30L;

    @Value("${homeease.dispatch.same-pincode-location-max-age-minutes:1440}")
    private long samePincodeLocationMaxAgeMinutes = 1440L;

    public void setLocationMaxAgeMinutes(long locationMaxAgeMinutes) {
        this.locationMaxAgeMinutes = locationMaxAgeMinutes;
    }

    private double maxConfiguredDispatchRadiusMeters() {
        double maxTier = RADIUS_EXPANSION_TIERS[RADIUS_EXPANSION_TIERS.length - 1];
        return Math.max(radiusMeters, maxTier);
    }

    @Value("${homeease.dispatch.batch-size:5}")
    private int dispatchBatchSize = 5;

    @Value("${homeease.dispatch.response-timeout-seconds:180}")
    private int responseTimeoutSeconds = 180;

    @Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    /**
     * Dispatch-time presence gate (heartbeat). Optional so that
     * directly-constructed instances (unit tests)
     * keep their previous behaviour; in the running application Spring always
     * injects it.
     */
    @Autowired(required = false)
    private WorkerPresenceService presenceService;

    public void setPresenceService(WorkerPresenceService presenceService) {
        this.presenceService = presenceService;
    }

    /**
     * Prevents one worker from winning two instant bookings at once. Optional for
     * the same reason as above.
     */
    @Autowired(required = false)
    private WorkerAcceptanceGuard acceptanceGuard;

    @Autowired(required = false)
    private WorkerServiceEligibilityRepository eligibilityRepository;

    @Autowired(required = false)
    private ServiceRepository serviceRepository;

    public void setAcceptanceGuard(WorkerAcceptanceGuard acceptanceGuard) {
        this.acceptanceGuard = acceptanceGuard;
    }

    public void setEligibilityRepository(WorkerServiceEligibilityRepository eligibilityRepository) {
        this.eligibilityRepository = eligibilityRepository;
    }

    public void setServiceRepository(ServiceRepository serviceRepository) {
        this.serviceRepository = serviceRepository;
    }

    private ServiceEntity resolveServiceSafe(Booking booking) {
        if (booking == null) return null;
        try {
            ServiceEntity s = booking.getService();
            if (s != null) {
                s.getEquipmentRequirements();
                return s;
            }
        } catch (Exception ignored) {}
        try {
            if (serviceRepository != null && booking.getService() != null && booking.getService().getServiceId() != null) {
                return serviceRepository.findById(booking.getService().getServiceId()).orElse(null);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private List<String> parseJsonStringList(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    @Autowired(required = false)
    private GeoService geoService;

    public void setGeoService(GeoService geoService) {
        this.geoService = geoService;
    }

    @Autowired(required = false)
    private WorkerAvailabilityRepository availabilityRepository;

    public void setAvailabilityRepository(WorkerAvailabilityRepository availabilityRepository) {
        this.availabilityRepository = availabilityRepository;
    }

    @Autowired(required = false)
    private WorkerTimeOffRepository timeOffRepository;

    public void setTimeOffRepository(WorkerTimeOffRepository timeOffRepository) {
        this.timeOffRepository = timeOffRepository;
    }

    /**
     * Gives post-commit notifications their own transaction (FCM and delivery
     * bookkeeping write rows). Optional so
     * directly-constructed instances (unit tests) keep working: without one,
     * post-commit actions simply run inline.
     */
    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    /**
     * Only used to re-read a locked booking (see {@link #lockBooking}). Null in
     * directly-constructed instances (unit
     * tests), where there is no persistence context to go stale.
     */
    @Autowired(required = false)
    private EntityManager entityManager;

    /**
     * Runs {@code work} in its own transaction (or inline when no transaction
     * manager is wired, as in unit tests).
     */
    private void inOwnTransaction(Runnable work) {
        if (transactionManager == null) {
            work.run();
            return;
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> work.run());
    }

    /**
     * Locks the booking row ({@code SELECT ... FOR UPDATE}) and returns its CURRENT
     * committed state.
     *
     * <p>
     * With open-in-view (Spring Boot's default for web requests) one EntityManager
     * lives for the whole request, so a
     * copy of the booking read earlier in the request may already be cached in it.
     * A locking query waits for the row
     * lock but hands back that cached copy, so the status checks made under the
     * lock would be made against stale data
     * (a booking another transaction has since cancelled or accepted would still
     * look like it is waiting). Re-reading
     * the row after the lock is taken makes every check run against what is really
     * committed.
     */
    private Optional<Booking> lockBooking(UUID bookingId) {
        Optional<Booking> locked = bookingRepository.findByIdForUpdate(bookingId);
        if (entityManager != null && locked != null && locked.isPresent()) {
            entityManager.refresh(locked.get());
        }
        return locked;
    }

    @Autowired
    public BookingAssignmentService(WorkerRepository workerRepository,
            WorkerServiceLinkRepository workerServiceLinkRepository,
            BookingRepository bookingRepository,
            BookingAssignmentRepository assignmentRepository,
            ReviewRepository reviewRepository,
            NotificationDeliveryRepository deliveryRepository,
            RedisTemplate<String, String> redisTemplate,
            FcmNotificationService fcmNotificationService,
            BookingDomainEventService domainEventService,
            SimpMessagingTemplate messagingTemplate,
            BookingOtpService bookingOtpService,
            ObjectMapper objectMapper,
            @Autowired(required = false) DispatchAuditLogRepository auditLogRepository,
            @Autowired(required = false) TrackingService trackingService) {
        this.workerRepository = workerRepository;
        this.workerServiceLinkRepository = workerServiceLinkRepository;
        this.bookingRepository = bookingRepository;
        this.assignmentRepository = assignmentRepository;
        this.reviewRepository = reviewRepository;
        this.deliveryRepository = deliveryRepository;
        this.redisTemplate = redisTemplate;
        this.fcmNotificationService = fcmNotificationService;
        this.domainEventService = domainEventService;
        this.messagingTemplate = messagingTemplate;
        this.bookingOtpService = bookingOtpService;
        this.objectMapper = objectMapper;
        this.auditLogRepository = auditLogRepository;
        this.trackingService = trackingService;
    }

    public BookingAssignmentService(WorkerRepository workerRepository,
            WorkerServiceLinkRepository workerServiceLinkRepository,
            BookingRepository bookingRepository,
            BookingAssignmentRepository assignmentRepository,
            ReviewRepository reviewRepository,
            NotificationDeliveryRepository deliveryRepository,
            RedisTemplate<String, String> redisTemplate,
            FcmNotificationService fcmNotificationService,
            BookingDomainEventService domainEventService,
            SimpMessagingTemplate messagingTemplate,
            BookingOtpService bookingOtpService,
            ObjectMapper objectMapper,
            DispatchAuditLogRepository auditLogRepository) {
        this(workerRepository, workerServiceLinkRepository, bookingRepository, assignmentRepository,
                reviewRepository, deliveryRepository, redisTemplate, fcmNotificationService,
                domainEventService, messagingTemplate, bookingOtpService, objectMapper, auditLogRepository, null);
    }

    public BookingAssignmentService(WorkerRepository workerRepository,
            WorkerServiceLinkRepository workerServiceLinkRepository,
            BookingRepository bookingRepository,
            BookingAssignmentRepository assignmentRepository,
            ReviewRepository reviewRepository,
            NotificationDeliveryRepository deliveryRepository,
            RedisTemplate<String, String> redisTemplate,
            FcmNotificationService fcmNotificationService,
            BookingDomainEventService domainEventService,
            SimpMessagingTemplate messagingTemplate,
            BookingOtpService bookingOtpService,
            ObjectMapper objectMapper) {
        this(workerRepository, workerServiceLinkRepository, bookingRepository, assignmentRepository,
                reviewRepository, deliveryRepository, redisTemplate, fcmNotificationService,
                domainEventService, messagingTemplate, bookingOtpService, objectMapper, null, null);
    }

    /**
     * Production entry point for dispatching an instant booking: matches workers,
     * persists the offers
     * ({@code booking_assignment}) and the audit row, and alerts workers.
     *
     * <p>
     * It takes the booking ID, never an entity, and runs in its OWN transaction.
     * That transaction loads the booking
     * row and locks it ({@code SELECT ... FOR UPDATE}), so:
     * <ul>
     * <li>the booking must already be COMMITTED. Callers that create the booking in
     * a transaction must call this
     * only after that transaction has committed (see
     * {@code InstantBookingService}); a transaction that has not
     * committed is invisible here, so inserting rows that reference it violates the
     * foreign keys;</li>
     * <li>no entity instance is shared between the caller's transaction and this
     * one, so nothing the dispatch
     * changes can leak back into, or conflict with, the caller's persistence
     * context;</li>
     * <li>concurrent dispatches of the same booking (request thread, recovery job,
     * Kafka consumer, retry endpoint)
     * are serialised and the later ones find the work already done, so workers are
     * not offered the job twice;</li>
     * <li>if anything fails, this transaction rolls back completely: no partial
     * offers, no status change, and (see
     * {@link AfterCommit}) no worker is ever notified. The booking is simply still
     * {@code REQUESTED} and can be
     * dispatched again.</li>
     * </ul>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void dispatchInstantBookingById(UUID bookingId, UUID targetSubServiceId) {
        if (bookingId == null)
            return;

        Booking booking = lockBooking(bookingId).orElse(null);
        if (booking == null) {
            logger.warn("[DISPATCH_SKIPPED] bookingId={} reason=NOT_FOUND", bookingId);
            return;
        }
        if (!isDispatchable(booking)) {
            logger.info("[DISPATCH_SKIPPED] bookingId={} reason=ALREADY_HANDLED status={}", bookingId,
                    booking.getStatus());
            return;
        }
        dispatchInstantBooking(booking, targetSubServiceId);
    }

    /**
     * A booking may start (or restart) dispatch when it is waiting
     * ({@code REQUESTED}/{@code PENDING}), or when it is
     * {@code SEARCHING} with nobody currently holding an offer (for example after a
     * reassignment). Anything else
     * (accepted, cancelled, completed, an offer still outstanding, ...) means the
     * work is already done or in flight.
     */
    private boolean isDispatchable(Booking booking) {
        BookingStage status = booking.getStatus();
        if (status == BookingStage.REQUESTED || status == BookingStage.PENDING) {
            return true;
        }
        if (status == BookingStage.SEARCHING && booking.getWorker() == null) {
            return assignmentRepository
                    .findByBooking_BookingIdAndStatus(booking.getBookingId(), AssignmentStatus.PENDING).isEmpty();
        }
        return false;
    }

    /**
     * Dispatch Instant Booking: Finds eligible candidates using radius expansion
     * tiers (5→10→15→20km).
     *
     * <p>
     * Entity-based variant: it runs in the CALLER'S transaction ({@code REQUIRED})
     * and works on the caller's
     * entity, which must therefore belong to that same transaction. It previously
     * ran in {@code REQUIRES_NEW}, which
     * is wrong for a booking created in the caller's still-uncommitted transaction
     * (foreign-key violations on the
     * rows inserted here) and made it mutate an entity owned by another
     * transaction. Code that creates a booking and
     * then dispatches it must use {@link #dispatchInstantBookingById(UUID, UUID)}
     * after the creating transaction
     * has committed.
     */
    private double distanceFromBooking(Booking booking, Worker w) {
        return calculateHaversineDistance(
                booking.getUserLat(),
                booking.getUserLng(),
                w.getCurrentLat() != null ? w.getCurrentLat() : booking.getUserLat(),
                w.getCurrentLng() != null ? w.getCurrentLng() : booking.getUserLng());
    }

    private double findMatchingCandidates(Booking booking, UUID serviceId, UUID targetSubServiceId,
            String servicePincode, Set<UUID> alreadyOffered, boolean enforceWorkingHours,
            List<Worker> outCandidates, Map<String, String> rejectionReasons) {
        double usedRadius = radiusMeters;

        // -------------------------------------------------------------
        // STRATEGY 1: STRICT PIN-CODE MATCHING (customer PIN ∈ worker.workingPincodes)
        // Cross-PIN assignment is never permitted; distance ranks eligible partners within
        // the exact verified service PIN code.
        // -------------------------------------------------------------
        if (servicePincode != null && !servicePincode.isBlank()) {
            boolean hasBookingCoords = booking.getUserLat() != null && booking.getUserLng() != null
                    && !booking.getUserLat().isNaN() && !booking.getUserLng().isNaN();
            double maxSamePincodeRadius = maxConfiguredDispatchRadiusMeters();
            List<Worker> onlineWorkers = workerRepository.findByIsOnlineTrueAndIsVerifiedTrue();
            List<Worker> initialMatches = onlineWorkers.stream()
                    .filter(w -> {
                        boolean pinMatch = matchesWorkingPincode(w, servicePincode);
                        double dist = (hasBookingCoords && WorkerPresenceService.isUsableCoordinate(w.getCurrentLat(), w.getCurrentLng()))
                                ? distanceFromBooking(booking, w)
                                : 0.0;
                        if (!pinMatch) {
                            String wKey = w.getWorkerId() != null ? w.getWorkerId().toString() : "unknown";
                            if (rejectionReasons != null) {
                                rejectionReasons.put(wKey, "PINCODE_NOT_SERVICED");
                            }
                            logWorkerDispatchDiagnostics(booking.getBookingId(), w, serviceId, targetSubServiceId,
                                    servicePincode, dist, maxSamePincodeRadius, false, "PINCODE_NOT_SERVICED");
                            return false;
                        }
                        if (hasBookingCoords && WorkerPresenceService.isUsableCoordinate(w.getCurrentLat(), w.getCurrentLng())) {
                            if (dist <= radiusMeters) {
                                return true;
                            }
                            if (dist <= maxSamePincodeRadius) {
                                // Defer to Strategy 2 so Redis GEO (fresher position) and progressive
                                // 5 -> 10 -> 15 -> 20 km radius expansion tiers apply strictly within this PIN.
                                return false;
                            }
                            // Same-pincode match never bypasses the maximum configured dispatch radius;
                            // verify eligibility first so stale/expired GPS is reported accurately instead of OUTSIDE_RADIUS.
                            String wKey = w.getWorkerId() != null ? w.getWorkerId().toString() : "unknown";
                            boolean otherEligible = isCandidateEligibleInternal(
                                    w, serviceId, targetSubServiceId, servicePincode, enforceWorkingHours, rejectionReasons);
                            if (otherEligible && rejectionReasons != null) {
                                rejectionReasons.put(wKey, "OUTSIDE_RADIUS");
                            }
                            logWorkerDispatchDiagnostics(booking.getBookingId(), w, serviceId, targetSubServiceId,
                                    servicePincode, dist, maxSamePincodeRadius, false,
                                    rejectionReasons != null ? rejectionReasons.getOrDefault(wKey, "OUTSIDE_RADIUS") : "OUTSIDE_RADIUS");
                            return false;
                        }
                        return true;
                    })
                    .filter(w -> !alreadyOffered.contains(w.getWorkerId()))
                    .filter(w -> {
                        boolean eligible = isCandidateEligibleInternal(w, serviceId, targetSubServiceId,
                                servicePincode, enforceWorkingHours, rejectionReasons);
                        double dist = hasBookingCoords && WorkerPresenceService.isUsableCoordinate(w.getCurrentLat(), w.getCurrentLng())
                                ? distanceFromBooking(booking, w)
                                : 0.0;
                        String reason = eligible
                                ? "OK"
                                : (rejectionReasons != null
                                        ? rejectionReasons.getOrDefault(String.valueOf(w.getWorkerId()), "UNKNOWN")
                                        : "UNKNOWN");

                        logger.info("[WORKER_PINCODE_MATCH] bookingId={}, workerId={}, workingPincodes={}",
                                booking.getBookingId(), w.getWorkerId(), w.getWorkingPincodes());
                        logger.info("[WORKER_SERVICE_MATCH] bookingId={}, workerId={}, subServiceId={}",
                                booking.getBookingId(), w.getWorkerId(), targetSubServiceId);
                        logger.info("[WORKER_ONLINE_CHECK] bookingId={}, workerId={}, isOnline={}",
                                booking.getBookingId(), w.getWorkerId(), w.getIsOnline());
                        logger.info("[WORKER_GEO_DISTANCE] bookingId={}, workerId={}, distanceMeters={}",
                                booking.getBookingId(), w.getWorkerId(), Math.round(dist));
                        logger.info("[WORKER_ELIGIBILITY] bookingId={}, workerId={}, eligible={}, reason={}",
                                booking.getBookingId(), w.getWorkerId(), eligible, reason);
                        logWorkerDispatchDiagnostics(booking.getBookingId(), w, serviceId, targetSubServiceId,
                                servicePincode, dist, maxSamePincodeRadius, eligible, reason);
                        return eligible;
                    })
                    .sorted(Comparator.comparingDouble(w -> distanceFromBooking(booking, w)))
                    .toList();

            if (!initialMatches.isEmpty()) {
                outCandidates.addAll(initialMatches);
                double maxMatchedDist = hasBookingCoords
                        ? initialMatches.stream().mapToDouble(w -> distanceFromBooking(booking, w)).max().orElse(radiusMeters)
                        : radiusMeters;
                usedRadius = Math.max(radiusMeters, maxMatchedDist);
                logger.info("Found {} eligible workers (distance/pincode) for booking {} (enforceHours={})",
                        outCandidates.size(), booking.getBookingId(), enforceWorkingHours);
                return usedRadius;
            }
        }

        // -------------------------------------------------------------
        // STRATEGY 2: RADIUS EXPANSION TIERS (If no candidates in same pincode)
        // Preserve Strategy 1 rejectionReasons so dispatch audit logs retain why
        // pincode workers were ineligible.
        // -------------------------------------------------------------
        for (double tier : RADIUS_EXPANSION_TIERS) {
            List<Worker> tierCandidates = findEligibleCandidateWorkers(
                    serviceId,
                    targetSubServiceId,
                    booking.getUserLat(),
                    booking.getUserLng(),
                    tier,
                    servicePincode,
                    enforceWorkingHours,
                    rejectionReasons).stream().filter(w -> !alreadyOffered.contains(w.getWorkerId())).toList();
            usedRadius = tier;
            if (!tierCandidates.isEmpty()) {
                outCandidates.addAll(tierCandidates);
                logger.info("Found {} eligible workers within {} m for booking {} (enforceHours={})",
                        outCandidates.size(), tier, booking.getBookingId(), enforceWorkingHours);
                return usedRadius;
            }
            if (enforceWorkingHours) {
                logger.info("No workers found within {} m for booking {}, expanding radius...", tier,
                        booking.getBookingId());
            }
        }
        return usedRadius;
    }

    @Transactional
    public void dispatchInstantBooking(Booking booking, UUID targetSubServiceId) {
        if (booking == null)
            return;
        String corrId = UUID.randomUUID().toString();
        UUID serviceId = booking.getService() != null ? booking.getService().getServiceId() : null;
        String servicePincode = booking.getServicePincode();

        logger.info("[WORKER_SEARCH_STARTED] corrId={}, bookingId={}, pincode={}, serviceId={}, subServiceId={}, customerLat={}, customerLng={}",
                corrId, booking.getBookingId(), servicePincode, serviceId, targetSubServiceId,
                booking.getUserLat(), booking.getUserLng());

        List<Worker> eligibleCandidates = new ArrayList<>();
        Map<String, String> rejectionReasons = new LinkedHashMap<>();

        // A worker who already holds (or answered, or ignored) an offer for this
        // booking is never offered it a second
        // time: dispatchToBatch skips such workers anyway. Leaving them in the
        // candidate list made a retry or a
        // reassignment with nobody new to offer end with the booking SEARCHING and not
        // a single pending offer, i.e.
        // nobody looking for a worker and the customer never told. Without them the
        // empty-list branch below applies.
        Set<UUID> alreadyOffered = new HashSet<>();
        for (BookingAssignment previous : assignmentRepository.findByBooking_BookingId(booking.getBookingId())) {
            if (previous.getWorker() != null) {
                alreadyOffered.add(previous.getWorker().getWorkerId());
            }
        }

        double usedRadius = findMatchingCandidates(
                booking, serviceId, targetSubServiceId, servicePincode, alreadyOffered, true,
                eligibleCandidates, rejectionReasons);

        // When no in-schedule worker is available, allow partners who are explicitly ONLINE now
        // (even outside configured static working hours/break/day-off), while keeping all other
        // gates (verified, leave, busy, presence, GPS, service skill, working pincodes) intact.
        if (eligibleCandidates.isEmpty() && !hasLiveOffer(booking.getBookingId())
                && rejectionReasons.containsValue("OUTSIDE_WORKING_HOURS")) {
            Map<String, String> fallbackReasons = new LinkedHashMap<>();
            usedRadius = findMatchingCandidates(
                    booking, serviceId, targetSubServiceId, servicePincode, alreadyOffered, false,
                    eligibleCandidates, fallbackReasons);
            if (!eligibleCandidates.isEmpty()) {
                logger.info("[ONLINE_OVERRIDE_HOURS] corrId={}, bookingId={} matched {} explicitly-online workers outside schedule hours",
                        corrId, booking.getBookingId(), eligibleCandidates.size());
            } else {
                mergeFallbackRejectionReasons(rejectionReasons, fallbackReasons);
            }
        }

        // A later slot additionally excludes partners already holding an overlapping one.
        eligibleCandidates.removeIf(w -> {
            boolean clash = holdsOverlappingSlot(w, booking);
            if (clash)
                rejectionReasons.put(String.valueOf(w.getWorkerId()), "WORKER_BUSY");
            return clash;
        });

        logger.info("PARTNER_MATCHING: corrId={}, bookingId={}, pincode={}, eligiblePartnerCount={}",
                corrId, booking.getBookingId(), servicePincode, eligibleCandidates.size());

        for (Worker worker : eligibleCandidates) {
            logger.info("[WORKER_SELECTED] corrId={}, bookingId={}, workerId={}, isOnline={}, isVerified={}",
                    corrId, booking.getBookingId(), worker.getWorkerId(), worker.getIsOnline(), worker.getIsVerified());
        }

        // Nobody NEW to ask, but an earlier offer is still alive (a retry of a booking
        // that is already being offered):
        // the search is not exhausted. Declaring WORKER_NOT_FOUND here would tell the
        // customer nobody is available and
        // make the status check in acceptance reject the worker who is holding a live
        // offer. Leave it SEARCHING; the
        // offer sweeper moves the booking on when those offers expire.
        if (eligibleCandidates.isEmpty() && hasLiveOffer(booking.getBookingId())) {
            logger.info(
                    "[DISPATCH_SKIPPED] corrId={}, bookingId={} reason=LIVE_OFFER_OUTSTANDING nobody new to offer, keeping SEARCHING",
                    corrId, booking.getBookingId());
            if (booking.getStatus() != BookingStage.SEARCHING) {
                booking.setStatus(BookingStage.SEARCHING);
                bookingRepository.save(booking);
            }
            return;
        }

        // If still empty, inspect any pincode-configured or service-linked workers (including
        // offline/unverified) so audit logs explain why none matched
        if (eligibleCandidates.isEmpty()) {
            inspectUnmatchedWorkersForDiagnostics(serviceId, targetSubServiceId, servicePincode, alreadyOffered,
                    rejectionReasons);
        }

        // Record Dispatch Audit Log
        recordDispatchAuditLog(
                booking,
                serviceId,
                usedRadius,
                eligibleCandidates.size(),
                rejectionReasons,
                eligibleCandidates.isEmpty() ? null : eligibleCandidates.get(0).getWorkerId(),
                "CONSUMED",
                eligibleCandidates.isEmpty() ? "SKIPPED" : "SENT",
                eligibleCandidates.isEmpty() ? "SKIPPED" : "SENT",
                eligibleCandidates.isEmpty() ? "WORKER_NOT_FOUND" : "SEARCHING");

        if (eligibleCandidates.isEmpty()) {
            String primaryReason = resolvePrimaryRejectionReason(rejectionReasons);

            logger.warn("[WORKER_ELIGIBILITY] corrId={}, bookingId={}, customerPincode={}, serviceId={}, eligible=false, reason={}, internalReason={}, excludedCount={}, rejectionDetails={}",
                    corrId, booking.getBookingId(), servicePincode, serviceId, primaryReason,
                    toInternalDiagnosticCode(primaryReason), rejectionReasons.size(), rejectionReasons);
            logger.warn("No eligible workers found in any radius tier for booking {} (corrId={}, reason: {})",
                    booking.getBookingId(), corrId, primaryReason);
            booking.setStatus(BookingStage.WORKER_NOT_FOUND);
            bookingRepository.save(booking);

            notifyCustomerWorkerNotFound(booking, primaryReason);
            return;
        }

        // Dispatch to first batch of size dispatchBatchSize
        dispatchToBatch(booking, eligibleCandidates, 1);
    }

    public record InstantAvailabilityResult(
            boolean available,
            int availableWorkersCount,
            String reasonCode,
            String message,
            double searchedRadiusMeters,
            Map<String, String> rejectionReasons) {
    }

    private static void mergeFallbackRejectionReasons(
            Map<String, String> primaryReasons, Map<String, String> fallbackReasons) {
        if (primaryReasons == null || fallbackReasons == null || fallbackReasons.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : fallbackReasons.entrySet()) {
            String existing = primaryReasons.get(entry.getKey());
            if (existing == null
                    || "OUTSIDE_WORKING_HOURS".equals(existing)
                    || "OUTSIDE_RADIUS".equals(existing)) {
                primaryReasons.put(entry.getKey(), entry.getValue());
            }
        }
    }

    public static String toInternalDiagnosticCode(String reasonCode) {
        if (reasonCode == null || reasonCode.isBlank()) {
            return "NO_AVAILABLE_SLOT";
        }
        return switch (reasonCode) {
            case "HEARTBEAT_EXPIRED", "WORKER_HEARTBEAT_EXPIRED" -> "REDIS_PRESENCE_MISSING";
            case "PINCODE_NOT_SERVICED" -> "PINCODE_MISMATCH";
            case "SERVICE_NOT_SUPPORTED" -> "SERVICE_NOT_ELIGIBLE";
            case "WORKER_NOT_APPROVED" -> "WORKER_NOT_VERIFIED";
            case "OUTSIDE_RADIUS", "OUTSIDE_ALLOWED_DISTANCE" -> "OUTSIDE_SERVICE_RADIUS";
            case "WORKER_BUSY", "WORKER_ALREADY_BUSY" -> "WORKER_BUSY";
            case "NO_WORKER_IN_PINCODE" -> "NO_AVAILABLE_SLOT";
            default -> reasonCode;
        };
    }

    public static String resolvePrimaryRejectionReason(Map<String, String> rejectionReasons) {
        if (rejectionReasons == null || rejectionReasons.isEmpty()) {
            return "NO_WORKER_IN_PINCODE";
        }
        // Specific blockers on online/verified candidates MUST take priority over an unrelated offline
        // worker in the same pincode so WORKER_OFFLINE never masks the true dispatch failure.
        if (rejectionReasons.containsValue("WORKER_BUSY"))
            return "WORKER_ALREADY_BUSY";
        if (rejectionReasons.containsValue("WORKER_ON_LEAVE"))
            return "WORKER_ON_LEAVE";
        if (rejectionReasons.containsValue("HEARTBEAT_EXPIRED"))
            return "WORKER_HEARTBEAT_EXPIRED";
        if (rejectionReasons.containsValue("LOCATION_MISSING"))
            return "LOCATION_MISSING";
        if (rejectionReasons.containsValue("LOCATION_STALE"))
            return "LOCATION_STALE";
        if (rejectionReasons.values().stream().anyMatch(v -> v != null && v.startsWith("SERVICE_APPROVAL_")))
            return "SERVICE_APPROVAL_REQUIRED";
        if (rejectionReasons.containsValue("SERVICE_NOT_SUPPORTED"))
            return "SERVICE_NOT_SUPPORTED";
        if (rejectionReasons.containsValue("GENDER_PREFERENCE_MISMATCH"))
            return "GENDER_PREFERENCE_MISMATCH";
        if (rejectionReasons.containsValue("PINCODE_NOT_SERVICED"))
            return "PINCODE_NOT_SERVICED";
        if (rejectionReasons.containsValue("OUTSIDE_RADIUS"))
            return "OUTSIDE_ALLOWED_DISTANCE";
        if (rejectionReasons.containsValue("OUTSIDE_WORKING_HOURS"))
            return "OUTSIDE_WORKING_HOURS";
        if (rejectionReasons.containsValue("WORKER_NOT_APPROVED"))
            return "WORKER_NOT_APPROVED";
        if (rejectionReasons.containsValue("WORKER_NOT_AVAILABLE"))
            return "WORKER_NOT_AVAILABLE";
        if (rejectionReasons.containsValue("WORKER_OFFLINE"))
            return "WORKER_OFFLINE";
        return "NO_WORKER_IN_PINCODE";
    }

    public static String describeRejectionReason(String reasonCode, int durationMinutes, String pincode) {
        String pinLabel = (pincode != null && !pincode.isBlank()) ? " in pincode " + pincode : " nearby";
        if (reasonCode == null) {
            return "No verified partners are currently available" + pinLabel + " for " + durationMinutes + " minutes.";
        }
        return switch (reasonCode) {
            case "WORKER_ALREADY_BUSY" ->
                    "All verified partners" + pinLabel + " are currently busy on active jobs. Try a later slot or try again shortly.";
            case "WORKER_OFFLINE" ->
                    "Verified partners" + pinLabel + " are currently offline. You can schedule a later time slot instead.";
            case "WORKER_NOT_APPROVED" ->
                    "No KYC-verified partners are available" + pinLabel + " yet. Please try scheduling for later.";
            case "SERVICE_APPROVAL_REQUIRED" ->
                    "No approved partners are assigned to this service" + pinLabel + " yet.";
            case "WORKER_ON_LEAVE" ->
                    "Assigned partners" + pinLabel + " are on leave today. Please select another date.";
            case "OUTSIDE_WORKING_HOURS" ->
                    "Partners" + pinLabel + " are currently outside working hours. Please schedule a time slot.";
            case "WORKER_HEARTBEAT_EXPIRED" ->
                    "Nearby partners" + pinLabel + " appear unreachable right now (connection timed out). Please retry in a moment or schedule a slot.";
            case "LOCATION_MISSING" ->
                    "Online partners" + pinLabel + " have not shared a valid GPS location yet. Please retry in a moment or schedule a slot.";
            case "LOCATION_STALE" ->
                    "Nearby partners" + pinLabel + " do not have an active GPS location right now. Please retry shortly or schedule for later.";
            case "SERVICE_NOT_SUPPORTED" ->
                    "No online partners" + pinLabel + " currently offer this service for " + durationMinutes + " minutes.";
            case "GENDER_PREFERENCE_MISMATCH" ->
                    "No matching partners for this service's preference are currently available" + pinLabel + ".";
            case "PINCODE_NOT_SERVICED" ->
                    "No online partners currently serve" + pinLabel + ". Try scheduling or choosing another address.";
            case "OUTSIDE_ALLOWED_DISTANCE" ->
                    "No verified partners are within the dispatch radius" + pinLabel + " right now. Try scheduling for later.";
            case "WORKER_NOT_AVAILABLE" ->
                    "Partners" + pinLabel + " are temporarily unavailable right now. Please retry shortly.";
            default ->
                    "No verified partners are registered and online" + pinLabel + " for " + durationMinutes + " minutes right now.";
        };
    }

    /**
     * Evaluates instant booking availability using the exact same pincode-first, radius-tier expansion,
     * online-override-hours, and diagnostic exclusion rules as real dispatch.
     */
    @Transactional(readOnly = true)
    public InstantAvailabilityResult evaluateInstantAvailability(
            UUID serviceId, UUID subServiceId, double userLat, double userLng,
            String servicePincode, int durationMinutes) {
        String corrId = UUID.randomUUID().toString();
        String cleanPin = servicePincode != null ? servicePincode.replaceAll("\\D", "") : "";
        String effectivePin = cleanPin.length() == 6 ? cleanPin : null;
        Map<String, String> rejectionReasons = new LinkedHashMap<>();
        List<Worker> eligible = new ArrayList<>();
        double searchedRadius = radiusMeters;

        Booking probe = Booking.builder()
                .userLat(userLat)
                .userLng(userLng)
                .servicePincode(effectivePin)
                .build();

        searchedRadius = findMatchingCandidates(
                probe, serviceId, subServiceId, effectivePin, Collections.emptySet(), true,
                eligible, rejectionReasons);

        if (eligible.isEmpty() && rejectionReasons.containsValue("OUTSIDE_WORKING_HOURS")) {
            Map<String, String> fallbackReasons = new LinkedHashMap<>();
            searchedRadius = findMatchingCandidates(
                    probe, serviceId, subServiceId, effectivePin, Collections.emptySet(), false,
                    eligible, fallbackReasons);
            if (!eligible.isEmpty()) {
                logger.info("[INSTANT_VALIDATION_ONLINE_OVERRIDE] corrId={}, serviceId={}, pincode={}, matched={}",
                        corrId, serviceId, effectivePin, eligible.size());
            } else {
                mergeFallbackRejectionReasons(rejectionReasons, fallbackReasons);
            }
        }

        if (eligible.isEmpty()) {
            inspectUnmatchedWorkersForDiagnostics(serviceId, subServiceId, effectivePin, Collections.emptySet(),
                    rejectionReasons);
            String reasonCode = resolvePrimaryRejectionReason(rejectionReasons);
            String msg = describeRejectionReason(reasonCode, Math.max(1, durationMinutes), effectivePin);
            logger.warn("[INSTANT_VALIDATION_UNAVAILABLE] corrId={}, serviceId={}, pincode={}, lat={}, lng={}, durationMins={}, searchedRadiusM={}, reasonCode={}, internalReason={}, excludedCount={}, details={}",
                    corrId, serviceId, effectivePin, userLat, userLng, durationMinutes, Math.round(searchedRadius),
                    reasonCode, toInternalDiagnosticCode(reasonCode), rejectionReasons.size(), rejectionReasons);
            return new InstantAvailabilityResult(false, 0, reasonCode, msg, searchedRadius, rejectionReasons);
        }

        logger.info("[INSTANT_VALIDATION_AVAILABLE] corrId={}, serviceId={}, pincode={}, lat={}, lng={}, durationMins={}, searchedRadiusM={}, eligibleCount={}",
                corrId, serviceId, effectivePin, userLat, userLng, durationMinutes, Math.round(searchedRadius), eligible.size());
        return new InstantAvailabilityResult(true, eligible.size(), "OK", "OK", searchedRadius, rejectionReasons);
    }

    private void inspectUnmatchedWorkersForDiagnostics(
            UUID serviceId, UUID subServiceId, String servicePincode, Set<UUID> alreadyOffered,
            Map<String, String> rejectionReasons) {
        String cleanPin = servicePincode != null ? servicePincode.replaceAll("\\D", "") : "";
        String effectivePin = cleanPin.length() == 6 ? cleanPin : null;
        Set<UUID> inspected = new HashSet<>();
        if (effectivePin != null) {
            try {
                List<Worker> pinConfigured = workerRepository.findByWorkingPincodesContaining(effectivePin);
                if (pinConfigured != null) {
                    for (Worker w : pinConfigured) {
                        if (w != null && w.getWorkerId() != null
                                && !alreadyOffered.contains(w.getWorkerId())
                                && inspected.add(w.getWorkerId())
                                && !rejectionReasons.containsKey(w.getWorkerId().toString())
                                && matchesWorkingPincode(w, effectivePin)) {
                            isCandidateEligibleInternal(w, serviceId, subServiceId, effectivePin, true, rejectionReasons);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (serviceId != null) {
            try {
                List<Worker> svcLinked = workerRepository.findVerifiedActiveWorkersForService(serviceId, Instant.now());
                if (svcLinked != null) {
                    for (Worker w : svcLinked) {
                        if (w != null && w.getWorkerId() != null
                                && !alreadyOffered.contains(w.getWorkerId())
                                && inspected.add(w.getWorkerId())
                                && !rejectionReasons.containsKey(w.getWorkerId().toString())) {
                            isCandidateEligibleInternal(w, serviceId, subServiceId, effectivePin, true, rejectionReasons);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    /** Whether this partner (by user or worker id) has been offered the booking. */
    public boolean holdsOfferFor(UUID bookingId, UUID userOrWorkerId) {
        return workerRepository.findByUser_UserId(userOrWorkerId)
                .or(() -> workerRepository.findById(userOrWorkerId))
                .map(w -> assignmentRepository
                        .findByBooking_BookingIdAndWorker_WorkerId(bookingId, w.getWorkerId()).isPresent())
                .orElse(false);
    }

    /** For a booking that starts later than now: does the partner already hold a slot at that time? */
    private boolean holdsOverlappingSlot(Worker worker, Booking target) {
        if (target.getScheduledAt() == null
                || !target.getScheduledAt().isAfter(Instant.now().plus(WorkerBusyRules.SCHEDULED_LOOKAHEAD))) {
            return false;
        }
        return bookingRepository.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(worker.getWorkerId(),
                List.of(BookingStage.ACCEPTED, BookingStage.CONFIRMED, BookingStage.ON_THE_WAY,
                        BookingStage.ARRIVED, BookingStage.IN_PROGRESS))
                .stream()
                .anyMatch(held -> !Objects.equals(held.getBookingId(), target.getBookingId())
                        && WorkerBusyRules.slotsOverlap(held, target));
    }

    /**
     * True while at least one worker holds an unanswered offer for the booking that
     * has not yet expired.
     */
    private boolean hasLiveOffer(UUID bookingId) {
        Instant now = Instant.now();
        return assignmentRepository.findByBooking_BookingIdAndStatus(bookingId, AssignmentStatus.PENDING).stream()
                .anyMatch(a -> a.getExpiresAt() == null || a.getExpiresAt().isAfter(now));
    }

    /**
     * Dispatches booking request to a specific batch of workers.
     */
    @Transactional
    public void dispatchToBatch(Booking booking, List<Worker> candidates, int attemptNo) {
        if (booking.getStatus() != BookingStage.REQUESTED &&
                booking.getStatus() != BookingStage.SEARCHING &&
                booking.getStatus() != BookingStage.PENDING) {
            logger.info("Booking {} is no longer searching for workers (current status: {})",
                    booking.getBookingId(), booking.getStatus());
            return;
        }

        booking.setStatus(BookingStage.SEARCHING);
        bookingRepository.save(booking);

        Instant expiresAt = Instant.now().plusSeconds(responseTimeoutSeconds);
        int batchCount = 0;

        for (Worker worker : candidates) {
            if (batchCount >= dispatchBatchSize) {
                break;
            }

            // Check if already dispatched to this worker
            Optional<BookingAssignment> existing = assignmentRepository
                    .findByBooking_BookingIdAndWorker_WorkerId(booking.getBookingId(), worker.getWorkerId());
            if (existing.isPresent()) {
                continue;
            }

            BookingAssignment assignment = BookingAssignment.builder()
                    .booking(booking)
                    .worker(worker)
                    .status(AssignmentStatus.PENDING)
                    .attemptNo(attemptNo)
                    .requestedAt(Instant.now())
                    .expiresAt(expiresAt)
                    .build();

            assignmentRepository.save(assignment);
            batchCount++;
            logger.info("[ASSIGNMENT_CREATED] bookingId={}, workerId={}, attemptNo={}, status=PENDING, expiresAt={}",
                    booking.getBookingId(), worker.getWorkerId(), attemptNo, expiresAt);

            // Alert the worker via WebSocket & FCM, but only AFTER this transaction has
            // committed the offer: the
            // worker's app may call GET /workers/me/requests the instant the push arrives,
            // and a rolled-back offer
            // must never have been announced.
            queueWorkerJobAlert(worker, booking, expiresAt);
        }

        logger.info("Dispatched booking {} to {} candidate workers (batch {})",
                booking.getBookingId(), batchCount, attemptNo);

        if (batchCount == 0 && !hasLiveOffer(booking.getBookingId())) {
            logger.warn("Dispatch batch {} created 0 new offers and no live offers exist for booking {}; marking WORKER_NOT_FOUND",
                    attemptNo, booking.getBookingId());
            booking.setStatus(BookingStage.WORKER_NOT_FOUND);
            bookingRepository.save(booking);
        }
    }

    /**
     * Worker acceptance logic with atomic lock and guarantee that exactly one
     * worker wins.
     */
    @Transactional
    public Booking handleWorkerAcceptance(UUID bookingId, UUID workerUserId) {
        Booking booking = lockBooking(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        if (booking.getStatus() != BookingStage.SEARCHING &&
                booking.getStatus() != BookingStage.REQUESTED &&
                booking.getStatus() != BookingStage.PENDING) {
            BookingStage current = booking.getStatus();
            boolean assignedStage = current == BookingStage.ACCEPTED || current == BookingStage.CONFIRMED
                    || current == BookingStage.ON_THE_WAY || current == BookingStage.ARRIVED
                    || current == BookingStage.IN_PROGRESS;
            Worker held = booking.getWorker();
            boolean heldByCaller = held != null && assignedStage && workerUserId != null
                    && ((held.getUser() != null && workerUserId.equals(held.getUser().getUserId()))
                    || workerUserId.equals(held.getWorkerId()));
            if (heldByCaller) {
                // For auto-assigned SCHEDULED bookings in CONFIRMED state, allow the assigned worker
                // to explicitly transition CONFIRMED -> ACCEPTED once and notify the customer without
                // ever initializing live GPS tracking.
                if (booking.getBookingType() == BookingType.SCHEDULED && current == BookingStage.CONFIRMED) {
                    booking.setStatus(BookingStage.ACCEPTED);
                    booking = bookingRepository.save(booking);
                    logger.info("[SCHEDULED_WORKER_ACCEPTED] bookingId={}, workerId={}", bookingId, held.getWorkerId());
                    try {
                        domainEventService.recordEvent(
                                booking,
                                BookingEventType.PARTNER_ACCEPTED,
                                BookingStage.CONFIRMED,
                                BookingStage.ACCEPTED,
                                BookingActorType.WORKER,
                                workerUserId
                        );
                    } catch (Exception e) {
                        logger.warn("Failed to record PARTNER_ACCEPTED event for scheduled booking {}: {}", bookingId, e.getMessage());
                    }
                    final Booking acceptedScheduled = booking;
                    final Worker acceptedWorker = held;
                    Runnable notify = () -> {
                        try {
                            notifyCustomerWorkerAssigned(acceptedScheduled, acceptedWorker);
                        } catch (Exception e) {
                            logger.warn("Failed to notify customer of scheduled acceptance for {}: {}", bookingId, e.getMessage());
                        }
                    };
                    if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                                new org.springframework.transaction.support.TransactionSynchronization() {
                                    @Override
                                    public void afterCommit() {
                                        notify.run();
                                    }
                                });
                    } else {
                        notify.run();
                    }
                    return booking;
                }
                // Idempotent retry by the partner who already holds the booking (double tap, retried request,
                // lost response): return the existing assignment. Nothing new is created - no second PIN,
                // event, tracking session or notification.
                logger.info("[WORKER_ACCEPT_RETRY] bookingId={}, workerId={}, status={}",
                        bookingId, held.getWorkerId(), current);
                return booking;
            }
            if (held != null && assignedStage) {
                throw new JobAlreadyAcceptedException("This job has already been accepted by another partner.");
            }
            throw new BookingNoLongerAvailableException(
                    "This booking is no longer available. Current status: " + current);
        }

        Worker worker = workerRepository.findByUser_UserId(workerUserId)
                .or(() -> workerRepository.findById(workerUserId))
                .orElseThrow(() -> new ResourceNotFoundException("Worker profile not found for user: " + workerUserId));

        // A worker may hold only one in-flight instant job: serialised per worker,
        // checked after the booking lock
        if (acceptanceGuard != null) {
            acceptanceGuard.ensureWorkerFree(worker.getWorkerId(), booking);
            acceptanceGuard.ensureNoScheduleConflict(worker.getWorkerId(), booking);
        }

        // Generate preliminary 4-digit PIN
        String pinCode = String.format("%04d", new SecureRandom().nextInt(10000));

        booking.setWorker(worker);
        booking.setStatus(BookingStage.ACCEPTED);
        booking.setWorkerAssignedAt(Instant.now());
        booking.setPinCode(pinCode);
        booking = bookingRepository.save(booking);

        logger.info("[WORKER_ACCEPTED] bookingId={}, workerId={}", bookingId, worker.getWorkerId());
        logger.info("BOOKING_ASSIGNED: bookingId={}, partnerId={}", bookingId, worker.getWorkerId());

        if (meterRegistry != null) {
            try {
                meterRegistry.counter("homeease.dispatch.assigned",
                        "pincode", booking.getServicePincode() != null ? booking.getServicePincode() : "unknown")
                        .increment();
            } catch (Exception ignored) {
            }
        }

        // Update winning assignment to ACCEPTED
        assignmentRepository.findByBooking_BookingIdAndWorker_WorkerId(bookingId, worker.getWorkerId())
                .ifPresent(a -> {
                    a.setStatus(AssignmentStatus.ACCEPTED);
                    a.setRespondedAt(Instant.now());
                    a.setAcceptedAt(Instant.now());
                    assignmentRepository.save(a);
                });

        // Drop all other pending assignments for this booking
        assignmentRepository.dropOtherPendingAssignments(bookingId, worker.getWorkerId(), AssignmentStatus.DROPPED,
                Instant.now());

        // Notify customer (the PIN is never part of this message; it is issued on arrival)
        notifyCustomerWorkerAssigned(booking, worker);

        // Record domain event
        try {
            domainEventService.recordEvent(
                    booking,
                    BookingEventType.PARTNER_ACCEPTED,
                    BookingStage.SEARCHING,
                    BookingStage.ACCEPTED,
                    BookingActorType.WORKER,
                    workerUserId);
        } catch (Exception e) {
            logger.warn("Domain event record skipped: {}", e.getMessage());
        }

        // Cache tracking assignment in Redis
        cacheTrackingAssignment(booking, worker);

        // Initialize authoritative tracking session
        if (trackingService != null) {
            try {
                trackingService.createTrackingSession(booking);
            } catch (Exception e) {
                logger.warn("Tracking session creation skipped for booking {}: {}", bookingId, e.getMessage());
            }
        }

        // Record acceptance in dispatch audit log
        recordDispatchAuditLog(
                booking,
                booking.getService() != null ? booking.getService().getServiceId() : null,
                radiusMeters,
                1,
                Collections.emptyMap(),
                worker.getWorkerId(),
                "CONSUMED",
                "DELIVERED",
                "DELIVERED",
                "ACCEPTED");

        logger.info("Worker {} successfully accepted booking {}", worker.getWorkerId(), bookingId);
        return booking;
    }

    /**
     * Worker decline / rejection logic.
     */
    @Transactional
    public void handleWorkerRejection(UUID bookingId, UUID workerUserId, UUID targetSubServiceId) {
        // Lock the booking row (same lock order as acceptance: booking first). Without
        // it, two workers rejecting at
        // the same moment each see the other's offer still PENDING, neither cascades,
        // and the booking is stranded in
        // SEARCHING with every offer rejected.
        Booking booking = lockBooking(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        Worker worker = workerRepository.findByUser_UserId(workerUserId)
                .or(() -> workerRepository.findById(workerUserId))
                .orElseThrow(() -> new ResourceNotFoundException("Worker profile not found: " + workerUserId));

        assignmentRepository.findByBooking_BookingIdAndWorker_WorkerId(bookingId, worker.getWorkerId())
                .ifPresent(a -> {
                    a.setStatus(AssignmentStatus.REJECTED);
                    a.setRespondedAt(Instant.now());
                    assignmentRepository.save(a);
                });

        logger.info("Worker {} rejected booking {}", worker.getWorkerId(), bookingId);

        // If no more active pending assignments exist for this booking, cascade to next
        // batch
        List<BookingAssignment> pending = assignmentRepository.findByBooking_BookingIdAndStatus(bookingId,
                AssignmentStatus.PENDING);
        if (pending.isEmpty() && booking.getStatus() == BookingStage.SEARCHING) {
            cascadeToNextBatch(booking, targetSubServiceId);
        }
    }

    /**
     * Worker start travel: transitions booking from ACCEPTED/CONFIRMED to
     * ON_THE_WAY and broadcasts update.
     */
    @Transactional
    public Booking handleWorkerStartTravel(UUID bookingId, UUID workerUserId) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        boolean isAssignedWorker = booking.getWorker() != null && ((booking.getWorker().getUser() != null
                && booking.getWorker().getUser().getUserId().equals(workerUserId)) ||
                booking.getWorker().getWorkerId().equals(workerUserId));
        if (!isAssignedWorker) {
            throw new SecurityException("Unauthorized: Only the assigned worker can start travel.");
        }

        if (booking.getBookingType() == BookingType.SCHEDULED) {
            throw new com.homeease.backend.exception.TrackingApiException(
                    com.homeease.backend.exception.TrackingApiException.Code.INVALID_BOOKING_STATE,
                    "Live travel tracking is disabled for scheduled bookings.");
        }

        if (booking.getStatus() == BookingStage.ACCEPTED || booking.getStatus() == BookingStage.CONFIRMED
                || booking.getStatus() == BookingStage.ON_THE_WAY) {
            // ON_THE_WAY is retryable: previous versions could update the booking while
            // silently failing to activate Redis tracking. Repeated Start Travelling
            // repairs the session instead of leaving the customer permanently on STANDBY.
            boolean newTransition = booking.getStatus() != BookingStage.ON_THE_WAY;
            if (trackingService == null) {
                throw new IllegalStateException("Tracking service is not available; travel cannot start.");
            }
            BookingStage previousStage = booking.getStatus();
            if (newTransition) {
                booking.setStatus(BookingStage.ON_THE_WAY);
                booking = bookingRepository.save(booking);
                if (domainEventService != null) {
                    try {
                        domainEventService.recordEvent(
                                booking,
                                BookingEventType.WORKER_ON_THE_WAY,
                                previousStage,
                                BookingStage.ON_THE_WAY,
                                BookingActorType.WORKER,
                                workerUserId);
                    } catch (Exception e) {
                        logger.warn("Domain event WORKER_ON_THE_WAY record skipped for booking {}: {}",
                                bookingId, e.getMessage());
                    }
                }
            }

            // Propagate failures: @Transactional rolls back the booking state on failure.
            // Never broadcast WORKER_ON_THE_WAY until the session is actually active.
            var session = trackingService.startTravelling(bookingId, workerUserId);
            if (session == null || !Boolean.TRUE.equals(session.getTrackingActive())) {
                throw new IllegalStateException("Tracking session did not become active for this booking.");
            }
            if (newTransition) {
                broadcastBookingUpdate(booking, "WORKER_ON_THE_WAY");
            }
            logger.info("Worker {} started or resumed travel for booking {}", workerUserId, bookingId);
        }
        return booking;
    }

    /**
     * System-initiated arrival from the GPS geofence (ArrivalDetectionService).
     * Only a booking that is actually
     * travelling (ON_THE_WAY) is moved; the row is locked so a simultaneous manual
     * "Arrived" tap cannot issue two PINs.
     * Delegates to {@link #handleWorkerArrival} so the PIN, notifications and
     * tracking stop are identical.
     */
    @Transactional
    public Booking handleAutoArrival(UUID bookingId) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));
        if (booking.getStatus() != BookingStage.ON_THE_WAY) {
            return booking;
        }
        if (booking.getWorker() == null || booking.getWorker().getUser() == null) {
            throw new IllegalStateException("Booking " + bookingId + " has no assigned partner");
        }
        return handleWorkerArrival(bookingId, booking.getWorker().getUser().getUserId());
    }

    /** Enhanced automatic arrival: a reassignment or address edit invalidates the old GPS streak. */
    @Transactional
    public Booking handleAutoArrival(UUID bookingId, UUID expectedWorkerId, double expectedLat, double expectedLng) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));
        if (booking.getStatus() != BookingStage.ON_THE_WAY) {
            return booking;
        }
        Worker worker = booking.getWorker();
        if (expectedWorkerId == null || worker == null || worker.getUser() == null
                || !(expectedWorkerId.equals(worker.getWorkerId()) || expectedWorkerId.equals(worker.getUser().getUserId()))
                || booking.getUserLat() == null || booking.getUserLng() == null
                || Double.compare(booking.getUserLat(), expectedLat) != 0
                || Double.compare(booking.getUserLng(), expectedLng) != 0) {
            throw new IllegalStateException("Automatic arrival context changed; wait for a fresh GPS confirmation.");
        }
        return handleWorkerArrival(bookingId, worker.getUser().getUserId());
    }

    /**
     * Worker arrival verification: marks booking as ARRIVED and issues 4-digit OTP
     * to customer.
     */
    @Transactional
    public Booking handleWorkerArrival(UUID bookingId, UUID workerUserId) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        boolean isAssignedWorker = booking.getWorker() != null && ((booking.getWorker().getUser() != null
                && booking.getWorker().getUser().getUserId().equals(workerUserId)) ||
                booking.getWorker().getWorkerId().equals(workerUserId));
        if (!isAssignedWorker) {
            throw new SecurityException("Unauthorized: Only the assigned worker can confirm arrival.");
        }

        // Idempotency check: If booking is already at or past ARRIVED stage, return
        // gracefully
        if (booking.getStatus() == BookingStage.ARRIVED ||
                booking.getStatus() == BookingStage.IN_PROGRESS ||
                booking.getStatus() == BookingStage.COMPLETED) {
            logger.info("Worker {} arrival check: booking {} is already in stage {} - returning idempotent response",
                    workerUserId, bookingId, booking.getStatus());
            return booking;
        }

        if (booking.getStatus() != BookingStage.ACCEPTED &&
                booking.getStatus() != BookingStage.CONFIRMED &&
                booking.getStatus() != BookingStage.ON_THE_WAY) {
            throw new IllegalStateException("Cannot arrive for booking in status: " + booking.getStatus());
        }

        BookingStage previousStage = booking.getStatus();
        Instant arrivedAt = Instant.now();
        booking.setStatus(BookingStage.ARRIVED);
        booking.setArrivedAt(arrivedAt);
        booking = bookingRepository.save(booking);

        if (domainEventService != null) {
            try {
                domainEventService.recordEvent(
                        booking,
                        BookingEventType.WORKER_ARRIVED,
                        previousStage,
                        BookingStage.ARRIVED,
                        BookingActorType.WORKER,
                        workerUserId);
            } catch (Exception e) {
                logger.warn("Domain event WORKER_ARRIVED record skipped for booking {}: {}",
                        bookingId, e.getMessage());
            }
        }

        // Issue 4-digit OTP to customer
        bookingOtpService.issueOtp(booking);

        // Broadcast arrival status to customer & worker
        broadcastBookingUpdate(booking, "WORKER_ARRIVED");

        // F1 Fix: Update tracking:assignment Redis key to ARRIVED status
        // trackingActive is explicitly false so customer tracking stops immediately
        try {
            String assignmentKey = "tracking:assignment:" + bookingId;
            String existingJson = redisTemplate.opsForValue().get(assignmentKey);
            java.util.Map<String, Object> map = new java.util.HashMap<>();
            if (existingJson != null && !existingJson.isBlank()) {
                map = objectMapper.readValue(existingJson,
                        new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {
                        });
            }
            map.put("status", "ARRIVED");
            map.put("arrivedAt", arrivedAt.toString());
            map.put("trackingActive", false);
            redisTemplate.opsForValue().set(assignmentKey, objectMapper.writeValueAsString(map), Duration.ofHours(24));

            // Broadcast ARRIVED tracking event so customer app reacts instantly via
            // WebSocket
            java.util.Map<String, Object> event = new java.util.HashMap<>();
            event.put("bookingId", bookingId.toString());
            event.put("status", "ARRIVED");
            event.put("trackingActive", false);
            event.put("message", "Partner has arrived at your location.");
            messagingTemplate.convertAndSend("/topic/track/" + bookingId, event);
            messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, event);
        } catch (Exception e) {
            logger.warn("Redis tracking assignment ARRIVED update failed for booking {}: {}", bookingId,
                    e.getMessage());
        }

        // Authoritative tracking auto-stop & session transition to ARRIVED
        if (trackingService != null) {
            try {
                trackingService.handleArrival(bookingId, workerUserId);
            } catch (Exception e) {
                logger.warn("TrackingService handleArrival failed for booking {}: {}", bookingId, e.getMessage());
            }
        }

        logger.info("Worker {} arrived at customer location for booking {}", workerUserId, bookingId);
        return booking;
    }

    /**
     * Periodic scheduled poller (every 10 seconds): checks expired pending
     * assignments and cascades.
     */
    @Scheduled(fixedDelay = 10000)
    public void processExpiredAssignments() {
        Instant now = Instant.now();
        // Offers made by the wave engine carry a score and are advanced round by round
        // by
        // WaveDispatchService.scanAndAdvanceRounds. This sweeper owns the unscored
        // offers created by dispatchToBatch.
        // Both schedulers used to claim every expired PENDING offer, so whichever ran
        // first cascaded it with a
        // different matching engine and the other one found nothing left to do.
        List<UUID> bookingIds = assignmentRepository.findBookingIdsWithExpiredStandardOffers(now);
        if (bookingIds == null || bookingIds.isEmpty()) {
            return;
        }

        // One short transaction per booking. A failure rolls back only that booking (it
        // is simply picked up again on
        // the next run) instead of discarding the work done for every other booking in
        // the batch.
        for (UUID bookingId : bookingIds) {
            try {
                inOwnTransaction(() -> expireOffersAndCascade(bookingId, now));
            } catch (Exception e) {
                logger.error("[OFFER_EXPIRY_FAILED] bookingId={}: {}", bookingId, e.getMessage(), e);
            }
        }
    }

    /**
     * Times out one booking's expired offers and, if nobody holds an offer any
     * more, offers the booking to the next
     * batch.
     *
     * <p>
     * LOCK ORDER: the booking row first, then its offers. That is the order
     * acceptance and rejection use. The
     * sweeper used to update the offers first and take the booking afterwards, so a
     * worker accepting at the very
     * moment their offer expired made the two wait for each other's row and
     * PostgreSQL aborted one of them with
     * "deadlock detected". Under the lock the offers are read afresh, so an offer
     * that was accepted a moment ago is
     * never overwritten with TIMEOUT.
     */
    private void expireOffersAndCascade(UUID bookingId, Instant now) {
        Booking booking = lockBooking(bookingId).orElse(null);
        if (booking == null) {
            return;
        }
        List<BookingAssignment> expired = assignmentRepository
                .findByBooking_BookingIdAndStatus(bookingId, AssignmentStatus.PENDING).stream()
                .filter(a -> a.getScore() == null && a.getExpiresAt() != null && a.getExpiresAt().isBefore(now))
                .toList();
        if (expired.isEmpty()) {
            return; // answered or already handled since the list of bookings was read
        }
        for (BookingAssignment assignment : expired) {
            assignment.setStatus(AssignmentStatus.TIMEOUT);
            assignment.setRespondedAt(now);
            assignmentRepository.save(assignment);
        }
        if (booking.getStatus() == BookingStage.SEARCHING || booking.getStatus() == BookingStage.REQUESTED) {
            List<BookingAssignment> remainingPending = assignmentRepository
                    .findByBooking_BookingIdAndStatus(bookingId, AssignmentStatus.PENDING);
            if (remainingPending.isEmpty()) {
                cascadeToNextBatch(booking, null);
            }
        }
    }

    private void cascadeToNextBatch(Booking booking, UUID targetSubServiceId) {
        UUID serviceId = booking.getService() != null ? booking.getService().getServiceId() : null;
        String servicePincode = booking.getServicePincode();

        // Workers who already received an offer for this booking (whatever the outcome)
        // are never offered it again
        List<BookingAssignment> pastAssignments = assignmentRepository.findByBooking_BookingId(booking.getBookingId());
        Set<UUID> attemptedWorkerIds = new HashSet<>();
        for (BookingAssignment a : pastAssignments) {
            attemptedWorkerIds.add(a.getWorker().getWorkerId());
        }

        // Widen the radius until a tier yields at least one worker who has NOT been
        // offered the job yet. Stopping at
        // the first non-empty tier would declare the booking exhausted while wider
        // tiers still hold untried workers.
        // The booking's pincode is passed so the same rules as the first dispatch apply
        // (working pincodes, location
        // freshness for same-pincode workers); without it the cascade silently skipped
        // them.
        List<Worker> nextCandidates = Collections.emptyList();
        for (double tier : RADIUS_EXPANSION_TIERS) {
            nextCandidates = findEligibleCandidateWorkers(
                    serviceId,
                    targetSubServiceId,
                    booking.getUserLat(),
                    booking.getUserLng(),
                    tier,
                    servicePincode,
                    new LinkedHashMap<>()).stream()
                    .filter(w -> !attemptedWorkerIds.contains(w.getWorkerId()))
                    .filter(w -> !holdsOverlappingSlot(w, booking))
                    .toList();
            if (!nextCandidates.isEmpty())
                break;
        }

        if (nextCandidates.isEmpty()) {
            logger.warn("Exhausted all eligible worker batches for booking {}", booking.getBookingId());
            booking.setStatus(BookingStage.WORKER_NOT_FOUND);
            bookingRepository.save(booking);
            notifyCustomerWorkerNotFound(booking);

            recordDispatchAuditLog(
                    booking,
                    serviceId,
                    radiusMeters,
                    0,
                    Map.of("ALL_WORKERS", "EXHAUSTED_OR_DECLINED"),
                    null,
                    "CONSUMED",
                    "SENT",
                    "SENT",
                    "WORKER_NOT_FOUND");
        } else {
            int nextAttempt = pastAssignments.size() / dispatchBatchSize + 1;
            dispatchToBatch(booking, nextCandidates, nextAttempt);
        }
    }

    /**
     * Candidate discovery: Redis GEO + PostGIS fallback with strict category,
     * skills, and online filtering.
     */
    public List<Worker> findEligibleCandidateWorkers(UUID serviceId, UUID subServiceId,
            double userLat, double userLng,
            double effectiveRadius) {
        return findEligibleCandidateWorkers(serviceId, subServiceId, userLat, userLng, effectiveRadius, null,
                new LinkedHashMap<>());
    }

    public List<Worker> findEligibleCandidateWorkers(UUID serviceId, UUID subServiceId,
            double userLat, double userLng,
            double effectiveRadius,
            Map<String, String> rejectionReasons) {
        return findEligibleCandidateWorkers(serviceId, subServiceId, userLat, userLng, effectiveRadius, null,
                rejectionReasons);
    }

    public List<Worker> findEligibleCandidateWorkers(UUID serviceId, UUID subServiceId,
            double userLat, double userLng,
            double effectiveRadius,
            String servicePincode,
            Map<String, String> rejectionReasons) {
        return findEligibleCandidateWorkers(
                serviceId, subServiceId, userLat, userLng, effectiveRadius, servicePincode, true, rejectionReasons);
    }

    private List<Worker> findEligibleCandidateWorkers(UUID serviceId, UUID subServiceId,
            double userLat, double userLng,
            double effectiveRadius,
            String servicePincode,
            boolean enforceWorkingHours,
            Map<String, String> rejectionReasons) {
        List<Worker> candidates = new ArrayList<>();
        Set<UUID> workerIds = new HashSet<>();

        if (Double.isNaN(userLat) || Double.isNaN(userLng) || Math.abs(userLat) > 90.0 || Math.abs(userLng) > 180.0) {
            logger.warn("Invalid customer coordinates for dispatch: lat={}, lng={}", userLat, userLng);
            return Collections.emptyList();
        }

        // 1. Redis GEO radius query — query active_workers_geo, then zone & global sets if needed
        Set<UUID> evaluatedRedisWorkerIds = new HashSet<>();
        Map<UUID, Point> redisLivePoints = new HashMap<>();
        try {
            double radiusKm = effectiveRadius / 1000.0;
            Circle searchArea = new Circle(new Point(userLng, userLat), new Distance(radiusKm, Metrics.KILOMETERS));
            GeoOperationsWrapper geoResults = queryRedisGeoCandidates(searchArea, servicePincode);
            for (RedisGeoCommands.GeoLocation<String> geoLoc : geoResults.locations()) {
                try {
                    UUID candidateId = UUID.fromString(geoLoc.getName());
                    Worker worker = workerRepository.findById(candidateId)
                            .or(() -> workerRepository.findByUser_UserId(candidateId))
                            .orElse(null);
                    if (worker != null) {
                        UUID canonicalId = worker.getWorkerId() != null ? worker.getWorkerId() : candidateId;
                        evaluatedRedisWorkerIds.add(canonicalId);
                        Point pt = geoLoc.getPoint();
                        if (pt != null && WorkerPresenceService.isUsableCoordinate(pt.getY(), pt.getX())) {
                            redisLivePoints.put(canonicalId, pt);
                            hydrateMissingCoordinatesFromRedis(worker, pt);
                        }
                        String workerKey = canonicalId.toString();
                        String prevReason = rejectionReasons != null ? rejectionReasons.get(workerKey) : null;
                        Map<String, String> targetReasons = (rejectionReasons != null
                                && prevReason != null
                                && !"OUTSIDE_RADIUS".equals(prevReason))
                                        ? null
                                        : rejectionReasons;
                        boolean eligible = isCandidateEligibleInternal(worker, serviceId, subServiceId, servicePincode,
                                enforceWorkingHours, targetReasons);
                        double dist = WorkerPresenceService.isUsableCoordinate(worker.getCurrentLat(), worker.getCurrentLng())
                                ? calculateHaversineDistance(userLat, userLng, worker.getCurrentLat(), worker.getCurrentLng())
                                : 0.0;
                        logWorkerDispatchDiagnostics(null, worker, serviceId, subServiceId, servicePincode,
                                dist, effectiveRadius, eligible,
                                eligible ? "OK" : (rejectionReasons != null ? rejectionReasons.getOrDefault(workerKey, "EXCLUDED") : "EXCLUDED"));
                        if (eligible && workerIds.add(canonicalId)) {
                            candidates.add(worker);
                        }
                    } else if (rejectionReasons != null) {
                        rejectionReasons.putIfAbsent(candidateId.toString(), "WORKER_NOT_AVAILABLE");
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            logger.warn("Redis GEO lookup fallback to DB query: {}", e.getMessage());
        }

        // 2. Merge active verified online workers from PostgreSQL so any online worker not yet
        // present in Redis GEO (or during temporary Redis unavailability) is still evaluated and ranked.
        List<Worker> dbOnlineWorkers = workerRepository.findByIsOnlineTrueAndIsVerifiedTrue();
        if (dbOnlineWorkers != null && !dbOnlineWorkers.isEmpty()) {
            List<Worker> matchedDbWorkers = dbOnlineWorkers.stream()
                    .filter(w -> w != null && (w.getWorkerId() == null || !evaluatedRedisWorkerIds.contains(w.getWorkerId())))
                    .filter(w -> {
                        String wkKey = w.getWorkerId() != null ? w.getWorkerId().toString() : "unknown";
                        if (servicePincode != null && !servicePincode.isBlank() && !matchesWorkingPincode(w, servicePincode)) {
                            if (rejectionReasons != null)
                                rejectionReasons.putIfAbsent(wkKey, "PINCODE_NOT_SERVICED");
                            logWorkerDispatchDiagnostics(null, w, serviceId, subServiceId, servicePincode,
                                    -1.0, effectiveRadius, false, "PINCODE_NOT_SERVICED");
                            return false;
                        }
                        if (w.getBlockedUntil() != null && w.getBlockedUntil().isAfter(Instant.now())) {
                            if (rejectionReasons != null)
                                rejectionReasons.putIfAbsent(wkKey, "WORKER_BLOCKED");
                            logWorkerDispatchDiagnostics(null, w, serviceId, subServiceId, servicePincode,
                                    -1.0, effectiveRadius, false, "WORKER_BLOCKED");
                            return false;
                        }
                        if (!WorkerPresenceService.isUsableCoordinate(w.getCurrentLat(), w.getCurrentLng())) {
                            if (rejectionReasons != null)
                                rejectionReasons.putIfAbsent(wkKey, "LOCATION_MISSING");
                            logWorkerDispatchDiagnostics(null, w, serviceId, subServiceId, servicePincode,
                                    -1.0, effectiveRadius, false, "LOCATION_MISSING");
                            return false;
                        }
                        // Check live presence and GPS freshness BEFORE distance so days-old stale coordinates
                        // never report a misleading OUTSIDE_RADIUS ("No Partners Nearby") verdict.
                        if (presenceService != null && !presenceService.isDispatchable(w)) {
                            if (rejectionReasons != null)
                                rejectionReasons.put(wkKey, "HEARTBEAT_EXPIRED");
                            logWorkerDispatchDiagnostics(null, w, serviceId, subServiceId, servicePincode,
                                    -1.0, effectiveRadius, false, "HEARTBEAT_EXPIRED");
                            return false;
                        }
                        if (isWorkerLocationStale(w, servicePincode)) {
                            if (rejectionReasons != null)
                                rejectionReasons.put(wkKey, "LOCATION_STALE");
                            logWorkerDispatchDiagnostics(null, w, serviceId, subServiceId, servicePincode,
                                    -1.0, effectiveRadius, false, "LOCATION_STALE");
                            return false;
                        }
                        double dist = calculateHaversineDistance(userLat, userLng, w.getCurrentLat(),
                                w.getCurrentLng());
                        if (dist > effectiveRadius) {
                            if (rejectionReasons != null)
                                rejectionReasons.putIfAbsent(wkKey, "OUTSIDE_RADIUS");
                            logWorkerDispatchDiagnostics(null, w, serviceId, subServiceId, servicePincode,
                                    dist, effectiveRadius, false, "OUTSIDE_RADIUS");
                            return false;
                        }
                        // Allow a wider radius tier that now reaches this worker to replace an earlier
                        // OUTSIDE_RADIUS placeholder with the worker's real eligibility failure reason.
                        String previousReason = rejectionReasons != null ? rejectionReasons.get(wkKey) : null;
                        Map<String, String> targetReasons = (rejectionReasons != null
                                && previousReason != null
                                && !"OUTSIDE_RADIUS".equals(previousReason))
                                        ? null
                                        : rejectionReasons;
                        boolean eligible = isCandidateEligibleInternal(w, serviceId, subServiceId, servicePincode,
                                enforceWorkingHours, targetReasons);
                        logWorkerDispatchDiagnostics(null, w, serviceId, subServiceId, servicePincode,
                                dist, effectiveRadius, eligible,
                                eligible ? "OK" : (rejectionReasons != null ? rejectionReasons.getOrDefault(wkKey, "EXCLUDED") : "EXCLUDED"));
                        return eligible;
                    })
                    .sorted(Comparator.comparingDouble(
                            w -> calculateHaversineDistance(userLat, userLng, w.getCurrentLat(), w.getCurrentLng())))
                    .toList();
            for (Worker w : matchedDbWorkers) {
                if (workerIds.add(w.getWorkerId())) {
                    candidates.add(w);
                }
            }
        }

        // Sort candidates by proximity to customer (prefer live Redis GEO point when available)
        candidates.sort(Comparator.comparingDouble(w -> {
            Point redisPt = w.getWorkerId() != null ? redisLivePoints.get(w.getWorkerId()) : null;
            double wLat = redisPt != null ? redisPt.getY() : (w.getCurrentLat() != null ? w.getCurrentLat() : userLat);
            double wLng = redisPt != null ? redisPt.getX() : (w.getCurrentLng() != null ? w.getCurrentLng() : userLng);
            return calculateHaversineDistance(userLat, userLng, wLat, wLng);
        }));

        return candidates;
    }

    private record GeoOperationsWrapper(List<RedisGeoCommands.GeoLocation<String>> locations) {
    }

    private GeoOperationsWrapper queryRedisGeoCandidates(Circle searchArea, String servicePincode) {
        if (redisTemplate == null) {
            return new GeoOperationsWrapper(Collections.emptyList());
        }
        var geoOps = redisTemplate.opsForGeo();
        if (geoOps == null) {
            return new GeoOperationsWrapper(Collections.emptyList());
        }
        List<RedisGeoCommands.GeoLocation<String>> collected = new ArrayList<>();
        Set<String> seenNames = new HashSet<>();

        GeoResults<RedisGeoCommands.GeoLocation<String>> primary = geoOps.radius("active_workers_geo", searchArea);
        appendGeoLocations(primary, seenNames, collected);

        String cleanPin = servicePincode != null ? servicePincode.replaceAll("\\D", "") : "";
        if (cleanPin.length() == 6) {
            GeoResults<RedisGeoCommands.GeoLocation<String>> zoned = geoOps.radius("geo:workers:" + cleanPin, searchArea);
            appendGeoLocations(zoned, seenNames, collected);
        }

        if (collected.isEmpty()) {
            GeoResults<RedisGeoCommands.GeoLocation<String>> global = geoOps.radius("geo:workers:global", searchArea);
            appendGeoLocations(global, seenNames, collected);
        }
        return new GeoOperationsWrapper(collected);
    }

    private static void appendGeoLocations(
            GeoResults<RedisGeoCommands.GeoLocation<String>> results,
            Set<String> seenNames,
            List<RedisGeoCommands.GeoLocation<String>> out) {
        if (results == null || results.getContent() == null) {
            return;
        }
        for (var entry : results.getContent()) {
            if (entry != null && entry.getContent() != null && entry.getContent().getName() != null
                    && seenNames.add(entry.getContent().getName())) {
                out.add(entry.getContent());
            }
        }
    }

    private void hydrateMissingCoordinatesFromRedis(Worker worker, Point redisPoint) {
        if (worker == null || redisPoint == null) {
            return;
        }
        if (!WorkerPresenceService.isUsableCoordinate(worker.getCurrentLat(), worker.getCurrentLng())) {
            worker.setCurrentLat(redisPoint.getY());
            worker.setCurrentLng(redisPoint.getX());
            if (worker.getLastLocationUpdatedAt() == null) {
                worker.setLastLocationUpdatedAt(Instant.now());
            }
        }
    }

    private boolean isWorkerLocationStale(Worker worker, String servicePincode) {
        if (worker == null || worker.getLastLocationUpdatedAt() == null) {
            return false;
        }
        boolean samePincode = matchesWorkingPincode(worker, servicePincode);
        long thresholdMinutes = samePincode
                ? Math.max(1L, samePincodeLocationMaxAgeMinutes)
                : Math.max(1L, locationMaxAgeMinutes);
        return worker.getLastLocationUpdatedAt().isBefore(Instant.now().minus(thresholdMinutes, ChronoUnit.MINUTES));
    }

    private void logWorkerDispatchDiagnostics(
            UUID bookingId,
            Worker worker,
            UUID serviceId,
            UUID targetSubServiceId,
            String servicePincode,
            double distanceMeters,
            double radiusLimitMeters,
            boolean dispatchEligible,
            String reason) {
        if (worker == null) {
            return;
        }
        try {
            boolean online = Boolean.TRUE.equals(worker.getIsOnline());
            boolean verified = Boolean.TRUE.equals(worker.getIsVerified());
            boolean gpsValid = WorkerPresenceService.isUsableCoordinate(worker.getCurrentLat(), worker.getCurrentLng())
                    && !isWorkerLocationStale(worker, servicePincode);
            boolean withinRadius = distanceMeters >= 0.0 && distanceMeters <= radiusLimitMeters;
            boolean pincodeMatch = (servicePincode == null || servicePincode.isBlank())
                    || (worker.getWorkingPincodes() == null || worker.getWorkingPincodes().isBlank())
                    || matchesWorkingPincode(worker, servicePincode);
            boolean serviceMatch = !"SERVICE_NOT_SUPPORTED".equals(reason)
                    && (reason == null || !reason.startsWith("SERVICE_APPROVAL_"))
                    && !"GENDER_PREFERENCE_MISMATCH".equals(reason);
            boolean available = online
                    && !"WORKER_BUSY".equals(reason)
                    && !"WORKER_BLOCKED".equals(reason)
                    && !"WORKER_NOT_AVAILABLE".equals(reason)
                    && !"WORKER_ON_LEAVE".equals(reason)
                    && !"OUTSIDE_WORKING_HOURS".equals(reason)
                    && !"HEARTBEAT_EXPIRED".equals(reason);

            logger.info(
                    "[WORKER_DISPATCH_DIAG] bookingId={} WORKER_ID={} ONLINE={} VERIFIED={} AVAILABLE={} SERVICE_MATCH={} PINCODE_MATCH={} GPS_VALID={} WITHIN_RADIUS={} DISPATCH_ELIGIBLE={} DISTANCE_M={} REASON={}",
                    bookingId,
                    worker.getWorkerId(),
                    online,
                    verified,
                    available,
                    serviceMatch,
                    pincodeMatch,
                    gpsValid,
                    withinRadius,
                    dispatchEligible,
                    distanceMeters >= 0 ? Math.round(distanceMeters) : -1,
                    reason);
        } catch (Exception ignored) {
        }
    }

    public boolean isCandidateEligible(Worker worker, UUID targetSubServiceId) {
        return isCandidateEligible(worker, null, targetSubServiceId, null, new LinkedHashMap<>());
    }

    public boolean isCandidateEligible(Worker worker, UUID serviceId, UUID targetSubServiceId,
            Map<String, String> rejectionReasons) {
        return isCandidateEligible(worker, serviceId, targetSubServiceId, null, rejectionReasons);
    }

    public boolean isCandidateEligible(Worker worker, UUID serviceId, UUID targetSubServiceId, String servicePincode,
            Map<String, String> rejectionReasons) {
        return isCandidateEligibleInternal(worker, serviceId, targetSubServiceId, servicePincode, true, rejectionReasons);
    }

    private boolean isCandidateEligibleInternal(Worker worker, UUID serviceId, UUID targetSubServiceId,
            String servicePincode, boolean enforceWorkingHours, Map<String, String> rejectionReasons) {
        if (worker == null)
            return false;
        String wId = worker.getWorkerId() != null ? worker.getWorkerId().toString() : "unknown";

        // 1. Online check
        if (!Boolean.TRUE.equals(worker.getIsOnline())) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "WORKER_OFFLINE");
            return false;
        }

        // 2. Verification check
        if (!Boolean.TRUE.equals(worker.getIsVerified())) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "WORKER_NOT_APPROVED");
            return false;
        }

        // 3. Blocked / Penalty penalty check
        if (worker.getBlockedUntil() != null && worker.getBlockedUntil().isAfter(Instant.now())) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "WORKER_NOT_AVAILABLE");
            return false;
        }

        // 3b. Presence: the worker must have a live heartbeat (default TTL 60s). Redis
        // GEO members never
        // expire, and is_online stays true after an unexpected disconnect, so this is
        // what stops dispatch to
        // a worker who has silently gone away. Checked before the costlier DB queries
        // below.
        if (presenceService != null && !presenceService.isDispatchable(worker)) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "HEARTBEAT_EXPIRED");
            long gpsAgeSec = worker.getLastLocationUpdatedAt() != null
                    ? Math.max(0, Instant.now().getEpochSecond() - worker.getLastLocationUpdatedAt().getEpochSecond())
                    : -1;
            logger.info("[WORKER_DIAG] workerId={}, isOnline={}, isVerified={}, workerPincodes={}, customerPincode={}, redisPresence=MISSING, gpsAgeSeconds={}, reasonCode=HEARTBEAT_EXPIRED, internalReason=REDIS_PRESENCE_MISSING",
                    wId, worker.getIsOnline(), worker.getIsVerified(), worker.getWorkingPincodes(),
                    servicePincode, gpsAgeSec);
            return false;
        }

        // 4. Active job check (guarding against stale/abandoned bookings > 12h)
        List<BookingStage> activeStages = List.of(
                BookingStage.ACCEPTED,
                BookingStage.CONFIRMED,
                BookingStage.ON_THE_WAY,
                BookingStage.ARRIVED,
                BookingStage.IN_PROGRESS);
        Instant busyCheckAt = Instant.now();
        List<Booking> activeBookings = bookingRepository.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(
                worker.getWorkerId(), activeStages);
        boolean hasGenuineActiveJob = activeBookings.stream()
                .anyMatch(b -> WorkerBusyRules.blocksInstantWork(b, busyCheckAt));
        if (hasGenuineActiveJob) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "WORKER_BUSY");
            return false;
        }

        List<BookingAssignment> activeAssignments = assignmentRepository.findByWorker_WorkerIdAndStatus(
                worker.getWorkerId(), AssignmentStatus.ACCEPTED);
        boolean hasActiveAcceptedJob = activeAssignments.stream()
                .anyMatch(a -> a.getBooking() != null && activeStages.contains(a.getBooking().getStatus())
                        && WorkerBusyRules.blocksInstantWork(a.getBooking(), busyCheckAt));
        if (hasActiveAcceptedJob) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "WORKER_BUSY");
            return false;
        }

        // 4b. Leave (Time-Off) & Configured Working Hours check (IST)
        ZonedDateTime nowIst = ZonedDateTime.now(ZoneId.of("Asia/Kolkata"));
        if (timeOffRepository != null && worker.getWorkerId() != null) {
            List<WorkerTimeOff> leaves = timeOffRepository.findByWorkerAndDate(worker.getWorkerId(),
                    nowIst.toLocalDate());
            if (leaves != null && !leaves.isEmpty()) {
                if (rejectionReasons != null)
                    rejectionReasons.put(wId, "WORKER_ON_LEAVE");
                return false;
            }
        }
        if (enforceWorkingHours && availabilityRepository != null && worker.getWorkerId() != null) {
            Optional<WorkerAvailability> waOpt = availabilityRepository.findByWorker_WorkerIdAndDayOfWeek(
                    worker.getWorkerId(), nowIst.getDayOfWeek().getValue());
            if (waOpt.isPresent()) {
                WorkerAvailability wa = waOpt.get();
                LocalTime nowTime = nowIst.toLocalTime();
                boolean dayOff = !Boolean.TRUE.equals(wa.getIsAvailable());
                boolean outsideHours = (wa.getStartTime() != null && nowTime.isBefore(wa.getStartTime()))
                        || (wa.getEndTime() != null && nowTime.isAfter(wa.getEndTime()));
                boolean inBreak = wa.getBreakStartTime() != null && wa.getBreakEndTime() != null
                        && !nowTime.isBefore(wa.getBreakStartTime()) && nowTime.isBefore(wa.getBreakEndTime());
                if (dayOff || outsideHours || inBreak) {
                    if (rejectionReasons != null)
                        rejectionReasons.put(wId, "OUTSIDE_WORKING_HOURS");
                    return false;
                }
            }
        }

        // 5. Location validity & freshness check
        if (worker.getCurrentLat() == null || worker.getCurrentLng() == null) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "LOCATION_MISSING");
            return false;
        }
        if (Math.abs(worker.getCurrentLat()) > 90.0 || Math.abs(worker.getCurrentLng()) > 180.0 ||
                (worker.getCurrentLat() == 0.0 && worker.getCurrentLng() == 0.0)) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "LOCATION_MISSING");
            return false;
        }
        if (isWorkerLocationStale(worker, servicePincode)) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "LOCATION_STALE");
            return false;
        }

        // 6. V29 Worker-Service Eligibility, Approval Status, Gender Preference & Legacy Link check
        ServiceEntity targetService = (serviceId != null && serviceRepository != null)
                ? serviceRepository.findById(serviceId).orElse(null)
                : null;

        if (targetSubServiceId != null || serviceId != null) {
            boolean qualified = false;
            boolean restrictedService = ServiceQualificationPolicy.requiresExplicitApproval(targetService, false);

            if (serviceId != null && eligibilityRepository != null) {
                Optional<WorkerServiceEligibility> eligibilityOpt =
                        eligibilityRepository.findByWorker_WorkerIdAndService_ServiceId(worker.getWorkerId(), serviceId);
                if (eligibilityOpt.isPresent()) {
                    WorkerServiceEligibility wse = eligibilityOpt.get();
                    if (wse.getApprovalStatus() != WorkerEligibilityApprovalStatus.APPROVED) {
                        if (rejectionReasons != null)
                            rejectionReasons.put(wId, "SERVICE_APPROVAL_" + wse.getApprovalStatus().name());
                        return false;
                    }
                    qualified = true;
                } else if (restrictedService) {
                    if (rejectionReasons != null)
                        rejectionReasons.put(wId, "SERVICE_APPROVAL_REQUIRED");
                    return false;
                }
            } else if (restrictedService) {
                if (rejectionReasons != null)
                    rejectionReasons.put(wId, "SERVICE_APPROVAL_REQUIRED");
                return false;
            }

            if (!qualified && targetSubServiceId != null) {
                qualified = workerServiceLinkRepository.existsById_WorkerIdAndId_SubServiceId(worker.getWorkerId(),
                        targetSubServiceId)
                        || workerServiceLinkRepository.existsByWorkerIdAndSubServiceOrServiceId(worker.getWorkerId(),
                                targetSubServiceId);
            }

            if (!qualified && serviceId != null) {
                qualified = workerServiceLinkRepository.existsByWorkerIdAndServiceId(worker.getWorkerId(), serviceId);
            }

            if (!qualified) {
                if (rejectionReasons != null)
                    rejectionReasons.put(wId, "SERVICE_NOT_SUPPORTED");
                return false;
            }
        }

        if (targetService != null && targetService.getGenderPreference() != null
                && targetService.getGenderPreference() != GenderPreference.ANY) {
            String workerGender = worker.getGender() != null ? worker.getGender().trim() : "";
            if (!targetService.getGenderPreference().name().equalsIgnoreCase(workerGender)) {
                if (rejectionReasons != null)
                    rejectionReasons.put(wId, "GENDER_PREFERENCE_MISMATCH");
                return false;
            }
        }

        // 7. Strict working PIN code match: cross-PIN assignment is never permitted.
        if (!matchesWorkingPincode(worker, servicePincode)) {
            if (rejectionReasons != null)
                rejectionReasons.put(wId, "PINCODE_NOT_SERVICED");
            return false;
        }
        return true;
    }

    public boolean matchesWorkingPincode(Worker worker, String servicePincode) {
        if (worker == null) {
            return false;
        }
        return PincodeUtils.matchesWorkingPincode(worker.getWorkingPincodes(), servicePincode);
    }

    /**
     * TTL of the public nearby-workers result cache (seconds, 0 = off). The field
     * default is 0 so that directly
     * constructed instances (unit tests) are unaffected; Spring injects the
     * configured value (default 10).
     */
    @Value("${homeease.public-api.nearby-workers.cache-seconds:10}")
    private int nearbyCacheSeconds = 0;

    @Value("${homeease.public-api.nearby-workers.h3-enabled:false}")
    private boolean nearbyH3Enabled = false;

    private volatile NearbyWorkersCache<NearbyWorkerDto> nearbyWorkersCache;

    private NearbyWorkersCache<NearbyWorkerDto> nearbyCache() {
        NearbyWorkersCache<NearbyWorkerDto> c = nearbyWorkersCache;
        if (c == null) {
            synchronized (this) {
                c = nearbyWorkersCache;
                if (c == null) {
                    c = new NearbyWorkersCache<>(nearbyCacheSeconds, 4, 2000, System::currentTimeMillis, nearbyH3Enabled);
                    nearbyWorkersCache = c;
                }
            }
        }
        return c;
    }

    public List<NearbyWorkerDto> findNearbyAvailableWorkers(UUID serviceId, UUID subServiceId,
            double userLat, double userLng,
            Double radiusMeters) {
        double effectiveRadius = (radiusMeters != null && radiusMeters > 0) ? radiusMeters : this.radiusMeters;
        // Public, unauthenticated, ~12 Redis commands per uncached call: share results
        // within a ~11 m cell for a
        // few seconds (see NearbyWorkersCache). Same response shape; distances may
        // differ by about one cell width.
        return nearbyCache().get(serviceId, subServiceId, userLat, userLng, effectiveRadius,
                () -> computeNearbyAvailableWorkers(serviceId, subServiceId, userLat, userLng, effectiveRadius));
    }

    private List<NearbyWorkerDto> computeNearbyAvailableWorkers(UUID serviceId, UUID subServiceId,
            double userLat, double userLng,
            double effectiveRadius) {
        List<Worker> candidates = findEligibleCandidateWorkers(serviceId, subServiceId, userLat, userLng,
                effectiveRadius);

        List<NearbyWorkerDto> dtoList = new ArrayList<>();
        for (Worker w : candidates) {
            double distanceMeters = calculateHaversineDistance(
                    userLat, userLng,
                    w.getCurrentLat() != null ? w.getCurrentLat() : userLat,
                    w.getCurrentLng() != null ? w.getCurrentLng() : userLng);
            int etaMins = Math.max(10, (int) Math.round((distanceMeters / 400.0) + 5));

            dtoList.add(NearbyWorkerDto.builder()
                    .workerId(w.getWorkerId())
                    .fullName(w.getUser() != null ? w.getUser().getFullName() : "HomeEase Partner")
                    .rating(4.8)
                    .distanceMeters((double) Math.round(distanceMeters))
                    .estimatedArrivalMinutes(etaMins)
                    .avatarUrl(w.getAvatarUrl())
                    .isOnline(w.getIsOnline())
                    .build());
        }
        return dtoList;
    }

    @Transactional(readOnly = true)
    public List<WorkerBookingRequestResponse> getPendingRequestsForWorker(UUID userId) {
        Worker worker = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId))
                .orElse(null);
        if (worker == null) {
            return Collections.emptyList();
        }

        List<BookingAssignment> pending = assignmentRepository
                .findByWorker_WorkerIdAndStatus(worker.getWorkerId(), AssignmentStatus.PENDING);

        List<WorkerBookingRequestResponse> requests = new ArrayList<>();
        Set<UUID> seenBookingIds = new HashSet<>();
        Instant now = Instant.now();

        for (BookingAssignment assignment : pending) {
            if (assignment.getExpiresAt() != null && assignment.getExpiresAt().isBefore(now)) {
                continue;
            }

            Booking booking = assignment.getBooking();
            if (booking != null && booking.getBookingId() != null && !seenBookingIds.add(booking.getBookingId())) {
                continue;
            }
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
                String customerAddress = booking.getRecipientAddress() != null
                        && !booking.getRecipientAddress().isBlank()
                                ? booking.getRecipientAddress()
                                : "Customer Location";

                ServiceEntity svc = resolveServiceSafe(booking);
                String displayServiceName = booking.getServiceNameSnapshot() != null
                        ? booking.getServiceNameSnapshot()
                        : serviceName;
                requests.add(WorkerBookingRequestResponse.builder()
                        .bookingId(booking.getBookingId())
                        .serviceId(svc != null ? svc.getServiceId() : null)
                        .bookingType(booking.getBookingType() != null ? booking.getBookingType().name() : "INSTANT")
                        .status(booking.getStatus().name())
                        .serviceName(displayServiceName)
                        .subServiceName(displayServiceName)
                        .customerName(customerName)
                        .customerPhone(customerPhone)
                        .customerAddress(customerAddress)
                        .pincode(booking.getServicePincode())
                        .servicePincode(booking.getServicePincode())
                        .userLat(booking.getUserLat())
                        .userLng(booking.getUserLng())
                        .totalAmount(booking.getTotalAmount())
                        .workerPayout(booking.getWorkerPayoutSnapshot())
                        .durationMinutes(booking.getDurationMinutes() != null
                                ? booking.getDurationMinutes()
                                : (svc != null ? svc.getEstimatedMinutes() : null))
                        .pricingVersion(booking.getPricingVersion())
                        .includedTasks(svc != null ? parseJsonStringList(svc.getIncludedTasksJson()) : null)
                        .excludedTasks(svc != null ? parseJsonStringList(svc.getExcludedTasksJson()) : null)
                        .equipmentRequirements(svc != null ? svc.getEquipmentRequirements() : null)
                        .requireCompletionPhoto(svc != null ? svc.getRequireCompletionPhoto() : null)
                        .requireStartPin(svc != null ? svc.getRequireStartPin() : null)
                        .scheduledAt(booking.getScheduledAt())
                        .scheduledEndAt(booking.getScheduledEndAt())
                        .expiresAt(assignment.getExpiresAt())
                        .estimatedArrivalMinutes(booking.getEstimatedArrivalMinutes())
                        .createdAt(booking.getCreatedAt())
                        .build());
            }
        }
        logger.info("[WORKER_RECEIVED] workerUserId={}, pendingCount={}", userId, requests.size());
        return requests;
    }

    /**
     * Everything one worker alert needs, read while the transaction (and its
     * persistence context) is still open.
     * It is delivered only after that transaction has committed, so nothing lazy is
     * touched afterwards.
     */
    private record WorkerJobAlert(UUID bookingId, UUID workerId, UUID workerUserId, String serviceName,
            Map<String, Object> payload) {
    }

    /**
     * Builds the alert now and delivers it (STOMP + FCM) only once the current
     * transaction has committed.
     */
    private void queueWorkerJobAlert(Worker worker, Booking booking) {
        queueWorkerJobAlert(worker, booking, null);
    }

    private void queueWorkerJobAlert(Worker worker, Booking booking, Instant expiresAt) {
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

        ServiceEntity alertService = resolveServiceSafe(booking);
        String alertServiceName = booking.getServiceNameSnapshot() != null
                ? booking.getServiceNameSnapshot()
                : serviceName;
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "NEW_JOB_REQUEST");
        payload.put("bookingId", booking.getBookingId().toString());
        if (alertService != null && alertService.getServiceId() != null) {
            payload.put("serviceId", alertService.getServiceId().toString());
        }
        payload.put("serviceName", alertServiceName);
        payload.put("subServiceName", alertServiceName);
        payload.put("bookingType", booking.getBookingType() != null ? booking.getBookingType().name() : "INSTANT");
        payload.put("totalAmount", booking.getTotalAmount());
        if (booking.getWorkerPayoutSnapshot() != null) {
            payload.put("workerPayout", booking.getWorkerPayoutSnapshot());
        }
        if (booking.getDurationMinutes() != null) {
            payload.put("durationMinutes", booking.getDurationMinutes());
        }
        if (booking.getPricingVersion() != null) {
            payload.put("pricingVersion", booking.getPricingVersion());
        }
        if (alertService != null) {
            payload.put("includedTasks", parseJsonStringList(alertService.getIncludedTasksJson()));
            payload.put("excludedTasks", parseJsonStringList(alertService.getExcludedTasksJson()));
            if (alertService.getEquipmentRequirements() != null) {
                payload.put("equipmentRequirements", alertService.getEquipmentRequirements());
            }
            payload.put("requireCompletionPhoto", Boolean.TRUE.equals(alertService.getRequireCompletionPhoto()));
            payload.put("requireStartPin", !Boolean.FALSE.equals(alertService.getRequireStartPin()));
        }
        payload.put("customerName", customerName);
        payload.put("customerPhone", customerPhone);
        payload.put("customerAddress", customerAddress);
        payload.put("pincode", booking.getServicePincode());
        payload.put("servicePincode", booking.getServicePincode());
        payload.put("customerLat", booking.getUserLat());
        payload.put("customerLng", booking.getUserLng());
        payload.put("userLat", booking.getUserLat());
        payload.put("userLng", booking.getUserLng());
        payload.put("status", booking.getStatus() != null ? booking.getStatus().name() : "SEARCHING");
        if (expiresAt != null) {
            payload.put("expiresAt", expiresAt.toString());
        }
        payload.put("createdAt",
                booking.getCreatedAt() != null ? booking.getCreatedAt().toString() : Instant.now().toString());

        WorkerJobAlert alert = new WorkerJobAlert(booking.getBookingId(), worker.getWorkerId(),
                worker.getUser() != null ? worker.getUser().getUserId() : null, serviceName, payload);
        AfterCommit.run(transactionManager, "worker job alert for booking " + booking.getBookingId(),
                () -> deliverWorkerJobAlert(alert, booking, worker));
    }

    private void deliverWorkerJobAlert(WorkerJobAlert alert, Booking booking, Worker worker) {
        logger.info("[WORKER_NOTIFICATION_SENT] bookingId={}, workerId={}, channel=WS_AND_FCM", alert.bookingId(),
                alert.workerId());
        logger.info("PARTNER_OFFERED: bookingId={}, partnerId={}", alert.bookingId(), alert.workerId());

        // 1. WebSocket topic dispatch
        try {
            messagingTemplate.convertAndSend("/topic/worker/" + alert.workerId() + "/requests", alert.payload());
            messagingTemplate.convertAndSend("/topic/worker/" + alert.workerId() + "/stream", alert.payload());
            if (alert.workerUserId() != null && !alert.workerUserId().equals(alert.workerId())) {
                messagingTemplate.convertAndSend("/topic/worker/" + alert.workerUserId() + "/requests",
                        alert.payload());
                messagingTemplate.convertAndSend("/topic/worker/" + alert.workerUserId() + "/stream", alert.payload());
            }
            recordNotificationDelivery(booking, null, worker, DeliveryChannel.WS,
                    "/topic/worker/" + alert.workerId() + "/requests", DeliveryStatus.SENT);
        } catch (Exception e) {
            logger.warn("[WORKER_NOTIFICATION_FAILED] bookingId={}, workerId={}, channel=WS, error={}",
                    alert.bookingId(), alert.workerId(), e.getClass().getSimpleName());
        }

        // 2. FCM Push Notification
        if (alert.workerUserId() != null) {
            try {
                fcmNotificationService.sendPushNotification(
                        alert.workerUserId(),
                        "New Nearby Job Request!",
                        "A customer requested " + alert.serviceName() + " near your location. Tap to accept!");
                recordNotificationDelivery(booking, null, worker, DeliveryChannel.FCM, "FCM_PUSH", DeliveryStatus.SENT);
            } catch (Exception e) {
                logger.warn("[WORKER_NOTIFICATION_FAILED] bookingId={}, workerId={}, channel=FCM, error={}",
                        alert.bookingId(), alert.workerId(), e.getClass().getSimpleName());
            }
        }
    }

    /**
     * Tells the customer a partner accepted. Delivered only after the acceptance
     * has been committed.
     */
    private void notifyCustomerWorkerAssigned(Booking booking, Worker worker) {
        if (booking.getUser() == null)
            return;
        UUID bookingId = booking.getBookingId();
        User customer = booking.getUser();
        UUID customerId = customer.getUserId();
        String workerName = worker.getUser() != null ? worker.getUser().getFullName() : "HomeEase Partner";

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "WORKER_ASSIGNED");
        payload.put("bookingId", bookingId.toString());
        payload.put("workerId", worker.getWorkerId().toString());
        payload.put("workerName", workerName);
        payload.put("workerPhone", worker.getUser() != null ? worker.getUser().getPhoneNumber() : "");
        payload.put("status", "ACCEPTED");
        // No PIN: this goes to the shared booking topic. The start PIN is issued on arrival and delivered only to
        // the customer's private channel.

        AfterCommit.run(transactionManager, "worker-assigned notification for booking " + bookingId, () -> {
            // WebSocket
            try {
                messagingTemplate.convertAndSend("/topic/booking/" + bookingId, payload);
                messagingTemplate.convertAndSend("/topic/customer/" + customerId + "/booking", payload);
                recordNotificationDelivery(booking, customer, worker, DeliveryChannel.WS, "/topic/booking/" + bookingId,
                        DeliveryStatus.SENT);
            } catch (Exception e) {
                logger.debug("WebSocket notify error: {}", e.getMessage());
            }

            // FCM
            try {
                fcmNotificationService.sendPushNotification(
                        customerId,
                        "Partner Assigned!",
                        workerName + " has accepted your booking and is preparing for your service.");
                recordNotificationDelivery(booking, customer, worker, DeliveryChannel.FCM, "FCM_PUSH",
                        DeliveryStatus.SENT);
            } catch (Exception e) {
                logger.debug("FCM notify error: {}", e.getMessage());
            }
        });
    }

    /**
     * Tells the customer no partner could be found. Delivered only after that
     * outcome has been committed.
     */
    private void notifyCustomerWorkerNotFound(Booking booking) {
        notifyCustomerWorkerNotFound(booking, null);
    }

    private void notifyCustomerWorkerNotFound(Booking booking, String reasonCode) {
        if (booking.getUser() == null)
            return;
        UUID customerId = booking.getUser().getUserId();
        UUID bookingId = booking.getBookingId();

        AfterCommit.run(transactionManager, "worker-not-found notification for booking " + bookingId, () -> {
            try {
                Map<String, Object> payload = new HashMap<>();
                payload.put("type", "WORKER_NOT_FOUND");
                payload.put("bookingId", bookingId.toString());
                payload.put("status", "WORKER_NOT_FOUND");
                if (reasonCode != null && !reasonCode.isBlank()) {
                    payload.put("reasonCode", reasonCode);
                }
                payload.put("message", "No partner is currently available in your area. Please try again shortly.");

                messagingTemplate.convertAndSend("/topic/booking/" + bookingId, payload);
                messagingTemplate.convertAndSend("/topic/customer/" + customerId + "/booking", payload);
            } catch (Exception ignored) {
            }

            try {
                fcmNotificationService.sendPushNotification(
                        customerId,
                        "Booking Update",
                        "We are sorry, all partners in your area are currently occupied. Please try again shortly.");
            } catch (Exception ignored) {
            }
        });
    }

    private void broadcastBookingUpdate(Booking booking, String eventType) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("type", eventType);
            payload.put("bookingId", booking.getBookingId().toString());
            payload.put("status", booking.getStatus().name());
            messagingTemplate.convertAndSend("/topic/booking/" + booking.getBookingId(), payload);
            if (booking.getUser() != null) {
                messagingTemplate.convertAndSend("/topic/customer/" + booking.getUser().getUserId() + "/booking",
                        payload);
            }
        } catch (Exception ignored) {
        }
    }

    private void cacheTrackingAssignment(Booking booking, Worker worker) {
        try {
            Map<String, Object> assignment = new HashMap<>();
            assignment.put("bookingId", booking.getBookingId().toString());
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
            redisTemplate.opsForValue().set("tracking:assignment:" + booking.getBookingId(), json,
                    Duration.ofHours(24));
        } catch (Exception e) {
            logger.warn("Redis tracking assignment cache error: {}", e.getMessage());
        }
    }

    /**
     * Clears the previous partner's live assignment and location cache entries on
     * reassignment
     * so stale coordinates disappear immediately and the old partner cannot
     * continue publishing.
     */
    public void clearTrackingStateForReassignment(UUID bookingId) {
        if (bookingId == null) {
            return;
        }
        if (trackingService != null) {
            try {
                trackingService.resetForReassignment(bookingId);
            } catch (Exception e) {
                logger.warn("TrackingService resetForReassignment failed for booking {}: {}", bookingId, e.getMessage());
            }
        }
        try {
            redisTemplate.delete("tracking:session:" + bookingId);
            redisTemplate.delete("tracking:assignment:" + bookingId);
            redisTemplate.delete("tracking:booking:" + bookingId);
            redisTemplate.delete("homeease:tracking:" + bookingId + ":location");
            redisTemplate.delete("homeease:tracking:" + bookingId + ":route");
            redisTemplate.delete("tracking:seq:" + bookingId);
            redisTemplate.delete("tracking:device:" + bookingId);
        } catch (Exception e) {
            logger.warn("Could not clear tracking cache on reassignment for booking {}: {}", bookingId, e.getMessage());
        }
    }

    private void recordNotificationDelivery(Booking booking, User user, Worker worker,
            DeliveryChannel channel, String dest, DeliveryStatus status) {
        try {
            NotificationDelivery delivery = NotificationDelivery.builder()
                    .booking(booking)
                    .user(user)
                    .worker(worker)
                    .channel(channel)
                    .topicDestination(dest)
                    .status(status)
                    .attemptNo(1)
                    .sentAt(Instant.now())
                    .deliveredAt(Instant.now())
                    .build();
            deliveryRepository.save(delivery);
        } catch (Exception ignored) {
        }
    }

    private void recordDispatchAuditLog(Booking booking, UUID serviceId, double radiusMeters,
            int eligibleCount, Map<String, String> rejectionReasons,
            UUID selectedWorkerId, String kafkaStatus,
            String wsStatus, String fcmStatus, String assignmentStatus) {
        if (booking == null)
            return;

        // Structured Section 6 Diagnostics Logging (17 standard fields)
        try {
            String bookingIdStr = booking.getBookingId() != null ? booking.getBookingId().toString() : "N/A";
            String customerIdStr = booking.getUser() != null && booking.getUser().getUserId() != null
                    ? booking.getUser().getUserId().toString()
                    : "N/A";
            String serviceIdStr = serviceId != null ? serviceId.toString()
                    : (booking.getService() != null && booking.getService().getServiceId() != null
                            ? booking.getService().getServiceId().toString()
                            : "N/A");
            String subServiceIdStr = "N/A";
            String bookingTypeStr = booking.getBookingType() != null ? booking.getBookingType().name() : "INSTANT";
            Double customerLat = booking.getUserLat();
            Double customerLng = booking.getUserLng();
            String customerPincode = booking.getServicePincode() != null ? booking.getServicePincode() : "N/A";
            String redisGeoKey = "active_workers_geo";
            int rejectedCount = rejectionReasons != null ? rejectionReasons.size() : 0;
            int redisCandidateCount = eligibleCount + rejectedCount;
            int eligibleWorkerCount = eligibleCount;
            int rejectedWorkerCount = rejectedCount;
            String workerIdStr = selectedWorkerId != null ? selectedWorkerId.toString() : "NONE";
            String primaryRejectionReason = (rejectionReasons != null && !rejectionReasons.isEmpty())
                    ? rejectionReasons.values().iterator().next()
                    : "NONE";
            String dispatchStatus = eligibleCount > 0 ? "SUCCESS" : "NO_ELIGIBLE_WORKERS";
            String kafkaEventStatus = kafkaStatus != null ? kafkaStatus : "SENT";

            logger.info(
                    "[DISPATCH_DIAGNOSTICS] bookingId={} customerId={} serviceId={} subServiceId={} bookingType={} customerLatitude={} customerLongitude={} customerPincode={} redisGeoKey={} redisCandidateCount={} eligibleWorkerCount={} rejectedWorkerCount={} workerId={} rejectionReason={} dispatchStatus={} kafkaEventStatus={} assignmentStatus={}",
                    bookingIdStr, customerIdStr, serviceIdStr, subServiceIdStr, bookingTypeStr,
                    customerLat, customerLng, customerPincode,
                    redisGeoKey, redisCandidateCount, eligibleWorkerCount, rejectedWorkerCount,
                    workerIdStr, primaryRejectionReason, dispatchStatus, kafkaEventStatus, assignmentStatus);

            if (rejectionReasons != null) {
                for (Map.Entry<String, String> entry : rejectionReasons.entrySet()) {
                    logger.info("[DISPATCH_WORKER_REJECTED] bookingId={} workerId={} rejectionReason={}",
                            bookingIdStr, entry.getKey(), entry.getValue());
                }
            }
        } catch (Exception ex) {
            logger.debug("Diagnostics log error: {}", ex.getMessage());
        }

        if (auditLogRepository == null)
            return;
        try {
            String reasonsJson = rejectionReasons != null && !rejectionReasons.isEmpty()
                    ? objectMapper.writeValueAsString(rejectionReasons)
                    : null;

            DispatchAuditLog log = DispatchAuditLog.builder()
                    .booking(booking)
                    .serviceId(serviceId)
                    .customerLat(booking.getUserLat())
                    .customerLng(booking.getUserLng())
                    .searchRadiusMeters(radiusMeters)
                    .eligibleWorkersCount(eligibleCount)
                    .rejectedWorkerReasons(reasonsJson)
                    .selectedWorkerId(selectedWorkerId)
                    .kafkaStatus(kafkaStatus)
                    .websocketStatus(wsStatus)
                    .fcmStatus(fcmStatus)
                    .assignmentStatus(assignmentStatus)
                    .build();

            auditLogRepository.save(log);
        } catch (Exception e) {
            logger.debug("Dispatch audit log save skipped: {}", e.getMessage());
        }
    }

    public static double calculateHaversineDistance(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371000; // meters
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
                Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
                        Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return r * c;
    }
}
