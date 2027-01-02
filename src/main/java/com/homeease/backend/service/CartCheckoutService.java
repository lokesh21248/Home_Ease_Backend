package com.homeease.backend.service;

import com.homeease.backend.dto.BookingDto.BookingResponse;
import com.homeease.backend.dto.CartDto.CheckoutFromCartRequest;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Transactional
public class CartCheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CartCheckoutService.class);
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");
    private static final Pattern TIME_PATTERN = Pattern.compile("(\\d{1,2}):(\\d{2})\\s*(AM|PM)?", Pattern.CASE_INSENSITIVE);

    private final BookingCartRepository cartRepository;
    private final BookingCartItemRepository cartItemRepository;
    private final BookingRepository bookingRepository;
    private final BookingServiceItemRepository bookingServiceItemRepository;
    private final BookingPricingDetailRepository pricingDetailRepository;
    private final BookingStatusHistoryRepository statusHistoryRepository;
    private final UserRepository userRepository;
    private final SubServiceRepository subServiceRepository;
    private final CouponRepository couponRepository;
    private final ServiceAreaService serviceAreaService;
    private final BookingAssignmentService assignmentService;
    private final BookingDomainEventService domainEventService;
    private final PricingEngineService pricingEngineService;
    private final GeometryFactory geometryFactory = new GeometryFactory();

    public CartCheckoutService(
            BookingCartRepository cartRepository,
            BookingCartItemRepository cartItemRepository,
            BookingRepository bookingRepository,
            BookingServiceItemRepository bookingServiceItemRepository,
            BookingPricingDetailRepository pricingDetailRepository,
            BookingStatusHistoryRepository statusHistoryRepository,
            UserRepository userRepository,
            SubServiceRepository subServiceRepository,
            CouponRepository couponRepository,
            ServiceAreaService serviceAreaService,
            BookingAssignmentService assignmentService,
            BookingDomainEventService domainEventService,
            PricingEngineService pricingEngineService) {
        this.cartRepository = cartRepository;
        this.cartItemRepository = cartItemRepository;
        this.bookingRepository = bookingRepository;
        this.bookingServiceItemRepository = bookingServiceItemRepository;
        this.pricingDetailRepository = pricingDetailRepository;
        this.statusHistoryRepository = statusHistoryRepository;
        this.userRepository = userRepository;
        this.subServiceRepository = subServiceRepository;
        this.couponRepository = couponRepository;
        this.serviceAreaService = serviceAreaService;
        this.assignmentService = assignmentService;
        this.domainEventService = domainEventService;
        this.pricingEngineService = pricingEngineService;
    }

    /** Used to resolve canonical service -> default sub-service safely in Spring and tests. */
    @Autowired(required = false)
    private ServiceDefaultResolutionService resolutionService;

    /** Used to open the checkout transaction explicitly. Optional so unit tests that build the service by hand still work. */
    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private ServiceAvailablePincodeRepository availablePincodeRepository;

    @Autowired(required = false)
    private WorkerAvailabilityService workerAvailabilityService;

    @Autowired(required = false)
    private WorkerRepository workerRepository;

    @Autowired(required = false)
    private BookingSlotRepository bookingSlotRepository;

    @Autowired(required = false)
    private BookingNotificationService bookingNotificationService;

    private ServiceDefaultResolutionService resolution() {
        if (resolutionService == null) {
            resolutionService = new ServiceDefaultResolutionService(null, subServiceRepository);
        }
        return resolutionService;
    }

    private java.math.BigDecimal resolveAuthoritativeCartItemUnitPrice(BookingCartItem item, Integer requestedDurationMinutes) {
        ServiceEntity svc = item.getService();
        if (item.getServicePackage() != null) {
            ServicePackage pkg = item.getServicePackage();
            if (Boolean.FALSE.equals(pkg.getIsActive())) {
                throw new BadRequestException("Selected package '" + pkg.getName() + "' is no longer active.");
            }
            if (pkg.getPrice() != null) {
                return pkg.getPrice().setScale(2, java.math.RoundingMode.HALF_UP);
            }
        }
        if (item.getDuration() != null) {
            ServiceDuration dur = item.getDuration();
            if (Boolean.FALSE.equals(dur.getIsActive())) {
                throw new BadRequestException("Selected duration option '" + dur.getLabel() + "' is no longer active.");
            }
            if (dur.getPrice() != null) {
                return dur.getPrice().setScale(2, java.math.RoundingMode.HALF_UP);
            }
        }
        if (item.getSubService() != null) {
            SubService sub = item.getSubService();
            if (Boolean.FALSE.equals(sub.getIsActive())) {
                throw new BadRequestException("Selected service option '" + sub.getName() + "' is no longer active.");
            }
            if (sub.getBasePrice() != null && sub.getBasePrice().compareTo(java.math.BigDecimal.ZERO) > 0) {
                return sub.getBasePrice().setScale(2, java.math.RoundingMode.HALF_UP);
            }
        }

        java.math.BigDecimal base = svc != null ? resolution().resolveEffectiveBasePrice(svc) : java.math.BigDecimal.ZERO;
        if (base.compareTo(java.math.BigDecimal.ZERO) <= 0 && item.getUnitPrice() != null) {
            base = item.getUnitPrice();
        }
        if (svc != null && requestedDurationMinutes != null && requestedDurationMinutes > 0) {
            int minDur = svc.getMinDurationMinutes() != null && svc.getMinDurationMinutes() > 0
                    ? svc.getMinDurationMinutes() : resolution().resolveEffectiveMinutes(svc);
            int maxDur = (svc.getMaxDurationMinutes() != null && svc.getMaxDurationMinutes() >= minDur)
                    ? svc.getMaxDurationMinutes()
                    : Math.max(minDur, 240);
            if (requestedDurationMinutes < minDur || requestedDurationMinutes > maxDur) {
                throw new BadRequestException("Requested duration (" + requestedDurationMinutes
                        + " mins) must be between " + minDur + " and " + maxDur + " minutes.");
            }
            if (requestedDurationMinutes > minDur) {
                int extraMins = requestedDurationMinutes - minDur;
                java.math.BigDecimal intervalPrice = svc.getAdditionalIntervalPrice() != null
                        ? svc.getAdditionalIntervalPrice()
                        : java.math.BigDecimal.ZERO;
                int intervalMins = (svc.getAdditionalIntervalMinutes() != null && svc.getAdditionalIntervalMinutes() > 0)
                        ? svc.getAdditionalIntervalMinutes()
                        : 30;
                if (intervalPrice.compareTo(java.math.BigDecimal.ZERO) > 0) {
                    int intervals = (extraMins + intervalMins - 1) / intervalMins;
                    base = base.add(intervalPrice.multiply(java.math.BigDecimal.valueOf(intervals)));
                } else if (svc.getPricingType() == PricingModel.HOURLY && minDur > 0) {
                    base = base.add(base.multiply(java.math.BigDecimal.valueOf(extraMins))
                            .divide(java.math.BigDecimal.valueOf(minDur), 2, java.math.RoundingMode.HALF_UP));
                }
            }
        }
        return base.setScale(2, java.math.RoundingMode.HALF_UP);
    }

    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    /** What the checkout transaction produced. */
    private record CheckoutResult(BookingResponse response, UUID bookingId, UUID dispatchSubServiceId, boolean dispatchNeeded) { }

    /**
     * Checkout from Cart to create an atomic Booking.
     *
     * <p>Same three steps as {@link InstantBookingService#createInstantBooking}: the booking is committed first, worker
     * dispatch then runs in its own transaction against the committed booking, and the response is built from the
     * committed state. {@code SUPPORTS} stops the class-level {@code @Transactional} from wrapping all three steps in a
     * single transaction (which is what made the dispatch invisible to the booking it needed).
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public BookingResponse checkout(UUID userId, CheckoutFromCartRequest req) {
        com.homeease.backend.payment.PaymentReleaseGuard.requireCod(req.getPaymentMethod());
        CheckoutResult result = inTransaction(false, () -> persistCheckout(userId, req));
        if (!result.dispatchNeeded()) {
            return result.response();
        }

        if (AfterCommit.inTransaction()) {
            AfterCommit.run("cart checkout dispatch " + result.bookingId(),
                    () -> dispatch(result.bookingId(), result.dispatchSubServiceId()));
            return result.response();
        }

        dispatch(result.bookingId(), result.dispatchSubServiceId());
        return currentState(result.bookingId(), result.response());
    }

    private void dispatch(UUID bookingId, UUID subServiceId) {
        try {
            assignmentService.dispatchInstantBookingById(bookingId, subServiceId);
        } catch (Exception e) {
            log.error("Booking {} was saved but dispatching it failed; it stays REQUESTED and will be dispatched "
                    + "again by the recovery job: {}", bookingId, e.getMessage(), e);
        }
    }

    private BookingResponse currentState(UUID bookingId, BookingResponse fallback) {
        try {
            BookingResponse fresh = inTransaction(true,
                    () -> bookingRepository.findById(bookingId).map(this::mapToBookingResponse).orElse(null));
            return fresh != null ? fresh : fallback;
        } catch (Exception e) {
            log.warn("Could not re-read booking {} after dispatch, returning the creation snapshot: {}", bookingId, e.getMessage());
            return fallback;
        }
    }

    private <T> T inTransaction(boolean readOnly, Supplier<T> work) {
        if (transactionManager == null) {
            return work.get();
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(readOnly);
        return template.execute(status -> work.get());
    }

    /** Runs inside the checkout transaction. Must not dispatch or notify anyone. */
    private CheckoutResult persistCheckout(UUID userId, CheckoutFromCartRequest req) {
        log.info("Processing checkout for user: {}, bookingType: {}", userId, req.getBookingType());

        // 1. Idempotency Guard
        if (req.getIdempotencyKey() != null && !req.getIdempotencyKey().isBlank()) {
            Optional<Booking> existing = bookingRepository.findByIdempotencyKey(req.getIdempotencyKey().trim());
            if (existing.isPresent()) {
                IdempotentReplay.requireSameCustomer(existing.get(), userId);
                log.info("Returning existing booking for idempotencyKey: {}", req.getIdempotencyKey());
                return new CheckoutResult(mapToBookingResponse(existing.get()), existing.get().getBookingId(), null, false);
            }
        }

        // 2. Validate Serviceability
        serviceAreaService.assertServiceable(req.getPincode());

        // 3. User verification
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found: " + userId));

        // 4. Cart verification
        BookingCart cart = cartRepository.findByUser_UserId(userId)
                .orElseThrow(() -> new BadRequestException("Cart is empty. Please add services before checkout."));

        List<BookingCartItem> items = cartItemRepository.findByCart_CartId(cart.getCartId());
        if (items.isEmpty()) {
            throw new BadRequestException("Cart is empty. Please add services before checkout.");
        }

        // 5. Authoritative Service, Pincode, BookingType, Pricing Version, Quote & Live Unit-Price Resolution
        BookingType bType;
        try {
            bType = BookingType.valueOf(req.getBookingType().toUpperCase());
        } catch (Exception e) {
            bType = BookingType.INSTANT;
        }

        ServiceEntity primaryService = items.get(0).getService();
        String cleanPin = req.getPincode() != null ? req.getPincode().replaceAll("\\D", "") : "";
        boolean hasStartingFromItem = false;
        java.math.BigDecimal minimumSubtotalBeforeQuote = java.math.BigDecimal.ZERO;

        for (BookingCartItem item : items) {
            ServiceEntity itemSvc = item.getService();
            if (itemSvc == null || !Boolean.TRUE.equals(itemSvc.getIsActive())
                    || itemSvc.getStatus() == ServiceStatus.DRAFT
                    || itemSvc.getStatus() == ServiceStatus.ARCHIVED) {
                throw new BadRequestException("One or more services in your cart are currently unavailable.");
            }
            resolution().assertSupportsBookingType(itemSvc, bType);

            if (availablePincodeRepository != null && Boolean.FALSE.equals(itemSvc.getAllPincodesEnabled())) {
                if (cleanPin.length() != 6 || !availablePincodeRepository.existsByService_ServiceIdAndPincodeAndIsActiveTrue(
                        itemSvc.getServiceId(), cleanPin)) {
                    throw new com.homeease.backend.exception.ServiceabilityException(
                            "Service '" + itemSvc.getName() + "' is not available in pincode " + cleanPin + ".");
                }
            }

            // Recompute authoritative server unit price from live database entities (never trust stale cart snapshot)
            java.math.BigDecimal authoritativeUnit = resolveAuthoritativeCartItemUnitPrice(item, items.size() == 1 ? req.getRequestedDurationMinutes() : null);
            item.setUnitPrice(authoritativeUnit);

            int qty = (item.getQuantity() != null && item.getQuantity() > 0) ? item.getQuantity() : 1;
            minimumSubtotalBeforeQuote = minimumSubtotalBeforeQuote.add(
                    authoritativeUnit.multiply(java.math.BigDecimal.valueOf(qty)).setScale(2, java.math.RoundingMode.HALF_UP));

            boolean itemRequiresQuote = Boolean.TRUE.equals(itemSvc.getRequireConfirmedQuote())
                    || itemSvc.getPricingType() == PricingModel.STARTING_FROM;
            if (itemRequiresQuote) {
                hasStartingFromItem = true;
                if (!Boolean.TRUE.equals(req.getQuoteConfirmed())) {
                    throw new BadRequestException(
                            "Confirmed final quote is required for Starting From service '" + itemSvc.getName() + "' before placing booking.");
                }
            }

            Integer expectedItemVer = (req.getServicePricingVersions() != null && itemSvc.getServiceId() != null)
                    ? req.getServicePricingVersions().get(itemSvc.getServiceId())
                    : null;
            int itemCurVer = itemSvc.getPricingVersion() != null ? itemSvc.getPricingVersion() : 1;
            if (expectedItemVer != null && !expectedItemVer.equals(itemCurVer)) {
                PricingEngineService.PriceBreakdown latestPreview = pricingEngineService.calculateCartPricing(items, req.getCouponCode());
                throw new com.homeease.backend.exception.StalePricingVersionException(
                        itemSvc.getServiceId(),
                        itemSvc.getName(),
                        expectedItemVer,
                        itemCurVer,
                        authoritativeUnit,
                        latestPreview.getFinalPayableAmount());
            }
        }

        if (hasStartingFromItem) {
            if (req.getConfirmedQuoteAmount() != null) {
                if (req.getConfirmedQuoteAmount().compareTo(minimumSubtotalBeforeQuote) < 0) {
                    throw new BadRequestException("Confirmed quote amount (₹" + req.getConfirmedQuoteAmount()
                            + ") cannot be below the starting subtotal (₹" + minimumSubtotalBeforeQuote + ").");
                }
                if (items.size() == 1) {
                    int singleQty = (items.get(0).getQuantity() != null && items.get(0).getQuantity() > 0) ? items.get(0).getQuantity() : 1;
                    items.get(0).setUnitPrice(
                            req.getConfirmedQuoteAmount().divide(java.math.BigDecimal.valueOf(singleQty), 2, java.math.RoundingMode.HALF_UP));
                } else if (req.getConfirmedQuoteAmount().compareTo(minimumSubtotalBeforeQuote) > 0) {
                    java.math.BigDecimal delta = req.getConfirmedQuoteAmount().subtract(minimumSubtotalBeforeQuote);
                    for (BookingCartItem item : items) {
                        ServiceEntity s = item.getService();
                        if (s != null && (Boolean.TRUE.equals(s.getRequireConfirmedQuote()) || s.getPricingType() == PricingModel.STARTING_FROM)) {
                            int q = (item.getQuantity() != null && item.getQuantity() > 0) ? item.getQuantity() : 1;
                            item.setUnitPrice(item.getUnitPrice().add(delta.divide(java.math.BigDecimal.valueOf(q), 2, java.math.RoundingMode.HALF_UP)));
                            break;
                        }
                    }
                }
            } else {
                throw new BadRequestException("Confirmed quote amount is required when confirming a Starting From service.");
            }
        }

        int currentPricingVersion = primaryService.getPricingVersion() != null ? primaryService.getPricingVersion() : 1;
        PricingEngineService.PriceBreakdown pricing = pricingEngineService.calculateCartPricing(items, req.getCouponCode());
        if (req.getExpectedPricingVersion() != null && !req.getExpectedPricingVersion().equals(currentPricingVersion)) {
            throw new com.homeease.backend.exception.StalePricingVersionException(
                    primaryService.getServiceId(),
                    primaryService.getName(),
                    req.getExpectedPricingVersion(),
                    currentPricingVersion,
                    primaryService.getBasePrice(),
                    pricing.getFinalPayableAmount());
        }
        UUID firstSubServiceId = null;

        // 7. Calculate Duration & Scheduling
        int totalMinutes = 0;
        for (BookingCartItem item : items) {
            int qty = item.getQuantity() != null ? item.getQuantity() : 1;
            if (item.getDuration() != null && item.getDuration().getMinutes() != null) {
                totalMinutes += item.getDuration().getMinutes() * qty;
            } else if (item.getServicePackage() != null && item.getServicePackage().getDurationMins() != null) {
                totalMinutes += item.getServicePackage().getDurationMins() * qty;
            } else if (item.getSubService() != null && item.getSubService().getEstimatedMins() != null) {
                totalMinutes += item.getSubService().getEstimatedMins() * qty;
            } else if (items.size() == 1 && req.getRequestedDurationMinutes() != null && req.getRequestedDurationMinutes() > 0) {
                totalMinutes += req.getRequestedDurationMinutes() * qty;
            } else {
                totalMinutes += resolution().resolveEffectiveMinutes(item.getService()) * qty;
            }
        }
        totalMinutes = Math.max(1, totalMinutes);

        Instant scheduledAt;
        Instant scheduledEndAt;

        if (bType == BookingType.INSTANT) {
            scheduledAt = Instant.now();
            scheduledEndAt = scheduledAt.plus(totalMinutes, ChronoUnit.MINUTES);
        } else {
            scheduledAt = parseScheduledTime(req.getScheduledDate(), req.getTimeSlot());
            scheduledEndAt = scheduledAt.plus(totalMinutes, ChronoUnit.MINUTES);
        }

        Point userLocation = geometryFactory.createPoint(new Coordinate(req.getUserLng(), req.getUserLat()));
        String pinCode = String.format("%04d", new SecureRandom().nextInt(10000));

        // 8. Build & Save Booking (authoritative per-service payout snapshots)
        java.math.BigDecimal subtotal = pricing.getSubtotal() != null ? pricing.getSubtotal() : java.math.BigDecimal.ZERO;
        java.math.BigDecimal workerPayoutSnapshot = java.math.BigDecimal.ZERO;
        for (BookingCartItem item : items) {
            int qty = item.getQuantity() != null ? item.getQuantity() : 1;
            java.math.BigDecimal unitPrice = item.getUnitPrice() != null ? item.getUnitPrice() : java.math.BigDecimal.ZERO;
            java.math.BigDecimal lineTotal = unitPrice.multiply(java.math.BigDecimal.valueOf(qty))
                    .setScale(2, java.math.RoundingMode.HALF_UP);
            ServiceEntity itemSvc = item.getService();
            java.math.BigDecimal itemPayout;
            if (itemSvc != null && itemSvc.getWorkerPayout() != null
                    && itemSvc.getWorkerPayout().compareTo(java.math.BigDecimal.ZERO) >= 0) {
                java.math.BigDecimal svcBase = itemSvc.getBasePrice() != null && itemSvc.getBasePrice().compareTo(java.math.BigDecimal.ZERO) > 0
                        ? itemSvc.getBasePrice()
                        : itemSvc.getStartingPrice();
                if (svcBase != null && svcBase.compareTo(java.math.BigDecimal.ZERO) > 0 && lineTotal.compareTo(svcBase) != 0) {
                    itemPayout = itemSvc.getWorkerPayout()
                            .multiply(lineTotal)
                            .divide(svcBase, 2, java.math.RoundingMode.HALF_UP);
                } else {
                    itemPayout = itemSvc.getWorkerPayout()
                            .multiply(java.math.BigDecimal.valueOf(qty))
                            .setScale(2, java.math.RoundingMode.HALF_UP);
                }
            } else {
                itemPayout = lineTotal.multiply(new java.math.BigDecimal("0.80")).setScale(2, java.math.RoundingMode.HALF_UP);
            }
            if (itemPayout.compareTo(lineTotal) > 0) {
                itemPayout = lineTotal;
            }
            workerPayoutSnapshot = workerPayoutSnapshot.add(itemPayout);
        }
        workerPayoutSnapshot = workerPayoutSnapshot.setScale(2, java.math.RoundingMode.HALF_UP);
        if (workerPayoutSnapshot.compareTo(subtotal) > 0) {
            workerPayoutSnapshot = subtotal;
        }
        java.math.BigDecimal commissionSnapshot = subtotal.subtract(workerPayoutSnapshot).max(java.math.BigDecimal.ZERO)
                .setScale(2, java.math.RoundingMode.HALF_UP);

        int primaryBufferMins = (primaryService.getBufferDurationMinutes() != null && primaryService.getBufferDurationMinutes() >= 0)
                ? primaryService.getBufferDurationMinutes() : 15;

        Worker assignedScheduledWorker = null;
        BookingStage initialStage = BookingStage.REQUESTED;
        if (bType == BookingType.SCHEDULED && workerAvailabilityService != null && workerRepository != null) {
            LocalDate schedDate = scheduledAt.atZone(IST_ZONE).toLocalDate();
            LocalTime schedStart = scheduledAt.atZone(IST_ZONE).toLocalTime();
            LocalTime schedEnd = scheduledEndAt.atZone(IST_ZONE).toLocalTime();
            if (!schedEnd.isAfter(schedStart)) {
                throw new BadRequestException("Selected scheduled slot and total duration must fit within the same day.");
            }
            CalendarDateOverride override = workerAvailabilityService.getEffectiveDateOverride(primaryService.getServiceId(), schedDate);
            if (override != null && Boolean.TRUE.equals(override.getIsClosed())) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT, "No bookings are accepted on the selected date.");
            }
            BusinessWorkingHours hours = workerAvailabilityService.getEffectiveWorkingHours(primaryService.getServiceId(), schedDate.getDayOfWeek().getValue());
            if (hours != null && !Boolean.TRUE.equals(hours.getIsOpen())) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT, "Service is closed on the selected day.");
            }
            workerRepository.lockWorkerAcceptance("scheduled_assignment");
            List<Worker> eligible = workerAvailabilityService.findEligibleWorkersForScheduledSlot(
                    primaryService.getServiceId(), null, req.getPincode());
            Instant now = Instant.now();
            for (Worker candidate : eligible) {
                if (candidate == null || candidate.getWorkerId() == null) continue;
                if (!Boolean.TRUE.equals(candidate.getIsVerified())) continue;
                if (candidate.getBlockedUntil() != null && candidate.getBlockedUntil().isAfter(now)) continue;
                if (workerAvailabilityService.isWorkerAvailableForWindow(
                        candidate.getWorkerId(), scheduledAt, scheduledEndAt, primaryBufferMins, null)) {
                    assignedScheduledWorker = candidate;
                    break;
                }
            }
            if (assignedScheduledWorker == null) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT,
                        "No eligible partner is available in PIN code " + req.getPincode() + " for the selected date and time slot.");
            }
            initialStage = BookingStage.CONFIRMED;
        }

        Booking booking = Booking.builder()
                .user(user)
                .worker(assignedScheduledWorker)
                .workerAssignedAt(assignedScheduledWorker != null ? Instant.now() : null)
                .service(primaryService)
                .coupon(pricing.getAppliedCoupon())
                .bookingType(bType)
                .status(initialStage)
                .pinCode(pinCode)
                .scheduledAt(scheduledAt)
                .scheduledEndAt(scheduledEndAt)
                .expectedCompletionAt(scheduledEndAt)
                .userLat(req.getUserLat())
                .userLng(req.getUserLng())
                .userLocation(userLocation)
                .baseAmount(pricing.getSubtotal())
                .extraAmount(pricing.getAdditionalCharges())
                .discountAmount(pricing.getDiscountAmount())
                .totalAmount(pricing.getFinalPayableAmount())
                .paymentStatus(TransactionState.PENDING)
                .paymentMethod(req.getPaymentMethod())
                .idempotencyKey(req.getIdempotencyKey())
                .isForFriend(Boolean.TRUE.equals(req.getIsForFriend()))
                .recipientName(req.getRecipientName())
                .recipientPhone(req.getRecipientPhone())
                .recipientAddress(req.getAddress())
                .servicePincode(req.getPincode())
                .serviceNameSnapshot(primaryService.getName())
                .pricingVersion(currentPricingVersion)
                .pricingTypeSnapshot(primaryService.getPricingType() != null ? primaryService.getPricingType().name() : "FIXED")
                .durationMinutes(totalMinutes)
                .confirmedDurationMinutes(totalMinutes)
                .extendedDurationMinutes(0)
                .workerBufferMinutesSnapshot(primaryBufferMins)
                .taxAmount(pricing.getTaxAmount())
                .workerPayoutSnapshot(workerPayoutSnapshot)
                .platformCommissionSnapshot(commissionSnapshot)
                .confirmedQuoteAmount(req.getConfirmedQuoteAmount())
                .quoteConfirmedAt(req.getConfirmedQuoteAmount() != null ? Instant.now() : null)
                .build();

        booking = bookingRepository.save(booking);

        if (bType == BookingType.SCHEDULED && assignedScheduledWorker != null && bookingSlotRepository != null) {
            LocalDate schedDate = scheduledAt.atZone(IST_ZONE).toLocalDate();
            LocalTime schedStart = scheduledAt.atZone(IST_ZONE).toLocalTime();
            LocalTime schedEnd = scheduledEndAt.atZone(IST_ZONE).toLocalTime();
            BookingSlot confirmedSlot = bookingSlotRepository.save(BookingSlot.builder()
                    .worker(assignedScheduledWorker)
                    .booking(booking)
                    .holderUserId(userId)
                    .serviceId(primaryService.getServiceId())
                    .slotDate(schedDate)
                    .startTime(schedStart)
                    .endTime(schedEnd)
                    .startTimestamp(scheduledAt)
                    .endTimestamp(scheduledEndAt)
                    .status("CONFIRMED")
                    .build());
            booking.setSlotId(confirmedSlot.getSlotId());
            booking = bookingRepository.save(booking);
            if (workerAvailabilityService != null) {
                workerAvailabilityService.scheduleCalendarCacheInvalidation();
            }
        }

        // 9. Save Line Items & Resolve Canonical SubServices Deterministically
        for (BookingCartItem item : items) {
            SubService sub = item.getSubService() != null
                    ? item.getSubService()
                    : resolution().resolveDefaultSubService(item.getService());

            if (firstSubServiceId == null && sub != null) {
                firstSubServiceId = sub.getSubServiceId();
            }

            if (sub != null) {
                BookingServiceItem bsi = BookingServiceItem.builder()
                        .booking(booking)
                        .service(item.getService())
                        .subService(sub)
                        .quantity(item.getQuantity())
                        .unitPrice(item.getUnitPrice())
                        .isAdditional(false)
                        .build();
                bookingServiceItemRepository.save(bsi);
            }
        }

        // 10. Save Booking Pricing Detail Snapshot
        BookingPricingDetail pricingDetail = BookingPricingDetail.builder()
                .booking(booking)
                .baseServicePrice(pricing.getSubtotal())
                .additionalCharges(pricing.getAdditionalCharges())
                .taxAmount(pricing.getTaxAmount())
                .discountAmount(pricing.getDiscountAmount())
                .couponCode(pricing.getCouponCode())
                .finalPayableAmount(pricing.getFinalPayableAmount())
                .priceBreakdownJson(pricing.getBreakdownJson())
                .pricingVersion(currentPricingVersion)
                .gstPercentage(primaryService.getGstPercentage() != null ? primaryService.getGstPercentage() : java.math.BigDecimal.ZERO)
                .workerPayoutAmount(workerPayoutSnapshot)
                .platformCommissionAmount(commissionSnapshot)
                .durationMinutes(totalMinutes)
                .build();
        pricingDetailRepository.save(pricingDetail);

        // 11. Save Initial Status History
        BookingStatusHistory history = BookingStatusHistory.builder()
                .booking(booking)
                .fromStatus(null)
                .toStatus(initialStage.name())
                .changedBy("CUSTOMER")
                .reason("Booking placed successfully from cart checkout.")
                .build();
        statusHistoryRepository.save(history);

        // 12. If coupon applied, increment usage
        if (pricing.getAppliedCoupon() != null) {
            Coupon c = pricing.getAppliedCoupon();
            c.setTimesUsed(c.getTimesUsed() != null ? c.getTimesUsed() + 1 : 1);
            couponRepository.save(c);
        }

        // 13. Record Domain Event
        domainEventService.recordEvent(
                booking,
                BookingEventType.BOOKING_CREATED,
                null,
                initialStage,
                BookingActorType.CUSTOMER,
                userId,
                req.getIdempotencyKey(),
                null,
                null
        );

        // 13b. Notify customer + assigned worker strictly after all booking rows are saved & tx commits
        if (bType == BookingType.SCHEDULED && assignedScheduledWorker != null && bookingNotificationService != null) {
            bookingNotificationService.notifyBookingConfirmed(booking);
        }

        // 14. Clear the user's cart (worker matching runs after this transaction commits, see checkout())
        cartItemRepository.deleteByCart_CartId(cart.getCartId());

        boolean dispatchNeeded = bType == BookingType.INSTANT && firstSubServiceId != null;
        return new CheckoutResult(mapToBookingResponse(booking), booking.getBookingId(), firstSubServiceId, dispatchNeeded);
    }

    private Instant parseScheduledTime(LocalDate date, String slot) {
        if (date == null) {
            throw new BadRequestException("Scheduled date is required for a scheduled booking.");
        }
        if (slot == null || slot.isBlank()) {
            throw new BadRequestException("A valid scheduled time slot is required.");
        }
        String startPart = slot.contains("–")
                ? slot.split("–")[0].trim()
                : (slot.contains("-") ? slot.split("-")[0].trim() : slot.trim());
        Matcher m = TIME_PATTERN.matcher(startPart);
        if (!m.find()) {
            throw new BadRequestException("Invalid scheduled time slot format: " + slot);
        }
        int hour = Integer.parseInt(m.group(1));
        int min = Integer.parseInt(m.group(2));
        String ampm = m.group(3);
        if (ampm != null) {
            if ("PM".equalsIgnoreCase(ampm) && hour < 12) hour += 12;
            if ("AM".equalsIgnoreCase(ampm) && hour == 12) hour = 0;
        }
        if (hour < 0 || hour > 23 || min < 0 || min > 59) {
            throw new BadRequestException("Invalid scheduled time slot hours/minutes: " + slot);
        }
        LocalTime startTime = LocalTime.of(hour, min);
        ZonedDateTime zdt = ZonedDateTime.of(date, startTime, IST_ZONE);
        return zdt.toInstant();
    }

    private BookingResponse mapToBookingResponse(Booking b) {
        return BookingResponse.builder()
                .bookingId(b.getBookingId())
                .userId(b.getUser() != null ? b.getUser().getUserId() : null)
                .userName(b.contactName())
                .userPhone(b.contactPhone())
                .workerId(b.getWorker() != null ? b.getWorker().getWorkerId() : null)
                .workerName(b.getWorker() != null && b.getWorker().getUser() != null ? b.getWorker().getUser().getFullName() : null)
                .workerPhone(b.getWorker() != null && b.getWorker().getUser() != null ? b.getWorker().getUser().getPhoneNumber() : null)
                .workerAvatarUrl(b.getWorker() != null ? b.getWorker().getAvatarUrl() : null)
                .serviceId(b.getService() != null ? b.getService().getServiceId() : null)
                .serviceName(b.getServiceNameSnapshot() != null ? b.getServiceNameSnapshot() : (b.getService() != null ? b.getService().getName() : null))
                .serviceNameSnapshot(b.getServiceNameSnapshot())
                .pricingVersion(b.getPricingVersion())
                .pricingType(b.getPricingTypeSnapshot())
                .durationMinutes(b.getDurationMinutes())
                .confirmedDurationMinutes(b.getConfirmedDurationMinutes() != null ? b.getConfirmedDurationMinutes() : b.getDurationMinutes())
                .extendedDurationMinutes(b.getExtendedDurationMinutes() != null ? b.getExtendedDurationMinutes() : 0)
                .workerBufferMinutes(b.getWorkerBufferMinutesSnapshot() != null ? b.getWorkerBufferMinutesSnapshot() : 15)
                .expectedCompletionAt(b.getExpectedCompletionAt() != null ? b.getExpectedCompletionAt() : b.getScheduledEndAt())
                .allowAdditionalTime(b.getService() == null || b.getService().getAllowAdditionalTime() == null || Boolean.TRUE.equals(b.getService().getAllowAdditionalTime()))
                .maxExtensionMinutes(b.getService() != null && b.getService().getMaxExtensionMinutes() != null ? b.getService().getMaxExtensionMinutes() : 120)
                .taxAmount(b.getTaxAmount())
                .workerPayout(b.getWorkerPayoutSnapshot())
                .platformCommission(b.getPlatformCommissionSnapshot())
                .bookingType(b.getBookingType())
                .status(b.getStatus())
                .pinCode(b.getPinCode())
                .scheduledAt(b.getScheduledAt())
                .scheduledEndAt(b.getScheduledEndAt())
                .startedAt(b.getStartedAt())
                .completedAt(b.getCompletedAt())
                .workerAssignedAt(b.getWorkerAssignedAt())
                .estimatedArrivalMinutes(b.getEstimatedArrivalMinutes())
                .userLat(b.getUserLat())
                .userLng(b.getUserLng())
                .baseAmount(b.getBaseAmount())
                .extraAmount(b.getExtraAmount())
                .discountAmount(b.getDiscountAmount())
                .totalAmount(b.getTotalAmount())
                .paymentStatus(b.getPaymentStatus())
                .paymentMethod(b.getPaymentMethod())
                .isForFriend(b.getIsForFriend())
                .recipientName(b.getRecipientName())
                .recipientPhone(b.getRecipientPhone())
                .recipientAddress(b.getRecipientAddress())
                .servicePincode(b.getServicePincode())
                .createdAt(b.getCreatedAt())
                .build();
    }
}

