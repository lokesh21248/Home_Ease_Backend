package com.homeease.backend.controller;

import com.homeease.backend.dto.BookingDto.*;
import com.homeease.backend.dto.WorkerDto.WorkerBookingRequestResponse;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.BookingEvent;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.repository.BookingEventRepository;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.BookingServiceItemRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.security.VerifiedCaller;
import com.homeease.backend.service.*;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;

@RestController
@RequestMapping({"/api/v1", "/api"})
@CrossOrigin(origins = "*")
public class BookingController {

    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(BookingController.class);

    private final BookingStateMachine bookingStateMachine;
    private final DispatchEngine dispatchEngine;
    private final InstantBookingService instantBookingService;
    private final ScheduledBookingService scheduledBookingService;
    private final WorkerAvailabilityService availabilityService;
    private final BookingAssignmentService assignmentService;
    private final BookingCancellationService cancellationService;
    private final BookingOtpService bookingOtpService;
    private final ServiceSessionService sessionService;
    private final BookingEventRepository bookingEventRepository;
    private final BookingRepository bookingRepository;
    private final BookingServiceItemRepository bookingServiceItemRepository;
    private final WorkerRepository workerRepository;
    private final com.homeease.backend.repository.ReviewRepository reviewRepository;
    private final JwtService jwtService;
    private final com.homeease.backend.service.LedgerService ledgerService;
    private final com.homeease.backend.service.FraudDetectionService fraudDetectionService;
    private com.homeease.backend.tracking.ArrivalProximityGuard arrivalProximityGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BookingExtensionService extensionService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceDetailService serviceDetailService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homeease.backend.repository.ServiceRepository serviceRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceAreaService serviceAreaService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homeease.backend.repository.BookingSlotRepository bookingSlotRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setArrivalProximityGuard(com.homeease.backend.tracking.ArrivalProximityGuard guard) {
        this.arrivalProximityGuard = guard;
    }

    public BookingController(BookingStateMachine bookingStateMachine,
                             DispatchEngine dispatchEngine,
                             InstantBookingService instantBookingService,
                             ScheduledBookingService scheduledBookingService,
                             WorkerAvailabilityService availabilityService,
                             BookingAssignmentService assignmentService,
                             BookingCancellationService cancellationService,
                             BookingOtpService bookingOtpService,
                             ServiceSessionService sessionService,
                             BookingEventRepository bookingEventRepository,
                             BookingRepository bookingRepository,
                             BookingServiceItemRepository bookingServiceItemRepository,
                             WorkerRepository workerRepository,
                             com.homeease.backend.repository.ReviewRepository reviewRepository,
                             JwtService jwtService,
                             com.homeease.backend.service.LedgerService ledgerService,
                             com.homeease.backend.service.FraudDetectionService fraudDetectionService) {
        this.bookingStateMachine = bookingStateMachine;
        this.dispatchEngine = dispatchEngine;
        this.instantBookingService = instantBookingService;
        this.scheduledBookingService = scheduledBookingService;
        this.availabilityService = availabilityService;
        this.assignmentService = assignmentService;
        this.cancellationService = cancellationService;
        this.bookingOtpService = bookingOtpService;
        this.sessionService = sessionService;
        this.bookingEventRepository = bookingEventRepository;
        this.bookingRepository = bookingRepository;
        this.bookingServiceItemRepository = bookingServiceItemRepository;
        this.workerRepository = workerRepository;
        this.reviewRepository = reviewRepository;
        this.jwtService = jwtService;
        this.ledgerService = ledgerService;
        this.fraudDetectionService = fraudDetectionService;
    }

    private UUID resolveUserId(String authHeader, String headerUserIdStr, UUID queryUserId) {
        return com.homeease.backend.security.SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserIdStr);
    }

    private com.homeease.backend.guest.GuestBookingLimiter guestLimiter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setGuestBookingLimiter(com.homeease.backend.guest.GuestBookingLimiter guestLimiter) {
        this.guestLimiter = guestLimiter;
    }

    private boolean isGuest() {
        return com.homeease.backend.guest.GuestIdentity.isCurrentCallerGuest();
    }

    private void validateGuestBooking(Object payment, String name, String phone) {
        if (!isGuest()) return;
        if (!"COD".equals(String.valueOf(payment))) {
            throw new IllegalArgumentException("Guest bookings require cash on delivery.");
        }
        if (name == null || name.isBlank() || phone == null ||
                !phone.replaceAll("[\\s-]", "").matches("(?:\\+91|0)?[6-9][0-9]{9}")) {
            throw new IllegalArgumentException("Enter a contact name and valid mobile number for guest booking.");
        }
    }

    /** Guest creation is rate limited; refused outright if the limiter is missing. */
    private void limitGuestBooking(UUID guestId, String contactPhone, String idempotencyKey) {
        if (!isGuest()) return;
        if (guestLimiter == null) {
            throw new com.homeease.backend.guest.GuestLimitException(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "GUEST_UNAVAILABLE",
                    "Guest booking is temporarily unavailable. Please try again shortly.");
        }
        guestLimiter.checkBooking(guestId, contactPhone, idempotencyKey);
    }

    /**
     * Read access to one booking: its customer, its assigned partner or an admin, and (where a partner needs the job
     * details before answering) a partner holding an offer for it. A booking id alone never grants access.
     */
    private Booking requireBookingAccess(UUID bookingId, boolean offeredPartnerToo) {
        VerifiedCaller caller = VerifiedCaller.current();
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));
        if (caller.isAdmin() || isCustomerOf(booking, caller.userId()) || isAssignedPartner(booking, caller.userId())) {
            return booking;
        }
        if (offeredPartnerToo && assignmentService.holdsOfferFor(bookingId, caller.userId())) {
            return booking;
        }
        throw new SecurityException("Booking access denied.");
    }

    private static boolean isCustomerOf(Booking booking, UUID userId) {
        return booking.getUser() != null && userId.equals(booking.getUser().getUserId());
    }

    private static boolean isAssignedPartner(Booking booking, UUID userId) {
        Worker worker = booking.getWorker();
        return worker != null && (userId.equals(worker.getWorkerId())
                || (worker.getUser() != null && userId.equals(worker.getUser().getUserId())));
    }

    // ─────────────────────────────────────────────────────────────────
    // DUAL BOOKING SYSTEM ENDPOINTS
    // ─────────────────────────────────────────────────────────────────

    @PostMapping("/bookings/instant")
    public ResponseEntity<BookingResponse> createInstantBooking(
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody InstantBookingRequest request) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        validateGuestBooking(request.getPaymentMethod(), request.getRecipientName(), request.getRecipientPhone());
        limitGuestBooking(userId, request.getRecipientPhone(), idempotencyKey);
        return ResponseEntity.ok(instantBookingService.createInstantBooking(userId, request, idempotencyKey));
    }

    @PostMapping("/bookings/scheduled")
    public ResponseEntity<BookingResponse> createScheduledBooking(
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody ScheduledBookingRequest request) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        validateGuestBooking(request.getPaymentMethod(), request.getRecipientName(), request.getRecipientPhone());
        limitGuestBooking(userId, request.getRecipientPhone(), idempotencyKey);
        return ResponseEntity.ok(scheduledBookingService.createScheduledBooking(userId, request, idempotencyKey));
    }

    @GetMapping("/bookings/available-dates")
    public ResponseEntity<List<AvailableDateDto>> getAvailableDates(
            @RequestParam(value = "serviceId", required = false) UUID serviceId,
            @RequestParam(value = "subServiceId", required = false) UUID subServiceId,
            @RequestParam(value = "pincode", required = false) String pincode,
            @RequestParam(value = "days", defaultValue = "14") int days,
            @RequestParam(value = "durationMinutes", required = false) Integer durationMinutes,
            @RequestParam(value = "requestedDurationMinutes", required = false) Integer requestedDurationMinutes) {
        String cleanPin = null;
        if (pincode != null && !pincode.isBlank()) {
            cleanPin = com.homeease.backend.service.PincodeUtils.normalize(pincode);
            if (serviceAreaService != null) {
                serviceAreaService.assertServiceable(pincode);
            } else if (cleanPin == null) {
                throw new com.homeease.backend.exception.ServiceabilityException(
                        "A valid 6-digit serviceable PIN code is required.");
            }
        }
        Integer effectiveDuration = requestedDurationMinutes != null ? requestedDurationMinutes : durationMinutes;
        return ResponseEntity.ok(availabilityService.getAvailableDates(serviceId, subServiceId, days, effectiveDuration, cleanPin));
    }

    @GetMapping({"/bookings/available-slots", "/bookings/slots"})
    public ResponseEntity<List<AvailableSlotDto>> getDynamicAvailableSlots(
            @RequestParam(value = "date", required = false) String dateStr,
            @RequestParam(value = "serviceId", required = false) UUID serviceId,
            @RequestParam(value = "subServiceId", required = false) UUID subServiceId,
            @RequestParam(value = "pincode", required = false) String pincode,
            @RequestParam(value = "durationMinutes", required = false) Integer durationMinutes,
            @RequestParam(value = "requestedDurationMinutes", required = false) Integer requestedDurationMinutes) {
        String cleanPin = null;
        if (pincode != null && !pincode.isBlank()) {
            cleanPin = com.homeease.backend.service.PincodeUtils.normalize(pincode);
            if (serviceAreaService != null) {
                serviceAreaService.assertServiceable(pincode);
            } else if (cleanPin == null) {
                throw new com.homeease.backend.exception.ServiceabilityException(
                        "A valid 6-digit serviceable PIN code is required.");
            }
        }
        LocalDate date = (dateStr != null && !dateStr.isBlank())
                ? LocalDate.parse(dateStr.trim())
                : LocalDate.now(WorkerAvailabilityService.IST_ZONE);
        Integer effectiveDuration = requestedDurationMinutes != null ? requestedDurationMinutes : durationMinutes;
        return ResponseEntity.ok(availabilityService.getAvailableTimeSlots(date, serviceId, subServiceId, cleanPin, effectiveDuration));
    }

    @PostMapping("/bookings/validate")
    public ResponseEntity<ValidateBookingResponse> validateBeforeBooking(
            @Valid @RequestBody ValidateBookingRequest request) {
        if (serviceRepository == null || serviceDetailService == null) {
            throw new IllegalStateException("Service validation components unavailable.");
        }
        com.homeease.backend.model.entity.ServiceEntity svc = serviceRepository.findById(request.getServiceId())
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + request.getServiceId()));

        boolean serviceable = true;
        String failureMsg = null;
        String reasonCode = null;
        String cleanPin = com.homeease.backend.service.PincodeUtils.normalize(request.getPincode());
        if (cleanPin == null) {
            serviceable = false;
            reasonCode = "PINCODE_UNSERVICEABLE";
            failureMsg = "A valid 6-digit serviceable PIN code is required.";
        } else if (serviceAreaService != null) {
            try {
                serviceAreaService.assertServiceable(cleanPin);
            } catch (Exception ex) {
                serviceable = false;
                reasonCode = "PINCODE_UNSERVICEABLE";
                failureMsg = ex.getMessage();
            }
        }

        com.homeease.backend.dto.ServiceDetailDto.ServiceQuoteResponse quote = null;
        boolean priceChanged = false;
        if (serviceable) {
            try {
                quote = serviceDetailService.calculateQuote(
                        request.getServiceId(),
                        com.homeease.backend.dto.ServiceDetailDto.ServiceQuoteRequest.builder()
                                .quantity(request.getQuantity())
                                .durationId(request.getDurationId())
                                .requestedDurationMinutes(request.getRequestedDurationMinutes())
                                .packageId(request.getPackageId())
                                .subServiceId(request.getSubServiceId())
                                .addons(request.getAddons())
                                .couponCode(request.getCouponCode())
                                .pincode(cleanPin.length() == 6 ? cleanPin : null)
                                .expectedPricingVersion(request.getExpectedPricingVersion())
                                .quoteConfirmed(request.getQuoteConfirmed())
                                .confirmedQuoteAmount(request.getConfirmedQuoteAmount())
                                .build());
                priceChanged = Boolean.TRUE.equals(quote.getPriceChanged());
            } catch (Exception ex) {
                serviceable = false;
                failureMsg = ex.getMessage();
            }
        }

        int resolvedDur = quote != null && quote.getEstimatedMinutes() != null
                ? quote.getEstimatedMinutes()
                : (request.getRequestedDurationMinutes() != null ? request.getRequestedDurationMinutes()
                        : (svc.getDefaultDurationMinutes() != null ? svc.getDefaultDurationMinutes() : 60));
        int bufferMins = svc.getBufferDurationMinutes() != null ? svc.getBufferDurationMinutes() : 15;

        boolean isScheduled = "SCHEDULED".equalsIgnoreCase(request.getBookingType());
        Boolean slotAvailable = null;
        int availableWorkersCount = 0;
        boolean workerAvailable = true;

        if (serviceable && isScheduled && request.getScheduledDate() != null) {
            boolean hasValidActiveHold = false;
            if (request.getHoldId() != null && request.getLockToken() != null && !request.getLockToken().isBlank()
                    && bookingSlotRepository != null) {
                com.homeease.backend.model.entity.BookingSlot hold = bookingSlotRepository.findById(request.getHoldId()).orElse(null);
                java.time.Instant now = java.time.Instant.now();
                if (hold != null
                        && "RESERVED".equals(hold.getStatus())
                        && hold.getLockToken() != null
                        && java.security.MessageDigest.isEqual(
                                request.getLockToken().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                hold.getLockToken().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        && (hold.getLockedUntil() == null || hold.getLockedUntil().isAfter(now))
                        && (hold.getServiceId() == null || hold.getServiceId().equals(request.getServiceId()))
                        && request.getScheduledDate().equals(hold.getSlotDate())) {
                    String wantedStart = (request.getTimeSlot() != null && !request.getTimeSlot().isBlank())
                            ? request.getTimeSlot().split("[\\-–]")[0].trim()
                            : "";
                    boolean matchesTime = wantedStart.isEmpty()
                            || (hold.getStartTime() != null && hold.getStartTime().toString().startsWith(wantedStart));
                    if (!matchesTime && hold.getStartTime() != null && !wantedStart.isEmpty()) {
                        try {
                            java.util.regex.Matcher m = java.util.regex.Pattern
                                    .compile("(\\d{1,2}):(\\d{2})\\s*(AM|PM)?", java.util.regex.Pattern.CASE_INSENSITIVE)
                                    .matcher(wantedStart);
                            if (m.find()) {
                                int h = Integer.parseInt(m.group(1));
                                int min = Integer.parseInt(m.group(2));
                                String mod = m.group(3);
                                if (mod != null) {
                                    if ("PM".equalsIgnoreCase(mod) && h < 12) h += 12;
                                    if ("AM".equalsIgnoreCase(mod) && h == 12) h = 0;
                                }
                                matchesTime = hold.getStartTime().equals(java.time.LocalTime.of(h, min));
                            }
                        } catch (Exception ignored) {}
                    }
                    boolean pinMatches = hold.getWorker() == null
                            || com.homeease.backend.service.PincodeUtils.matchesWorkingPincode(
                                    hold.getWorker().getWorkingPincodes(), cleanPin);
                    boolean durationCovered = hold.getStartTimestamp() == null || hold.getEndTimestamp() == null
                            || java.time.Duration.between(hold.getStartTimestamp(), hold.getEndTimestamp()).toMinutes() >= resolvedDur;
                    hasValidActiveHold = matchesTime && pinMatches && durationCovered;
                }
            }
            if (hasValidActiveHold) {
                slotAvailable = true;
                availableWorkersCount = 1;
                workerAvailable = true;
            } else {
                List<AvailableSlotDto> slots = availabilityService.getAvailableTimeSlots(
                        request.getScheduledDate(), request.getServiceId(), request.getSubServiceId(),
                        cleanPin, resolvedDur);
                if (request.getTimeSlot() != null && !request.getTimeSlot().isBlank()) {
                    String wantedStart = request.getTimeSlot().split("[\\-–]")[0].trim();
                    AvailableSlotDto matched = slots.stream()
                            .filter(s -> request.getTimeSlot().equalsIgnoreCase(s.getTime())
                                    || wantedStart.equalsIgnoreCase(s.getStartTime())
                                    || (s.getTime() != null && s.getTime().toLowerCase().startsWith(wantedStart.toLowerCase())))
                            .findFirst()
                            .orElse(null);
                    slotAvailable = matched != null && Boolean.TRUE.equals(matched.getAvailable());
                    availableWorkersCount = matched != null && matched.getAvailableWorkersCount() != null
                            ? matched.getAvailableWorkersCount() : 0;
                    workerAvailable = availableWorkersCount > 0;
                    if (!Boolean.TRUE.equals(slotAvailable) && failureMsg == null) {
                        reasonCode = availableWorkersCount == 0 ? "NO_ELIGIBLE_WORKERS_FOR_SLOT" : "SLOT_UNAVAILABLE";
                        failureMsg = matched != null && matched.getReason() != null
                                ? matched.getReason()
                                : "Selected time slot is no longer available for " + resolvedDur + " minutes.";
                    }
                } else {
                    availableWorkersCount = slots.stream()
                            .filter(s -> Boolean.TRUE.equals(s.getAvailable()))
                            .mapToInt(s -> s.getAvailableWorkersCount() != null ? s.getAvailableWorkersCount() : 1)
                            .max()
                            .orElse(0);
                    slotAvailable = availableWorkersCount > 0;
                    workerAvailable = availableWorkersCount > 0;
                    if (!Boolean.TRUE.equals(slotAvailable) && failureMsg == null) {
                        reasonCode = "NO_ELIGIBLE_WORKERS_FOR_SLOT";
                        failureMsg = "No verified partners are available for any slot on the selected date.";
                    }
                }
            }
        } else if (serviceable && !isScheduled && request.getUserLat() != null && request.getUserLng() != null) {
            BookingAssignmentService.InstantAvailabilityResult availability = assignmentService.evaluateInstantAvailability(
                    request.getServiceId(),
                    request.getSubServiceId(),
                    request.getUserLat(),
                    request.getUserLng(),
                    cleanPin.length() == 6 ? cleanPin : null,
                    resolvedDur);
            availableWorkersCount = availability.availableWorkersCount();
            workerAvailable = availability.available();
            if (!workerAvailable && failureMsg == null) {
                reasonCode = availability.reasonCode();
                failureMsg = availability.message();
            }
        }

        boolean valid = serviceable && !priceChanged && workerAvailable && (!isScheduled || Boolean.TRUE.equals(slotAvailable));
        return ResponseEntity.ok(ValidateBookingResponse.builder()
                .valid(valid)
                .reasonCode(valid ? null : reasonCode)
                .message(failureMsg != null ? failureMsg : (priceChanged ? "Service pricing was updated. Review updated price." : "OK"))
                .pricingVersion(svc.getPricingVersion() != null ? svc.getPricingVersion() : 1)
                .priceChanged(priceChanged)
                .serviceable(serviceable)
                .workerAvailable(workerAvailable)
                .availableWorkersCount(availableWorkersCount)
                .slotAvailable(slotAvailable)
                .durationMinutes(resolvedDur)
                .bufferDurationMinutes(bufferMins)
                .quote(quote)
                .build());
    }

    @GetMapping("/bookings/nearby-workers")
    public ResponseEntity<List<NearbyWorkerDto>> getNearbyWorkers(
            @RequestParam("lat") double lat,
            @RequestParam("lng") double lng,
            @RequestParam(value = "serviceId", required = false) UUID serviceId,
            @RequestParam(value = "subServiceId", required = false) UUID subServiceId,
            @RequestParam(value = "radius", required = false) Double radius) {
        return ResponseEntity.ok(assignmentService.findNearbyAvailableWorkers(serviceId, subServiceId, lat, lng, radius));
    }

    @GetMapping("/bookings/{id}/status")
    public ResponseEntity<Map<String, Object>> getBookingStatus(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        requireBookingAccess(bookingId, true);
        BookingResponse resp = bookingStateMachine.getBookingById(bookingId);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("bookingId", resp.getBookingId());
        map.put("status", resp.getStatus());
        map.put("bookingType", resp.getBookingType());
        map.put("workerAssigned", resp.getWorkerId() != null);
        map.put("workerId", resp.getWorkerId());
        map.put("workerName", resp.getWorkerName());
        map.put("workerPhone", resp.getWorkerPhone());
        map.put("workerAvatarUrl", resp.getWorkerAvatarUrl());

        // PIN is strictly confidential: never exposed to worker or third-parties.
        // Only the authenticated customer receives it when status is ARRIVED.
        String pinForCustomer = null;
        try {
            VerifiedCaller caller = VerifiedCaller.current();
            Booking booking = bookingRepository.findById(bookingId).orElse(null);
            if (booking != null && booking.getUser() != null &&
                    (caller.isAdmin() || booking.getUser().getUserId().equals(caller.userId())) &&
                    booking.getStatus() == BookingStage.ARRIVED) {
                pinForCustomer = bookingOtpService.getCustomerPin(booking);
            }
        } catch (Exception ignored) {
            // Unauthenticated or worker -> pin remains null
        }

        map.put("pinCode", pinForCustomer);
        map.put("scheduledAt", resp.getScheduledAt());
        map.put("estimatedArrivalMinutes", resp.getEstimatedArrivalMinutes());
        // Live travel GPS is strictly for INSTANT bookings while travelling.
        // Scheduled bookings never initialize or advertise live tracking.
        boolean trackingActive = isTravelTrackingActive(resp.getBookingType(), resp.getStatus());
        map.put("trackingActive", trackingActive);
        if (resp.getBookingType() == BookingType.SCHEDULED) {
            map.put("trackingDisabledReason", "SCHEDULED_BOOKING");
        }
        return ResponseEntity.ok(map);
    }

    /** Live GPS is strictly a travelling state for non-scheduled (instant) bookings. */
    static boolean isTravelTrackingActive(BookingStage status) {
        return status == BookingStage.ON_THE_WAY;
    }

    static boolean isTravelTrackingActive(BookingType bookingType, BookingStage status) {
        return bookingType != BookingType.SCHEDULED && status == BookingStage.ON_THE_WAY;
    }

    /**
     * Dedicated customer-authorized endpoint to retrieve the 4-digit Service Start PIN.
     * Accessible ONLY by the authenticated customer who placed the booking.
     * Available ONLY after the service partner marks ARRIVED.
     */
    @GetMapping({"/bookings/{id}/service-pin", "/bookings/{id}/pin"})
    public ResponseEntity<Map<String, Object>> getServiceStartPin(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        VerifiedCaller caller = VerifiedCaller.current();

        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        // 1. Verify that the authenticated customer owns the booking
        boolean isOwner = caller.isAdmin() || (booking.getUser() != null && booking.getUser().getUserId().equals(caller.userId()));
        if (!isOwner) {
            throw new SecurityException("Unauthorized: Only the customer who placed this booking can access the Service Start PIN.");
        }

        // 2. Before ARRIVED, do not reveal the PIN
        if (booking.getStatus() != BookingStage.ARRIVED) {
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("bookingId", bookingId.toString());
            resp.put("pinCode", null);
            resp.put("status", booking.getStatus().name());
            resp.put("message", "Service Start PIN is only revealed once your service partner marks ARRIVED at your location.");
            return ResponseEntity.status(400).body(resp);
        }

        // Brute-force lockout: no PIN (and no fresh one) until it ends
        java.util.Optional<java.time.Instant> pinLock = bookingOtpService.lockedUntil(bookingId);
        if (pinLock.isPresent()) {
            long wait = Math.max(1, java.time.Duration.between(java.time.Instant.now(), pinLock.get()).getSeconds());
            throw new com.homeease.backend.exception.TrackingApiException(
                    com.homeease.backend.exception.TrackingApiException.Code.PIN_LOCKED,
                    "Too many wrong PIN attempts. PIN verification is paused; please wait or contact support.", (int) wait);
        }

        String pin = bookingOtpService.getCustomerPin(booking);
        if (pin == null || pin.isBlank()) {
            bookingOtpService.issueOtp(booking);
            pin = bookingOtpService.getCustomerPin(booking);
        }
        if (pin == null || pin.isBlank()) {
            throw new com.homeease.backend.exception.TrackingApiException(
                    com.homeease.backend.exception.TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE,
                    "Service Start PIN is temporarily unavailable while storage recovers. Please retry shortly.",
                    2);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("bookingId", bookingId.toString());
        response.put("pinCode", pin);
        response.put("status", booking.getStatus().name());
        response.put("message", "Share this PIN with your service partner to start the service.");
        return ResponseEntity.ok(response);
    }

    // ─────────────────────────────────────────────────────────────────
    // CUSTOMER UNIFIED ENDPOINTS
    // ─────────────────────────────────────────────────────────────────

    @PostMapping("/bookings")
    public ResponseEntity<BookingResponse> createBooking(
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateBookingRequest request) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);

        validateGuestBooking(request.getPaymentMethod(), request.getRecipientName(), request.getRecipientPhone());
        limitGuestBooking(userId, request.getRecipientPhone(), idempotencyKey);
        if (com.homeease.backend.dto.BookingRequests.isScheduled(request)) {
            return ResponseEntity.ok(scheduledBookingService.createScheduledBooking(userId,
                    com.homeease.backend.dto.BookingRequests.toScheduled(request), idempotencyKey));
        }
        return ResponseEntity.ok(instantBookingService.createInstantBooking(userId,
                com.homeease.backend.dto.BookingRequests.toInstant(request), idempotencyKey));
    }

    @GetMapping("/bookings/my-bookings")
    public ResponseEntity<List<BookingResponse>> getMyBookings(
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        return ResponseEntity.ok(bookingStateMachine.getUserBookings(userId));
    }

    @GetMapping({"/bookings/time-slots", "/booking/slots"})
    public ResponseEntity<List<Map<String, Object>>> getLegacyAvailableTimeSlots(
            @RequestParam(value = "date", required = false) String dateStr) {
        LocalDate date = (dateStr != null && !dateStr.isBlank())
                ? LocalDate.parse(dateStr.trim())
                : LocalDate.now(WorkerAvailabilityService.IST_ZONE);

        List<AvailableSlotDto> dynamicSlots = availabilityService.getAvailableTimeSlots(date, null, null);
        List<Map<String, Object>> resp = dynamicSlots.stream()
                .map(s -> Map.<String, Object>of(
                        "time", s.getTime(),
                        "available", s.getAvailable(),
                        "date", date.toString()
                ))
                .toList();
        return ResponseEntity.ok(resp);
    }

    private LocalTime parseLegacySlotStart(String timeSlot) {
        if (timeSlot == null || timeSlot.isBlank()) return LocalTime.of(9, 0);
        String startPart = timeSlot.contains("-") ? timeSlot.split("-")[0].trim() : timeSlot.trim();
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(\\d{1,2}):(\\d{2})\\s*(AM|PM)?", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(startPart);
        if (matcher.find()) {
            int hrs = Integer.parseInt(matcher.group(1));
            int mins = Integer.parseInt(matcher.group(2));
            String mod = matcher.group(3);
            if (mod != null) {
                if ("PM".equalsIgnoreCase(mod) && hrs < 12) hrs += 12;
                if ("AM".equalsIgnoreCase(mod) && hrs == 12) hrs = 0;
            }
            return LocalTime.of(hrs, mins);
        }
        return LocalTime.of(9, 0);
    }

    @GetMapping("/bookings/{id}")
    public ResponseEntity<BookingResponse> getBookingById(@PathVariable("id") UUID bookingId) {
        requireBookingAccess(bookingId, true);
        return ResponseEntity.ok(bookingStateMachine.getBookingById(bookingId));
    }

    @GetMapping("/bookings/{id}/history")
    public ResponseEntity<com.homeease.backend.dto.BookingEventDto.BookingHistoryPage> getBookingHistory(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        // Admin rights come from the signed token only; a client-supplied role header used to grant them.
        VerifiedCaller caller = VerifiedCaller.current();
        return ResponseEntity.ok(bookingStateMachine.getBookingHistory(
                bookingId, caller.userId(), caller.isAdmin(), page, size));
    }

    @PatchMapping("/bookings/{id}/status")
    public ResponseEntity<BookingResponse> updateBookingStatus(
            @PathVariable("id") UUID bookingId,
            @RequestParam("status") String status,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        UUID userId = resolveUserId(authHeader, headerUserId, null);
        if ("ACCEPTED".equalsIgnoreCase(status) || "CONFIRMED".equalsIgnoreCase(status)) {
            var booking = assignmentService.handleWorkerAcceptance(bookingId, userId);
            return ResponseEntity.ok(bookingStateMachine.mapToBookingResponse(booking));
        } else if ("COMPLETED".equalsIgnoreCase(status)) {
            var booking = bookingRepository.findById(bookingId).orElseThrow();
            sessionService.completeSession(booking, userId);
            return ResponseEntity.ok(bookingStateMachine.getBookingById(bookingId));
        } else if ("CANCELLED".equalsIgnoreCase(status)) {
            return ResponseEntity.ok(cancellationService.cancelBooking(bookingId, userId, "Status updated to CANCELLED"));
        }
        return ResponseEntity.ok(bookingStateMachine.getBookingById(bookingId));
    }

    private boolean isOptimisticLockException(Throwable t) {
        while (t != null) {
            if (t instanceof org.springframework.dao.OptimisticLockingFailureException ||
                t instanceof jakarta.persistence.OptimisticLockException ||
                t instanceof org.hibernate.StaleObjectStateException ||
                (t.getMessage() != null && (t.getMessage().contains("unexpected row count from update") ||
                                            t.getMessage().contains("Row was updated or deleted") ||
                                            t.getMessage().contains("optimistic")))) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    @PostMapping("/bookings/{id}/cancel")
    public ResponseEntity<BookingResponse> cancelBooking(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestParam(value = "reason", required = false) String reason,
            @RequestBody(required = false) CancelBookingRequest body) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        String finalReason = (body != null && body.getReason() != null) ? body.getReason() : reason;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return ResponseEntity.ok(cancellationService.cancelBooking(bookingId, userId, finalReason));
            } catch (Exception e) {
                // If the booking is already cancelled in the database, return idempotent 200 OK
                Booking current = bookingRepository.findById(bookingId).orElse(null);
                if (current != null && current.getStatus() == BookingStage.CANCELLED) {
                    return ResponseEntity.ok(cancellationService.mapToResponse(current));
                }
                if (attempt == 3 || !isOptimisticLockException(e)) {
                    throw e;
                }
                logger.warn("Optimistic lock conflict on cancel for booking {}, retry attempt {}", bookingId, attempt);
                try {
                    Thread.sleep(150L * attempt);
                } catch (InterruptedException ignored) {}
            }
        }
        return ResponseEntity.ok(cancellationService.cancelBooking(bookingId, userId, finalReason));
    }

    // ─────────────────────────────────────────────────────────────────
    // WORKER EXECUTION & LIFECYCLE ENDPOINTS
    // ─────────────────────────────────────────────────────────────────

    @GetMapping({"/workers/me/jobs", "/workers/jobs"})
    public ResponseEntity<List<BookingResponse>> getWorkerJobs(
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        Worker worker = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId))
                .orElse(null);
        if (worker == null) {
            return ResponseEntity.ok(Collections.emptyList());
        }
        List<Booking> bookings = bookingRepository.findByWorker_WorkerId(worker.getWorkerId());
        return ResponseEntity.ok(bookings.stream().map(bookingStateMachine::mapToBookingResponse).toList());
    }

    @GetMapping({"/workers/me/requests", "/workers/bookings/requests", "/workers/requests"})
    public ResponseEntity<List<WorkerBookingRequestResponse>> getWorkerBookingRequests(
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        return ResponseEntity.ok(assignmentService.getPendingRequestsForWorker(userId));
    }

    @PostMapping({"/bookings/{id}/accept", "/workers/bookings/{id}/accept"})
    public ResponseEntity<BookingResponse> acceptBooking(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        var booking = assignmentService.handleWorkerAcceptance(bookingId, userId);
        BookingResponse resp = bookingStateMachine.mapToBookingResponse(booking);
        resp.setPinCode(null); // Never expose customer PIN to worker
        return ResponseEntity.ok(resp);
    }

    @PostMapping({"/bookings/{id}/decline", "/bookings/{id}/reject", "/workers/bookings/{id}/reject"})
    public ResponseEntity<Map<String, String>> rejectBooking(
            @PathVariable("id") UUID bookingId,
            @RequestParam(value = "targetSubServiceId", required = false) UUID targetSubServiceId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        assignmentService.handleWorkerRejection(bookingId, userId, targetSubServiceId);
        return ResponseEntity.ok(Map.of(
                "status", "REJECTED",
                "message", "Booking request rejected."
        ));
    }

    @PostMapping({"/bookings/{id}/on-the-way", "/workers/bookings/{id}/on-the-way", "/workers/bookings/{id}/start-travel"})
    public ResponseEntity<BookingResponse> startTravel(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        VerifiedCaller caller = VerifiedCaller.current();
        UUID userId;
        if (caller.isAdmin()) {
            if (headerUserId != null && !headerUserId.isBlank()) {
                userId = UUID.fromString(headerUserId.trim());
            } else {
                Booking b = bookingRepository.findById(bookingId)
                        .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));
                userId = (b.getWorker() != null && b.getWorker().getUser() != null)
                        ? b.getWorker().getUser().getUserId()
                        : caller.userId();
            }
        } else {
            userId = caller.userId();
        }
        var booking = assignmentService.handleWorkerStartTravel(bookingId, userId);
        BookingResponse resp = bookingStateMachine.mapToBookingResponse(booking);
        resp.setPinCode(null); // Never expose customer PIN to worker
        return ResponseEntity.ok(resp);
    }

    @PostMapping({"/bookings/{id}/arrive", "/workers/bookings/{id}/arrive", "/tracking/{id}/arrived"})
    public ResponseEntity<BookingResponse> arriveAtCustomer(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        VerifiedCaller caller = VerifiedCaller.current();
        UUID userId;
        if (caller.isAdmin()) {
            if (headerUserId != null && !headerUserId.isBlank()) {
                userId = UUID.fromString(headerUserId.trim());
            } else {
                Booking b = bookingRepository.findById(bookingId)
                        .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));
                userId = (b.getWorker() != null && b.getWorker().getUser() != null)
                        ? b.getWorker().getUser().getUserId()
                        : caller.userId();
            }
        } else {
            userId = caller.userId();
        }
        if (arrivalProximityGuard != null) {
            Booking current = bookingRepository.findById(bookingId)
                    .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));
            boolean assigned = caller.isAdmin() || (current.getWorker() != null && (userId.equals(current.getWorker().getWorkerId())
                    || (current.getWorker().getUser() != null && userId.equals(current.getWorker().getUser().getUserId()))));
            if (!assigned) {
                throw new SecurityException("Unauthorized: Only the assigned worker can confirm arrival.");
            }
            // The partner must really be at the address (fresh GPS fix within the manual radius)
            if (!caller.isAdmin()) {
                arrivalProximityGuard.checkManualArrival(current);
            }
        }
        var booking = assignmentService.handleWorkerArrival(bookingId, userId);
        BookingResponse resp = bookingStateMachine.mapToBookingResponse(booking);
        resp.setPinCode(null); // Never expose customer PIN to worker
        return ResponseEntity.ok(resp);
    }

    @PostMapping({"/bookings/{id}/verify-otp", "/bookings/{id}/verify-pin", "/workers/bookings/{id}/verify-pin", "/tracking/{id}/verify-pin"})
    public ResponseEntity<Map<String, Object>> verifyOtpAndStartService(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestBody(required = false) Map<String, Object> body) {
        VerifiedCaller caller = VerifiedCaller.current();
        UUID userId;
        if (caller.isAdmin()) {
            if (headerUserId != null && !headerUserId.isBlank()) {
                userId = UUID.fromString(headerUserId.trim());
            } else {
                Booking b = bookingRepository.findById(bookingId)
                        .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));
                userId = (b.getWorker() != null && b.getWorker().getUser() != null)
                        ? b.getWorker().getUser().getUserId()
                        : caller.userId();
            }
        } else {
            userId = caller.userId();
        }

        String otp = null;
        if (body != null) {
            if (body.containsKey("otp")) otp = String.valueOf(body.get("otp"));
            else if (body.containsKey("otpCode")) otp = String.valueOf(body.get("otpCode"));
            else if (body.containsKey("pinCode")) otp = String.valueOf(body.get("pinCode"));
            else if (body.containsKey("pin")) otp = String.valueOf(body.get("pin"));
        }

        if (otp == null || otp.isBlank()) {
            throw new IllegalArgumentException("4-digit OTP is required in request body.");
        }

        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        // 1. Verify OTP
        try {
            bookingOtpService.verifyOtp(booking, userId, otp.trim());
        } catch (IllegalStateException e) {
            java.util.Optional<java.time.Instant> pinLock = bookingOtpService.lockedUntil(bookingId);
            if (pinLock.isPresent()) {
                long wait = Math.max(1, java.time.Duration.between(java.time.Instant.now(), pinLock.get()).getSeconds());
                throw new com.homeease.backend.exception.TrackingApiException(
                        com.homeease.backend.exception.TrackingApiException.Code.PIN_LOCKED, e.getMessage(), (int) wait);
            }
            throw e;
        }

        // 2. Start Service Session
        Worker worker = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId))
                .orElseThrow(() -> new ResourceNotFoundException("Worker not found for user: " + userId));

        var session = sessionService.startSession(booking, worker);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "SUCCESS");
        response.put("message", "OTP verified. Service session started.");
        response.put("bookingId", bookingId.toString());
        response.put("sessionId", session.getSessionId().toString());
        response.put("bookingStatus", BookingStage.IN_PROGRESS.name());
        response.put("startedAt", session.getStartedAt().toString());
        return ResponseEntity.ok(response);
    }

    @GetMapping("/bookings/{id}/session")
    public ResponseEntity<Map<String, Object>> getServiceSession(@PathVariable("id") UUID bookingId) {
        requireBookingAccess(bookingId, false);
        return ResponseEntity.ok(sessionService.getSessionInfo(bookingId));
    }

    @PostMapping({"/bookings/{id}/complete", "/workers/bookings/{id}/complete"})
    public ResponseEntity<Map<String, Object>> completeJob(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        var session = sessionService.completeSession(booking, userId);

        // Phase 5: Automated Double-Entry Ledger Settlement (Rule #2)
        if (booking.getWorker() != null) {
            java.math.BigDecimal totalPrice = session.getFinalPrice() != null
                    ? session.getFinalPrice()
                    : (booking.getTotalAmount() != null ? booking.getTotalAmount() : java.math.BigDecimal.valueOf(499.0));
            java.math.BigDecimal workerShare = booking.getWorkerPayoutSnapshot() != null
                    ? booking.getWorkerPayoutSnapshot()
                    : totalPrice.multiply(java.math.BigDecimal.valueOf(0.80)).setScale(2, java.math.RoundingMode.HALF_UP);
            if (workerShare.compareTo(totalPrice) > 0) {
                workerShare = totalPrice;
            }
            java.math.BigDecimal platformFee = totalPrice.subtract(workerShare).max(java.math.BigDecimal.ZERO);
            String settlementKey = "settle-booking-" + booking.getBookingId();
            try {
                ledgerService.recordJobSettlement(booking, totalPrice, workerShare, platformFee, settlementKey);
            } catch (Exception e) {
                logger.warn("Automated ledger settlement for booking {} handled: {}", bookingId, e.getMessage());
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "SUCCESS");
        response.put("message", "Service completed successfully.");
        response.put("bookingId", bookingId.toString());
        response.put("sessionId", session.getSessionId().toString());
        response.put("bookingStatus", BookingStage.COMPLETED.name());
        response.put("completedAt", session.getCompletedAt().toString());
        response.put("durationMinutes", session.getDurationMinutes());
        response.put("finalPrice", session.getFinalPrice());
        return ResponseEntity.ok(response);
    }

    @PostMapping({"/bookings/{id}/retry-dispatch", "/bookings/{id}/retry-matching"})
    public ResponseEntity<Map<String, String>> retryDispatch(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        // Only the customer who owns the booking (or an admin) may re-dispatch it.
        VerifiedCaller caller = VerifiedCaller.current();
        if (!caller.isAdmin() && (booking.getUser() == null || !caller.userId().equals(booking.getUser().getUserId()))) {
            throw new SecurityException("Unauthorized: Only the booking's customer can retry partner matching.");
        }

        // Scheduled bookings are confirmed directly against scheduled worker availability — never re-dispatch via instant matching.
        if (booking.getBookingType() == com.homeease.backend.model.enums.BookingType.SCHEDULED) {
            Map<String, String> resp = new LinkedHashMap<>();
            resp.put("status", "SKIPPED");
            resp.put("bookingId", bookingId.toString());
            resp.put("message", "Instant dispatch retry is disabled for scheduled bookings.");
            return ResponseEntity.ok(resp);
        }

        // Only retry if in a retryable state
        if (booking.getStatus() != BookingStage.WORKER_NOT_FOUND &&
            booking.getStatus() != BookingStage.SEARCHING &&
            booking.getStatus() != BookingStage.REQUESTED &&
            booking.getStatus() != BookingStage.PENDING) {
            Map<String, String> resp = new LinkedHashMap<>();
            resp.put("status", "SKIPPED");
            resp.put("bookingId", bookingId.toString());
            resp.put("message", "Booking is not in a retryable state: " + booking.getStatus());
            return ResponseEntity.ok(resp);
        }
        // Reset to REQUESTED and re-dispatch
        booking.setStatus(BookingStage.REQUESTED);
        bookingRepository.save(booking);

        UUID targetSubServiceId = null;
        List<com.homeease.backend.model.entity.BookingServiceItem> items =
                bookingServiceItemRepository.findByBooking_BookingId(bookingId);
        if (!items.isEmpty() && items.get(0).getSubService() != null) {
            targetSubServiceId = items.get(0).getSubService().getSubServiceId();
        }
        // The reset to REQUESTED above is already committed; dispatch loads and locks the booking in its own transaction.
        assignmentService.dispatchInstantBookingById(bookingId, targetSubServiceId);

        // Report what dispatch actually did rather than always claiming partners were alerted.
        boolean nobodyFound = bookingRepository.findById(bookingId)
                .map(b -> b.getStatus() == BookingStage.WORKER_NOT_FOUND)
                .orElse(false);

        Map<String, String> resp = new LinkedHashMap<>();
        resp.put("status", nobodyFound ? "NO_PARTNER_AVAILABLE" : "CANDIDATES_ALERTED");
        resp.put("bookingId", bookingId.toString());
        resp.put("message", nobodyFound
                ? "No partner is available near this address right now. Please try again shortly."
                : "Retry dispatch initiated for booking " + bookingId);
        return ResponseEntity.ok(resp);
    }

    @GetMapping("/bookings/{id}/events")
    public ResponseEntity<List<BookingEvent>> getBookingEvents(@PathVariable("id") UUID bookingId) {
        requireBookingAccess(bookingId, false);
        return ResponseEntity.ok(bookingEventRepository.findByBooking_BookingIdOrderByCreatedAtAsc(bookingId));
    }

    @PostMapping({"/workers/bookings/{id}/add-sub-service", "/bookings/{id}/line-items"})
    public ResponseEntity<BookingResponse> addExtraSubService(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @Valid @RequestBody AddExtraSubServiceRequest request) {
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        return ResponseEntity.ok(bookingStateMachine.addExtraSubService(bookingId, userId, request));
    }

    @GetMapping({"/bookings/{id}/extensions", "/workers/bookings/{id}/extensions"})
    public ResponseEntity<List<BookingExtensionResponse>> getBookingExtensions(@PathVariable("id") UUID bookingId) {
        requireBookingAccess(bookingId, false);
        if (extensionService == null) {
            return ResponseEntity.ok(Collections.emptyList());
        }
        return ResponseEntity.ok(extensionService.getExtensionsForBooking(bookingId));
    }

    @PostMapping({"/bookings/{id}/extensions", "/workers/bookings/{id}/extensions"})
    public ResponseEntity<BookingExtensionResponse> requestBookingExtension(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @Valid @RequestBody RequestExtensionRequest request) {
        if (extensionService == null) {
            throw new IllegalStateException("Extension service unavailable.");
        }
        UUID userId = resolveUserId(authHeader, headerUserId, queryUserId);
        return ResponseEntity.ok(extensionService.requestExtension(bookingId, userId, request));
    }

    @PostMapping("/bookings/{id}/extensions/{extensionId}/approve")
    public ResponseEntity<BookingExtensionResponse> approveBookingExtension(
            @PathVariable("id") UUID bookingId,
            @PathVariable("extensionId") UUID extensionId) {
        if (extensionService == null) {
            throw new IllegalStateException("Extension service unavailable.");
        }
        VerifiedCaller caller = VerifiedCaller.current();
        return ResponseEntity.ok(extensionService.respondToExtension(
                bookingId, extensionId, caller.userId(), caller.isAdmin(), true, null));
    }

    @PostMapping("/bookings/{id}/extensions/{extensionId}/reject")
    public ResponseEntity<BookingExtensionResponse> rejectBookingExtension(
            @PathVariable("id") UUID bookingId,
            @PathVariable("extensionId") UUID extensionId,
            @RequestBody(required = false) RespondExtensionRequest request) {
        if (extensionService == null) {
            throw new IllegalStateException("Extension service unavailable.");
        }
        VerifiedCaller caller = VerifiedCaller.current();
        return ResponseEntity.ok(extensionService.respondToExtension(
                bookingId, extensionId, caller.userId(), caller.isAdmin(), false,
                request != null ? request.getReason() : null));
    }

    @PostMapping("/bookings/{id}/rating")
    public ResponseEntity<Map<String, Object>> rateBooking(
            @PathVariable("id") UUID bookingId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @Valid @RequestBody RatingRequest request) {
        VerifiedCaller caller = VerifiedCaller.current();
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));
        if (!caller.isAdmin() && !isCustomerOf(booking, caller.userId())) {
            throw new SecurityException("Only the booking's customer can rate it.");
        }

        com.homeease.backend.model.entity.User user = booking.getUser();
        Worker worker = booking.getWorker();

        com.homeease.backend.model.entity.Review review = reviewRepository.findByBooking_BookingId(bookingId)
                .orElse(com.homeease.backend.model.entity.Review.builder()
                        .booking(booking)
                        .user(user)
                        .worker(worker)
                        .build());

        review.setRating(request.getRating());
        if (request.getComment() != null) {
            review.setComment(request.getComment());
        }
        reviewRepository.save(review);

        bookingEventRepository.save(com.homeease.backend.model.entity.BookingEvent.builder().booking(booking).eventType(com.homeease.backend.model.enums.BookingEventType.CUSTOMER_RATED).payload(String.format("{\"rating\":%d}", request.getRating())).deliveryStatus(com.homeease.backend.model.enums.EventDeliveryStatus.PENDING).build());


        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", "SUCCESS");
        resp.put("message", "Rating submitted successfully.");
        resp.put("bookingId", bookingId.toString());
        resp.put("rating", request.getRating());
        return ResponseEntity.ok(resp);
    }
}
