package com.homeease.backend.service;

import com.homeease.backend.dto.BookingDto.*;
import com.homeease.backend.dto.BookingEventDto;
import com.homeease.backend.dto.CatalogDto;
import com.homeease.backend.exception.DuplicateBookingException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import com.homeease.backend.service.ServiceAreaService;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.PrecisionModel;
import com.homeease.backend.exception.InvalidPinException;
import com.homeease.backend.exception.ResourceNotFoundException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class BookingStateMachine {

    private final BookingRepository bookingRepository;
    private final UserRepository userRepository;
    private final ServiceRepository serviceRepository;
    private final SubServiceRepository subServiceRepository;
    private final ServiceAddonRepository addonRepository;
    private final BookingServiceItemRepository bookingServiceItemRepository;
    private final BookingAddonItemRepository bookingAddonItemRepository;
    private final CouponRepository couponRepository;
    private final ReviewRepository reviewRepository;
    private final DispatchEngine dispatchEngine;
    private final BillingEngine billingEngine;
    private final CatalogService catalogService;
    private final FcmNotificationService fcmNotificationService;
    private final org.springframework.data.redis.core.RedisTemplate<String, String> redisTemplate;
    private final org.springframework.messaging.simp.SimpMessagingTemplate messagingTemplate;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final ServiceAreaService serviceAreaService;
    private final BookingDomainEventService domainEventService;
    private final BookingEventHistoryRepository historyRepository;
    private final TrackingService trackingService;

    private final GeometryFactory geometryFactory = new GeometryFactory(new PrecisionModel(), 4326);

    @Autowired
    public BookingStateMachine(BookingRepository bookingRepository,
                               UserRepository userRepository,
                               ServiceRepository serviceRepository,
                               SubServiceRepository subServiceRepository,
                               ServiceAddonRepository addonRepository,
                               BookingServiceItemRepository bookingServiceItemRepository,
                               BookingAddonItemRepository bookingAddonItemRepository,
                               CouponRepository couponRepository,
                               ReviewRepository reviewRepository,
                               DispatchEngine dispatchEngine,
                               BillingEngine billingEngine,
                               CatalogService catalogService,
                               FcmNotificationService fcmNotificationService,
                               org.springframework.data.redis.core.RedisTemplate<String, String> redisTemplate,
                               org.springframework.messaging.simp.SimpMessagingTemplate messagingTemplate,
                               com.fasterxml.jackson.databind.ObjectMapper objectMapper,
                               ServiceAreaService serviceAreaService,
                               BookingDomainEventService domainEventService,
                               BookingEventHistoryRepository historyRepository,
                               @Autowired(required = false) TrackingService trackingService) {
        this.bookingRepository = bookingRepository;
        this.userRepository = userRepository;
        this.serviceRepository = serviceRepository;
        this.subServiceRepository = subServiceRepository;
        this.addonRepository = addonRepository;
        this.bookingServiceItemRepository = bookingServiceItemRepository;
        this.bookingAddonItemRepository = bookingAddonItemRepository;
        this.couponRepository = couponRepository;
        this.reviewRepository = reviewRepository;
        this.dispatchEngine = dispatchEngine;
        this.billingEngine = billingEngine;
        this.catalogService = catalogService;
        this.fcmNotificationService = fcmNotificationService;
        this.redisTemplate = redisTemplate;
        this.messagingTemplate = messagingTemplate;
        this.objectMapper = objectMapper;
        this.serviceAreaService = serviceAreaService;
        this.domainEventService = domainEventService;
        this.historyRepository = historyRepository;
        this.trackingService = trackingService;
    }

    @Autowired(required = false)
    private ServiceDurationRepository durationRepository;

    @Autowired(required = false)
    private ServicePackageRepository packageRepository;

    @Autowired(required = false)
    private ServiceDefaultResolutionService resolutionService;

    @Autowired(required = false)
    private BookingDurationExtensionRepository extensionRepository;

    private ServiceDefaultResolutionService resolution() {
        if (resolutionService == null) {
            resolutionService = new ServiceDefaultResolutionService(
                    serviceRepository, subServiceRepository, durationRepository, packageRepository, addonRepository, couponRepository);
        }
        return resolutionService;
    }

    public BookingStateMachine(BookingRepository bookingRepository,
                               UserRepository userRepository,
                               ServiceRepository serviceRepository,
                               SubServiceRepository subServiceRepository,
                               ServiceAddonRepository addonRepository,
                               BookingServiceItemRepository bookingServiceItemRepository,
                               BookingAddonItemRepository bookingAddonItemRepository,
                               CouponRepository couponRepository,
                               ReviewRepository reviewRepository,
                               DispatchEngine dispatchEngine,
                               BillingEngine billingEngine,
                               CatalogService catalogService,
                               FcmNotificationService fcmNotificationService,
                               org.springframework.data.redis.core.RedisTemplate<String, String> redisTemplate,
                               org.springframework.messaging.simp.SimpMessagingTemplate messagingTemplate,
                               com.fasterxml.jackson.databind.ObjectMapper objectMapper,
                               ServiceAreaService serviceAreaService,
                               BookingDomainEventService domainEventService,
                               BookingEventHistoryRepository historyRepository) {
        this(bookingRepository, userRepository, serviceRepository, subServiceRepository,
             addonRepository, bookingServiceItemRepository, bookingAddonItemRepository,
             couponRepository, reviewRepository, dispatchEngine, billingEngine,
             catalogService, fcmNotificationService, redisTemplate, messagingTemplate,
             objectMapper, serviceAreaService, domainEventService, historyRepository, null);
    }

    @Transactional
    public BookingResponse createBooking(UUID userId, String idempotencyKey, CreateBookingRequest request) {
        // P0-2: Idempotency guard — return the existing booking if this key was already processed.
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            bookingRepository.findByIdempotencyKey(idempotencyKey.trim())
                    .ifPresent(existing -> {
                        throw new DuplicateBookingException(existing.getBookingId());
                    });
        }

        // P0-4: Business rule — scheduled bookings must be scheduled at least 30 minutes from now.
        BookingType effectiveBookingType = request.getBookingType() != null ? request.getBookingType() : BookingType.INSTANT;
        if (effectiveBookingType == BookingType.SCHEDULED) {
            Instant minimumScheduledAt = Instant.now().plus(30, ChronoUnit.MINUTES);
            if (request.getScheduledAt() == null || request.getScheduledAt().isBefore(minimumScheduledAt)) {
                throw new IllegalArgumentException(
                        "Bookings must be scheduled at least 30 minutes from now.");
            }
        } else {
            if (request.getScheduledAt() == null) {
                request.setScheduledAt(Instant.now());
            }
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("User not found"));

        // Friend-booking validation — enforced server-side on every request.
        // Cannot be bypassed by modifying the client payload because the
        // DB query inside assertServiceable() always re-runs in this transaction.
        if (Boolean.TRUE.equals(request.getIsForFriend())) {
            if (request.getRecipientName() == null || request.getRecipientName().isBlank()) {
                throw new IllegalArgumentException(
                        "Recipient name is required when booking for a friend.");
            }
            if (request.getRecipientPhone() == null || request.getRecipientPhone().isBlank()) {
                throw new IllegalArgumentException(
                        "Recipient phone number is required when booking for a friend.");
            }
        }

        // Serviceability gate — revalidated server-side on every booking attempt.
        // An area deactivated between the customer's address check and this call
        // is caught here. Throws ServiceabilityException (HTTP 422) on failure.
        serviceAreaService.assertServiceable(request.getPincode());

        ServiceEntity service = serviceRepository.findById(request.getServiceId())
                .orElseThrow(() -> new RuntimeException("Service vertical not found"));

        Point userLocation = geometryFactory.createPoint(new Coordinate(request.getUserLng(), request.getUserLat()));

        ServiceDefaultResolutionService.ResolvedBookingPricing pricing = resolution().resolveLineItemsAndPrice(
                service,
                effectiveBookingType,
                request.getSubServices(),
                request.getQuantity(),
                request.getDurationId(),
                request.getPackageId(),
                request.getAddons(),
                request.getCouponCode());
        UUID firstSubServiceId = pricing.firstSubServiceId();
        BigDecimal baseAmount = pricing.baseAmount();
        BigDecimal discountAmount = pricing.discountAmount();
        BigDecimal totalAmount = pricing.totalAmount();
        Coupon coupon = pricing.appliedCoupon();

        Booking booking = Booking.builder()
                .user(user)
                .service(service)
                .coupon(coupon)
                .bookingType(effectiveBookingType)
                .status(BookingStage.SEARCHING)
                .pinCode("0000") // Will be updated on worker acceptance
                .scheduledAt(request.getScheduledAt())
                .userLat(request.getUserLat())
                .userLng(request.getUserLng())
                .userLocation(userLocation)
                .baseAmount(baseAmount)
                .extraAmount(BigDecimal.ZERO)
                .discountAmount(discountAmount)
                .totalAmount(totalAmount)
                .paymentStatus(TransactionState.PENDING)
                .paymentMethod(request.getPaymentMethod())
                // V8 — friend / recipient fields
                .isForFriend(Boolean.TRUE.equals(request.getIsForFriend()))
                .recipientName(request.getRecipientName())
                .recipientPhone(request.getRecipientPhone())
                .recipientAddress(request.getRecipientAddress())
                .servicePincode(request.getPincode())
                .build();

        booking = bookingRepository.save(booking);

        // P0-2: Persist idempotency key after a successful insert so future retries return early.
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            booking.setIdempotencyKey(idempotencyKey.trim());
            booking = bookingRepository.save(booking);
        }

        // Save booking line items
        for (var item : pricing.items()) {
            BookingServiceItem lineItem = BookingServiceItem.builder()
                    .booking(booking)
                    .service(service)
                    .subService(item.subService())
                    .quantity(item.quantity())
                    .unitPrice(item.unitPrice())
                    .isAdditional(false)
                    .build();
            bookingServiceItemRepository.save(lineItem);
        }

        for (var add : pricing.addons()) {
            BookingAddonItem addonLineItem = BookingAddonItem.builder()
                    .booking(booking)
                    .addon(add.addon())
                    .quantity(add.quantity())
                    .unitPrice(add.unitPrice())
                    .build();
            bookingAddonItemRepository.save(addonLineItem);
        }

        // Trigger spatial candidate dispatch engine
        dispatchEngine.triggerSpatialDispatch(booking, firstSubServiceId);

        // Record authoritative domain event & outbox
        domainEventService.recordEvent(
                booking,
                BookingEventType.BOOKING_CREATED,
                null,
                BookingStage.SEARCHING,
                BookingActorType.CUSTOMER,
                userId,
                idempotencyKey,
                null,
                null
        );

        return mapToBookingResponse(booking);
    }

    @Transactional
    public BookingResponse verifyPinAndStartJob(UUID bookingId, UUID workerUserId, String submittedPin) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found with ID: " + bookingId));

        // P0-3: Verify that the caller is the worker actually assigned to this booking.
        boolean isAssignedWorker = booking.getWorker() != null && (
                (booking.getWorker().getUser() != null && booking.getWorker().getUser().getUserId().equals(workerUserId)) ||
                booking.getWorker().getWorkerId().equals(workerUserId)
        );
        if (!isAssignedWorker) {
            throw new SecurityException(
                    "Worker " + workerUserId + " is not authorised to verify the PIN for booking " + bookingId);
        }

        if (booking.getPinCode() == null || !booking.getPinCode().trim().equals(submittedPin != null ? submittedPin.trim() : "")) {
            throw new InvalidPinException("Invalid 4-digit verification PIN entered by worker.");
        }

        booking.setStatus(BookingStage.IN_PROGRESS);
        booking.setStartedAt(Instant.now());
        bookingRepository.save(booking);

        // Record authoritative domain event & outbox
        domainEventService.recordEvent(
                booking,
                BookingEventType.JOB_STARTED,
                BookingStage.ACCEPTED,
                BookingStage.IN_PROGRESS,
                BookingActorType.WORKER,
                workerUserId
        );

        fcmNotificationService.sendPushNotification(
                booking.getUser().getUserId(),
                "Service Started!",
                "Worker " + booking.getWorker().getUser().getFullName() + " verified the PIN and started your service."
        );

        // Update tracking assignment in Redis to IN_PROGRESS (INSTANT bookings only)
        if (booking.getBookingType() != com.homeease.backend.model.enums.BookingType.SCHEDULED) {
            try {
                String assignmentKey = "tracking:assignment:" + bookingId;
                String existingJson = redisTemplate.opsForValue().get(assignmentKey);
                java.util.Map<String, Object> map = new java.util.HashMap<>();
                if (existingJson != null && !existingJson.isBlank()) {
                    map = objectMapper.readValue(existingJson, new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Object>>() {});
                }
                map.put("bookingId", bookingId.toString());
                map.put("status", "IN_PROGRESS");
                map.put("trackingActive", false);
                map.put("startedAt", Instant.now().toString());
                redisTemplate.opsForValue().set(assignmentKey, objectMapper.writeValueAsString(map), java.time.Duration.ofHours(24));

                java.util.Map<String, Object> event = new java.util.HashMap<>();
                event.put("bookingId", bookingId.toString());
                event.put("status", "IN_PROGRESS");
                event.put("trackingActive", false);
                event.put("message", "Worker verified PIN and started service.");
                messagingTemplate.convertAndSend("/topic/track/" + bookingId, event);
                messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, event);
            } catch (Exception ignored) {}

            if (trackingService != null) {
                try {
                    trackingService.stopTracking(bookingId, "IN_PROGRESS");
                } catch (Exception ignored) {}
            }
        }

        return mapToBookingResponse(booking);
    }

    @Transactional
    public BookingResponse addExtraSubService(UUID bookingId, UUID workerUserId, AddExtraSubServiceRequest request) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new RuntimeException("Booking not found"));

        // Auth: only the assigned worker may add extra line items
        boolean isAssignedWorker = booking.getWorker() != null && (
                (booking.getWorker().getUser() != null && booking.getWorker().getUser().getUserId().equals(workerUserId)) ||
                booking.getWorker().getWorkerId().equals(workerUserId)
        );
        if (!isAssignedWorker) {
            throw new SecurityException(
                    "Worker " + workerUserId + " is not authorised to add line items to booking " + bookingId);
        }

        if (booking.getStatus() != BookingStage.IN_PROGRESS) {
            throw new RuntimeException("Extra line items can only be added while job is IN_PROGRESS");
        }

        SubService subService = subServiceRepository.findById(request.getSubServiceId())
                .orElseThrow(() -> new RuntimeException("Sub-service not found"));

        BigDecimal itemCost = subService.getBasePrice().multiply(BigDecimal.valueOf(request.getQuantity()));

        BookingServiceItem extraItem = BookingServiceItem.builder()
                .booking(booking)
                .subService(subService)
                .quantity(request.getQuantity())
                .unitPrice(subService.getBasePrice())
                .isAdditional(true)
                .build();
        bookingServiceItemRepository.save(extraItem);

        booking.setExtraAmount(booking.getExtraAmount().add(itemCost));
        booking.setTotalAmount(booking.getBaseAmount().add(booking.getExtraAmount()).subtract(booking.getDiscountAmount()));
        bookingRepository.save(booking);

        // Record authoritative domain event & outbox
        domainEventService.recordEvent(
                booking,
                BookingEventType.EXTRA_SERVICE_ADDED,
                BookingStage.IN_PROGRESS,
                BookingStage.IN_PROGRESS,
                BookingActorType.WORKER,
                workerUserId,
                null,
                request.getSubServiceId(),
                request.getQuantity()
        );

        return mapToBookingResponse(booking);
    }

    @Transactional
    public BookingResponse completeJob(UUID bookingId, UUID workerUserId) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new RuntimeException("Booking not found"));

        // Auth: only the assigned worker may mark the job complete
        boolean isAssignedWorker = booking.getWorker() != null && (
                (booking.getWorker().getUser() != null && booking.getWorker().getUser().getUserId().equals(workerUserId)) ||
                booking.getWorker().getWorkerId().equals(workerUserId)
        );
        if (!isAssignedWorker) {
            throw new SecurityException(
                    "Worker " + workerUserId + " is not authorised to complete booking " + bookingId);
        }

        booking.setStatus(BookingStage.COMPLETED);
        booking.setCompletedAt(Instant.now());
        booking.setPaymentStatus(TransactionState.SUCCESS);
        bookingRepository.save(booking);

        // Record authoritative domain events
        domainEventService.recordEvent(
                booking,
                BookingEventType.JOB_COMPLETED,
                BookingStage.IN_PROGRESS,
                BookingStage.COMPLETED,
                BookingActorType.WORKER,
                workerUserId
        );
        domainEventService.recordEvent(
                booking,
                BookingEventType.PAYMENT_STATUS_CHANGED,
                BookingStage.COMPLETED,
                BookingStage.COMPLETED,
                BookingActorType.WORKER,
                workerUserId
        );

        // Execute billing & platform 2% commission settlement
        billingEngine.calculateAndPersistSettlement(booking);

        fcmNotificationService.sendPushNotification(
                booking.getUser().getUserId(),
                "Job Completed!",
                "Your service is completed. Total Amount: ₹" + booking.getTotalAmount() + ". Please rate your experience!"
        );

        // Stop live tracking: evict coordinates from Redis and broadcast completion event (INSTANT only)
        if (booking.getBookingType() != com.homeease.backend.model.enums.BookingType.SCHEDULED) {
            try {
                redisTemplate.delete("tracking:booking:" + bookingId);

                String assignmentKey = "tracking:assignment:" + bookingId;
                java.util.Map<String, Object> map = new java.util.HashMap<>();
                map.put("bookingId", bookingId.toString());
                map.put("status", "COMPLETED");
                map.put("trackingActive", false);
                map.put("completedAt", Instant.now().toString());
                redisTemplate.opsForValue().set(assignmentKey, objectMapper.writeValueAsString(map), java.time.Duration.ofHours(1));

                java.util.Map<String, Object> event = new java.util.HashMap<>();
                event.put("bookingId", bookingId.toString());
                event.put("status", "COMPLETED");
                event.put("trackingActive", false);
                event.put("message", "Job completed. Live tracking has ended.");
                messagingTemplate.convertAndSend("/topic/track/" + bookingId, event);
                messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, event);
            } catch (Exception ignored) {}

            if (trackingService != null) {
                try {
                    trackingService.stopTracking(bookingId, "COMPLETED");
                } catch (Exception ignored) {}
            }
        }

        return mapToBookingResponse(booking);
    }

    @Transactional
    public BookingResponse cancelBooking(UUID bookingId, UUID userId, String reason) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found with ID: " + bookingId));

        // Auth: only the booking's customer or the assigned worker may cancel
        boolean isOwner   = booking.getUser().getUserId().equals(userId);
        boolean isWorker  = booking.getWorker() != null && (
                (booking.getWorker().getUser() != null && booking.getWorker().getUser().getUserId().equals(userId)) ||
                booking.getWorker().getWorkerId().equals(userId)
        );
        if (!isOwner && !isWorker) {
            throw new SecurityException(
                    "User " + userId + " is not authorised to cancel booking " + bookingId);
        }

        if (booking.getStatus() == BookingStage.COMPLETED) {
            throw new RuntimeException("Completed booking cannot be cancelled");
        }

        BookingStage prevStage = booking.getStatus();
        booking.setStatus(BookingStage.CANCELLED);
        bookingRepository.save(booking);

        // Record authoritative domain event & outbox
        BookingActorType actorType = isOwner ? BookingActorType.CUSTOMER : BookingActorType.WORKER;
        domainEventService.recordEvent(
                booking,
                BookingEventType.BOOKING_CANCELLED,
                prevStage,
                BookingStage.CANCELLED,
                actorType,
                userId
        );

        // Stop live tracking (INSTANT only) and notify assigned worker/customer on cancellation
        boolean isScheduled = booking.getBookingType() == com.homeease.backend.model.enums.BookingType.SCHEDULED;
        try {
            java.util.Map<String, Object> event = new java.util.HashMap<>();
            event.put("bookingId", bookingId.toString());
            event.put("status", "CANCELLED");
            event.put("type", "BOOKING_CANCELLED");
            event.put("trackingActive", false);
            event.put("reason", reason != null ? reason : "Cancelled by user");
            event.put("message", isScheduled
                    ? "Scheduled booking has been cancelled."
                    : "Booking has been cancelled. Live tracking ended.");

            if (!isScheduled) {
                redisTemplate.delete("tracking:booking:" + bookingId);

                String assignmentKey = "tracking:assignment:" + bookingId;
                java.util.Map<String, Object> map = new java.util.HashMap<>();
                map.put("bookingId", bookingId.toString());
                map.put("status", "CANCELLED");
                map.put("trackingActive", false);
                map.put("reason", reason != null ? reason : "Cancelled by user");
                map.put("cancelledAt", Instant.now().toString());
                redisTemplate.opsForValue().set(assignmentKey, objectMapper.writeValueAsString(map), java.time.Duration.ofHours(1));

                messagingTemplate.convertAndSend("/topic/track/" + bookingId, event);
                messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, event);
            }

            // EDGE-02: Cancellation alert directly to assigned worker
            if (booking.getWorker() != null) {
                UUID wId = booking.getWorker().getWorkerId();
                messagingTemplate.convertAndSend("/topic/workers/" + wId + "/bookings", event);
                messagingTemplate.convertAndSend("/topic/worker/" + wId + "/stream", event);

                if (booking.getWorker().getUser() != null) {
                    try {
                        fcmNotificationService.sendPushNotification(
                                booking.getWorker().getUser().getUserId(),
                                "Booking Cancelled",
                                isScheduled
                                        ? "Scheduled booking " + bookingId + " has been cancelled."
                                        : "Booking " + bookingId + " has been cancelled. Please stop travel."
                        );
                    } catch (Exception ignored) {}
                }
            }

            // Also notify customer if worker was the one who cancelled
            if (!isOwner && booking.getUser() != null) {
                try {
                    fcmNotificationService.sendPushNotification(
                            booking.getUser().getUserId(),
                            "Booking Cancelled",
                            "Your booking was cancelled by the service partner: " + (reason != null ? reason : "")
                    );
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}

        if (trackingService != null && !isScheduled) {
            try {
                trackingService.stopTracking(bookingId, "CANCELLED");
            } catch (Exception ignored) {}
        }

        return mapToBookingResponse(booking);
    }

    @Transactional(readOnly = true)
    public List<BookingResponse> getUserBookings(UUID userId) {
        return bookingRepository.findByUser_UserIdOrderByCreatedAtDesc(userId).stream()
                .map(this::mapToBookingResponse)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<BookingResponse> getWorkerBookings(UUID workerUserId) {
        return bookingRepository.findByWorker_WorkerIdOrderByCreatedAtDesc(workerUserId).stream()
                .map(this::mapToBookingResponse)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public BookingResponse getBookingById(UUID bookingId) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new RuntimeException("Booking not found"));
        return mapToBookingResponse(booking);
    }

    /**
     * Authenticated, paginated history query for customer and admin audit.
     * Enforces booking ownership and admin authorization.
     */
    @Transactional(readOnly = true)
    public BookingEventDto.BookingHistoryPage getBookingHistory(UUID bookingId, UUID requestingUserId, boolean isAdmin, int page, int size) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found with ID: " + bookingId));

        boolean isOwner = booking.getUser().getUserId().equals(requestingUserId);
        if (!isAdmin && !isOwner) {
            throw new SecurityException("User " + requestingUserId + " is not authorised to view history for booking " + bookingId);
        }

        var pageRequest = org.springframework.data.domain.PageRequest.of(Math.max(0, page), Math.min(100, Math.max(1, size)));
        var historyPage = historyRepository.findByBookingIdOrderByOccurredAtAsc(bookingId, pageRequest);

        var items = historyPage.getContent().stream()
                .map(h -> BookingEventDto.BookingHistoryItem.builder()
                        .eventId(h.getEventId())
                        .eventType(h.getEventType())
                        .previousStatus(h.getPreviousStatus())
                        .newStatus(h.getNewStatus())
                        .actorType(h.getActorType())
                        .occurredAt(h.getOccurredAt())
                        .correlationId(isAdmin ? h.getCorrelationId() : null)
                        .build())
                .collect(Collectors.toList());

        return BookingEventDto.BookingHistoryPage.builder()
                .content(items)
                .page(historyPage.getNumber())
                .size(historyPage.getSize())
                .totalElements(historyPage.getTotalElements())
                .totalPages(historyPage.getTotalPages())
                .build();
    }

    public BookingResponse mapToBookingResponse(Booking booking) {
        String pinCodeToExpose = null;
        try {
            org.springframework.security.core.Authentication auth =
                    org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.getPrincipal() instanceof com.homeease.backend.security.UserPrincipal principal) {
                boolean isOwner = booking.getUser() != null && booking.getUser().getUserId().equals(principal.getUserId());
                boolean isAdmin = principal.getRole() == UserRole.ADMIN;
                // Only expose PIN to the customer when the service partner is ARRIVED (or to admin for support)
                if ((isOwner && booking.getStatus() == BookingStage.ARRIVED) || isAdmin) {
                    pinCodeToExpose = booking.getPinCode();
                }
            }
        } catch (Exception ignored) {}

        List<BookingExtensionResponse> extensionList = Collections.emptyList();
        BookingExtensionResponse pendingExt = null;
        if (extensionRepository != null && booking.getBookingId() != null) {
            extensionList = extensionRepository.findByBooking_BookingIdOrderByRequestedAtDesc(booking.getBookingId())
                    .stream().map(BookingExtensionService::toResponse).toList();
            pendingExt = extensionList.stream()
                    .filter(e -> "PENDING".equals(e.getStatus()))
                    .findFirst()
                    .orElse(null);
        }

        return BookingResponse.builder()
                .bookingId(booking.getBookingId())
                .userId(booking.getUser().getUserId())
                .userName(booking.contactName())
                .userPhone(booking.contactPhone())
                .workerId(booking.getWorker() != null ? booking.getWorker().getWorkerId() : null)
                .workerName(booking.getWorker() != null ? booking.getWorker().getUser().getFullName() : null)
                .workerPhone(booking.getWorker() != null ? booking.getWorker().getUser().getPhoneNumber() : null)
                // Real rating only: Worker.rating defaults to 4.8 for every new partner, so it is reported only once
                // at least one customer review exists (null = "new partner"; the app no longer shows a fake 5.0).
                .workerRating(booking.getWorker() != null && reviewRepository != null
                        && reviewRepository.countByWorker_WorkerId(booking.getWorker().getWorkerId()) > 0
                        ? booking.getWorker().getRating() : null)
                .serviceId(booking.getService().getServiceId())
                .serviceName(booking.getServiceNameSnapshot() != null ? booking.getServiceNameSnapshot() : booking.getService().getName())
                .serviceNameSnapshot(booking.getServiceNameSnapshot())
                .bookingType(booking.getBookingType())
                .status(booking.getStatus())
                .pinCode(pinCodeToExpose)
                .scheduledAt(booking.getScheduledAt())
                .scheduledEndAt(booking.getScheduledEndAt())
                .startedAt(booking.getStartedAt())
                .completedAt(booking.getCompletedAt())
                .userLat(booking.getUserLat())
                .userLng(booking.getUserLng())
                .baseAmount(booking.getBaseAmount())
                .extraAmount(booking.getExtraAmount())
                .discountAmount(booking.getDiscountAmount())
                .totalAmount(booking.getTotalAmount())
                .taxAmount(booking.getTaxAmount())
                .pricingVersion(booking.getPricingVersion())
                .pricingType(booking.getPricingTypeSnapshot())
                .durationMinutes(booking.getDurationMinutes())
                .confirmedDurationMinutes(booking.getConfirmedDurationMinutes() != null ? booking.getConfirmedDurationMinutes() : booking.getDurationMinutes())
                .extendedDurationMinutes(booking.getExtendedDurationMinutes() != null ? booking.getExtendedDurationMinutes() : 0)
                .workerBufferMinutes(booking.getWorkerBufferMinutesSnapshot() != null ? booking.getWorkerBufferMinutesSnapshot() : 15)
                .expectedCompletionAt(booking.getExpectedCompletionAt() != null ? booking.getExpectedCompletionAt() : booking.getScheduledEndAt())
                .allowAdditionalTime(booking.getService() == null || booking.getService().getAllowAdditionalTime() == null || Boolean.TRUE.equals(booking.getService().getAllowAdditionalTime()))
                .maxExtensionMinutes(booking.getService() != null && booking.getService().getMaxExtensionMinutes() != null ? booking.getService().getMaxExtensionMinutes() : 120)
                .pendingExtension(pendingExt)
                .extensions(extensionList)
                .workerPayout(booking.getWorkerPayoutSnapshot())
                .platformCommission(booking.getPlatformCommissionSnapshot())
                .confirmedQuoteAmount(booking.getConfirmedQuoteAmount())
                .quoteConfirmedAt(booking.getQuoteConfirmedAt())
                .requireCompletionPhoto(booking.getService() != null ? booking.getService().getRequireCompletionPhoto() : Boolean.FALSE)
                .requireStartPin(booking.getService() != null ? booking.getService().getRequireStartPin() : Boolean.TRUE)
                .equipmentRequirements(booking.getService() != null ? booking.getService().getEquipmentRequirements() : null)
                .includedTasks(booking.getService() != null && resolutionService != null ? resolutionService.parseStringListJson(booking.getService().getIncludedTasksJson()) : null)
                .excludedTasks(booking.getService() != null && resolutionService != null ? resolutionService.parseStringListJson(booking.getService().getExcludedTasksJson()) : null)
                .paymentStatus(booking.getPaymentStatus())
                .paymentMethod(booking.getPaymentMethod())
                .createdAt(booking.getCreatedAt())
                // V8 — friend / recipient fields
                .isForFriend(booking.getIsForFriend())
                .recipientName(booking.getRecipientName())
                .recipientPhone(booking.getRecipientPhone())
                .recipientAddress(booking.getRecipientAddress())
                .servicePincode(booking.getServicePincode())
                .build();
    }
}
