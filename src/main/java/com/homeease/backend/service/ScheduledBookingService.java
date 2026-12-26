package com.homeease.backend.service;

import com.homeease.backend.dto.BookingDto.*;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Point;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ScheduledBookingService {

    private static final Logger logger = LoggerFactory.getLogger(ScheduledBookingService.class);
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");
    private static final Duration LOCK_EXPIRATION = Duration.ofSeconds(30);

    private final BookingRepository bookingRepository;
    private final UserRepository userRepository;
    private final ServiceRepository serviceRepository;
    private final SubServiceRepository subServiceRepository;
    private final ServiceAddonRepository addonRepository;
    private final BookingServiceItemRepository bookingServiceItemRepository;
    private final BookingAddonItemRepository bookingAddonItemRepository;
    private final CouponRepository couponRepository;
    private final BookingSlotRepository slotRepository;
    private final WorkerRepository workerRepository;
    private final WorkerServiceLinkRepository workerServiceLinkRepository;
    private final ServiceAreaService serviceAreaService;
    private final WorkerAvailabilityService availabilityService;
    private final BookingNotificationService notificationService;
    private final BookingDomainEventService domainEventService;
    private final RedisTemplate<String, String> redisTemplate;
    private final UserAddressService userAddressService;
    private final GeometryFactory geometryFactory = new GeometryFactory();

    public ScheduledBookingService(BookingRepository bookingRepository,
                                  UserRepository userRepository,
                                  ServiceRepository serviceRepository,
                                  SubServiceRepository subServiceRepository,
                                  ServiceAddonRepository addonRepository,
                                  BookingServiceItemRepository bookingServiceItemRepository,
                                  BookingAddonItemRepository bookingAddonItemRepository,
                                  CouponRepository couponRepository,
                                  BookingSlotRepository slotRepository,
                                  WorkerRepository workerRepository,
                                  WorkerServiceLinkRepository workerServiceLinkRepository,
                                  ServiceAreaService serviceAreaService,
                                  WorkerAvailabilityService availabilityService,
                                  BookingNotificationService notificationService,
                                  BookingDomainEventService domainEventService,
                                  RedisTemplate<String, String> redisTemplate,
                                  UserAddressService userAddressService) {
        this.bookingRepository = bookingRepository;
        this.userRepository = userRepository;
        this.serviceRepository = serviceRepository;
        this.subServiceRepository = subServiceRepository;
        this.addonRepository = addonRepository;
        this.bookingServiceItemRepository = bookingServiceItemRepository;
        this.bookingAddonItemRepository = bookingAddonItemRepository;
        this.couponRepository = couponRepository;
        this.slotRepository = slotRepository;
        this.workerRepository = workerRepository;
        this.workerServiceLinkRepository = workerServiceLinkRepository;
        this.serviceAreaService = serviceAreaService;
        this.availabilityService = availabilityService;
        this.notificationService = notificationService;
        this.domainEventService = domainEventService;
        this.redisTemplate = redisTemplate;
        this.userAddressService = userAddressService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceDurationRepository durationRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServicePackageRepository packageRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceDefaultResolutionService resolutionService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BookingPricingDetailRepository pricingDetailRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkerServiceEligibilityRepository eligibilityRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceRepository injectedServiceRepo;

    private ServiceDefaultResolutionService resolution() {
        if (resolutionService == null) {
            resolutionService = new ServiceDefaultResolutionService(
                    serviceRepository, subServiceRepository, durationRepository, packageRepository, addonRepository, couponRepository);
        }
        return resolutionService;
    }

    @Transactional
    public BookingResponse createScheduledBooking(UUID userId, ScheduledBookingRequest request, String idempotencyKey) {
        com.homeease.backend.payment.PaymentReleaseGuard.requireCod(request.getPaymentMethod());
        logger.info("Creating Scheduled Booking for user {} on date {} slot {}",
                userId, request.getScheduledDate(), request.getTimeSlot());

        // 1. Idempotency Check
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            var existing = bookingRepository.findByIdempotencyKey(idempotencyKey.trim());
            if (existing.isPresent()) {
                IdempotentReplay.requireSameCustomer(existing.get(), userId);
                return mapToResponse(existing.get());
            }
        }

        // 2. Resolve Address & Authoritative Pincode
        String resolvedPincode = request.getPincode();
        Double resolvedLat = request.getUserLat();
        Double resolvedLng = request.getUserLng();
        String resolvedAddress = request.getRecipientAddress();

        if (request.getAddressId() != null && !request.getAddressId().isBlank()) {
            var addrOpt = userAddressService.findUserAddress(userId, request.getAddressId().trim());
            if (addrOpt.isEmpty()) {
                throw new IllegalArgumentException("Invalid addressId: Selected address not found or unauthorized for customer " + userId);
            }
            var addr = addrOpt.get();
            if (addr.get("pincode") != null && !addr.get("pincode").toString().isBlank()) {
                resolvedPincode = addr.get("pincode").toString().replaceAll("\\D", "");
            }
            if (addr.get("lat") != null) {
                try { resolvedLat = Double.valueOf(addr.get("lat").toString()); } catch (Exception ignored) {}
            }
            if (addr.get("lng") != null) {
                try { resolvedLng = Double.valueOf(addr.get("lng").toString()); } catch (Exception ignored) {}
            }
            if (addr.get("addressLine") != null) {
                resolvedAddress = addr.get("addressLine").toString();
                if (addr.get("city") != null) {
                    resolvedAddress += ", " + addr.get("city").toString();
                }
            }
        }

        if (resolvedPincode == null || !resolvedPincode.matches("^[0-9]{6}$")) {
            throw new IllegalArgumentException("A valid 6-digit Indian pincode is required for booking");
        }

        // 3. Validate Serviceability
        serviceAreaService.assertServiceable(resolvedPincode);

        // 4. Parse Time Slot & Validate Service Policy Bounds (notice & advance days)
        LocalTime slotStartTime = parseSlotStartTime(request.getTimeSlot());
        LocalDate scheduledDate = request.getScheduledDate();

        ServiceEntity preloadedService = serviceRepository.findById(request.getServiceId())
                .orElseThrow(() -> new ResourceNotFoundException("Service vertical not found: " + request.getServiceId()));
        int minNoticeMins = (preloadedService.getMinNoticeMinutes() != null && preloadedService.getMinNoticeMinutes() >= 0)
                ? preloadedService.getMinNoticeMinutes() : 30;
        int advanceDays = (preloadedService.getAdvanceBookingDays() != null && preloadedService.getAdvanceBookingDays() >= 0)
                ? preloadedService.getAdvanceBookingDays() : 14;

        ZonedDateTime slotStartIst = scheduledDate.atTime(slotStartTime).atZone(IST_ZONE);
        ZonedDateTime nowIst = ZonedDateTime.now(IST_ZONE);
        if (minNoticeMins > 0 && slotStartIst.isBefore(nowIst.plusMinutes(Math.max(0, minNoticeMins - 1)))) {
            throw new IllegalArgumentException("Scheduled time must be at least " + minNoticeMins + " minutes in the future.");
        }
        if (advanceDays > 0 && scheduledDate.isAfter(nowIst.toLocalDate().plusDays(advanceDays))) {
            throw new IllegalArgumentException("Scheduled date cannot be more than " + advanceDays + " days in advance.");
        }

        Instant scheduledStartInstant = slotStartIst.toInstant();

        // 4. Redis Distributed Lock to prevent simultaneous slot reservations (partitioned by area/pincode)
        String lockKey = "lock:slot:" + request.getServiceId() + ":" + (resolvedPincode != null ? resolvedPincode : "all") + ":" + scheduledDate + ":" + slotStartTime.getHour();
        String lockToken = UUID.randomUUID().toString();
        Boolean acquired = false;
        try {
            acquired = redisTemplate.opsForValue().setIfAbsent(lockKey, lockToken, LOCK_EXPIRATION);
        } catch (Exception e) {
            logger.warn("Redis distributed lock check skipped: {}", e.getMessage());
            acquired = true;
        }

        if (Boolean.FALSE.equals(acquired)) {
            throw new IllegalStateException("This time slot is currently being reserved by another customer. Please select another slot or retry in a few seconds.");
        }

        try {
            // 5. Validate User and Service Vertical
            User user = userRepository.findById(userId)
                    .orElseThrow(() -> new ResourceNotFoundException("Customer not found: " + userId));

            ServiceEntity service = serviceRepository.findById(request.getServiceId())
                    .orElseThrow(() -> new ResourceNotFoundException("Service vertical not found: " + request.getServiceId()));

            // 6. Validate Service Availability & Resolve Canonical Line Items + Authoritative Server Pricing
            ServiceDefaultResolutionService.ResolvedBookingPricing pricing = resolution().resolveLineItemsAndPrice(
                    service,
                    BookingType.SCHEDULED,
                    request.getSubServices(),
                    request.getQuantity(),
                    request.getDurationId(),
                    request.getRequestedDurationMinutes(),
                    request.getPackageId(),
                    request.getAddons(),
                    request.getCouponCode(),
                    resolvedPincode,
                    request.getExpectedPricingVersion(),
                    request.getQuoteConfirmed(),
                    request.getConfirmedQuoteAmount(),
                    true,
                    true);
            UUID firstSubServiceId = pricing.firstSubServiceId();
            int totalEstimatedMins = pricing.totalEstimatedMins();
            BigDecimal baseAmount = pricing.baseAmount();
            BigDecimal taxAmount = pricing.taxAmount();
            BigDecimal discountAmount = pricing.discountAmount();
            BigDecimal totalAmount = pricing.totalAmount();
            Coupon coupon = pricing.appliedCoupon();

            int bufferMins = (service.getBufferDurationMinutes() != null && service.getBufferDurationMinutes() >= 0)
                    ? service.getBufferDurationMinutes() : 0;
            Instant scheduledEndInstant = scheduledStartInstant.plus(Math.max(1, totalEstimatedMins), ChronoUnit.MINUTES);
            Instant bufferedWindowEnd = scheduledEndInstant.plus(bufferMins, ChronoUnit.MINUTES);
            LocalTime slotEndTime = scheduledEndInstant.atZone(IST_ZONE).toLocalTime();

            // One scheduled assignment at a time, held until this transaction commits: the Redis lock above is per
            // service and area and is released before commit, so two requests could otherwise pick the same partner.
            workerRepository.lockWorkerAcceptance("scheduled_assignment");

            // 7. Find available worker qualified for this service matching pincode/geography/gender for this slot
            Worker assignedWorker = findBestAvailableWorkerForSlot(
                    service, firstSubServiceId, scheduledDate, scheduledStartInstant, bufferedWindowEnd,
                    resolvedPincode, resolvedLat, resolvedLng);

            String pinCode = String.format("%04d", new SecureRandom().nextInt(10000));
            Point userLocation = geometryFactory.createPoint(new Coordinate(resolvedLng, resolvedLat));
            Instant nowTs = Instant.now();

            Booking booking = Booking.builder()
                    .user(user)
                    .worker(assignedWorker)
                    .service(service)
                    .coupon(coupon)
                    .bookingType(BookingType.SCHEDULED)
                    .status(assignedWorker != null ? BookingStage.CONFIRMED : BookingStage.REQUESTED)
                    .pinCode(pinCode)
                    .scheduledAt(scheduledStartInstant)
                    .scheduledEndAt(scheduledEndInstant)
                    .expectedCompletionAt(scheduledEndInstant)
                    .workerAssignedAt(assignedWorker != null ? nowTs : null)
                    .userLat(resolvedLat)
                    .userLng(resolvedLng)
                    .userLocation(userLocation)
                    .baseAmount(baseAmount)
                    .extraAmount(BigDecimal.ZERO)
                    .discountAmount(discountAmount)
                    .totalAmount(totalAmount)
                    .paymentStatus(TransactionState.PENDING)
                    .paymentMethod(request.getPaymentMethod())
                    .idempotencyKey(idempotencyKey)
                    .isForFriend(Boolean.TRUE.equals(request.getIsForFriend()))
                    .recipientName(request.getRecipientName())
                    .recipientPhone(request.getRecipientPhone())
                    .recipientAddress(resolvedAddress)
                    .servicePincode(resolvedPincode)
                    .serviceNameSnapshot(service.getName())
                    .pricingVersion(pricing.pricingVersion())
                    .pricingTypeSnapshot(service.getPricingType() != null ? service.getPricingType().name() : "FIXED")
                    .durationMinutes(totalEstimatedMins)
                    .confirmedDurationMinutes(totalEstimatedMins)
                    .extendedDurationMinutes(0)
                    .workerBufferMinutesSnapshot(bufferMins)
                    .taxAmount(taxAmount)
                    .workerPayoutSnapshot(pricing.workerPayout())
                    .platformCommissionSnapshot(pricing.platformCommission())
                    .confirmedQuoteAmount(pricing.confirmedQuoteAmount())
                    .quoteConfirmedAt(pricing.confirmedQuoteAmount() != null ? nowTs : null)
                    .confirmedQuoteReference(request.getConfirmedQuoteReference())
                    .build();

            booking = bookingRepository.save(booking);

            if (pricingDetailRepository != null) {
                BookingPricingDetail pd = BookingPricingDetail.builder()
                        .booking(booking)
                        .baseServicePrice(baseAmount)
                        .additionalCharges(pricing.additionalDurationCharge().add(pricing.addonTotal()))
                        .taxAmount(taxAmount)
                        .discountAmount(discountAmount)
                        .couponCode(coupon != null ? coupon.getCode() : null)
                        .finalPayableAmount(totalAmount)
                        .pricingVersion(pricing.pricingVersion())
                        .gstPercentage(pricing.gstPercentage())
                        .workerPayoutAmount(pricing.workerPayout())
                        .platformCommissionAmount(pricing.platformCommission())
                        .durationMinutes(totalEstimatedMins)
                        .build();
                pricingDetailRepository.save(pd);
            }

            logger.info("BOOKING_CREATED: bookingId={}, customerId={}, addressId={}, selectedPincode={}",
                    booking.getBookingId(), userId, request.getAddressId(), resolvedPincode);
            logger.info("SERVICEABILITY_CHECK: bookingId={}, pincode={}, serviceId={}, result=SERVICEABLE",
                    booking.getBookingId(), resolvedPincode, request.getServiceId());

            // 8. Create BookingSlot reservation in DB
            if (assignedWorker != null) {
                BookingSlot slot = BookingSlot.builder()
                        .worker(assignedWorker)
                        .booking(booking)
                        .slotDate(scheduledDate)
                        .startTime(slotStartTime)
                        .endTime(slotEndTime)
                        .startTimestamp(scheduledStartInstant)
                        .endTimestamp(scheduledEndInstant)
                        .status("CONFIRMED")
                        .lockToken(lockToken)
                        .build();
                slot = slotRepository.save(slot);
                booking.setSlotId(slot.getSlotId());
                bookingRepository.save(booking);
            }

            // 9. Save Line Items
            for (var item : pricing.items()) {
                BookingServiceItem bsi = BookingServiceItem.builder()
                        .booking(booking)
                        .service(service)
                        .subService(item.subService())
                        .quantity(item.quantity())
                        .unitPrice(item.unitPrice())
                        .isAdditional(false)
                        .build();
                bookingServiceItemRepository.save(bsi);
            }

            for (var add : pricing.addons()) {
                BookingAddonItem bai = BookingAddonItem.builder()
                        .booking(booking)
                        .addon(add.addon())
                        .quantity(add.quantity())
                        .unitPrice(add.unitPrice())
                        .build();
                bookingAddonItemRepository.save(bai);
            }

            // 10. Record Domain Event & Send Notifications
            domainEventService.recordEvent(
                    booking,
                    BookingEventType.BOOKING_CREATED,
                    null,
                    booking.getStatus(),
                    BookingActorType.CUSTOMER,
                    userId,
                    idempotencyKey,
                    null,
                    null
            );

            notificationService.notifyBookingConfirmed(booking);

            return mapToResponse(booking);
        } finally {
            // Release Redis slot lock
            try {
                String current = redisTemplate.opsForValue().get(lockKey);
                if (lockToken.equals(current)) {
                    redisTemplate.delete(lockKey);
                }
            } catch (Exception ignored) {}
        }
    }

    private Worker findBestAvailableWorkerForSlot(UUID serviceId, UUID subServiceId, LocalDate date,
                                                  Instant start, Instant end,
                                                  String servicePincode, Double userLat, Double userLng) {
        ServiceEntity service = serviceId != null ? serviceRepository.findById(serviceId).orElse(null) : null;
        return findBestAvailableWorkerForSlot(service, subServiceId, date, start, end, servicePincode, userLat, userLng);
    }

    private Worker findBestAvailableWorkerForSlot(ServiceEntity service, UUID subServiceId, LocalDate date,
                                                  Instant start, Instant end,
                                                  String servicePincode, Double userLat, Double userLng) {
        Map<UUID, Worker> candidateMap = new LinkedHashMap<>();
        Instant now = Instant.now();
        UUID effectiveServiceId = service != null ? service.getServiceId() : null;

        if (effectiveServiceId == null && subServiceId != null) {
            effectiveServiceId = subServiceRepository.findById(subServiceId)
                    .map(s -> s.getService() != null ? s.getService().getServiceId() : null)
                    .orElse(null);
            if (effectiveServiceId != null && service == null) {
                service = serviceRepository.findById(effectiveServiceId).orElse(null);
            }
        }

        // 1. Direct V29 APPROVED worker-service eligibilities
        if (effectiveServiceId != null && eligibilityRepository != null) {
            for (WorkerServiceEligibility wse : eligibilityRepository.findByService_ServiceIdAndApprovalStatus(
                    effectiveServiceId, WorkerEligibilityApprovalStatus.APPROVED)) {
                Worker w = wse.getWorker();
                if (w != null && w.getWorkerId() != null && Boolean.TRUE.equals(w.getIsVerified())
                        && (w.getBlockedUntil() == null || !w.getBlockedUntil().isAfter(now))) {
                    candidateMap.putIfAbsent(w.getWorkerId(), w);
                }
            }
        }

        // 2. Legacy sub-service & service links (excluding workers marked PENDING/REJECTED in V29 eligibility)
        if (subServiceId != null) {
            var links = workerServiceLinkRepository.findById_SubServiceId(subServiceId);
            for (var link : links) {
                Worker w = link.getWorker();
                if (w != null && w.getWorkerId() != null && Boolean.TRUE.equals(w.getIsVerified())
                        && (w.getBlockedUntil() == null || !w.getBlockedUntil().isAfter(now))
                        && isWorkerEligibilityAllowed(w.getWorkerId(), effectiveServiceId, service)) {
                    candidateMap.putIfAbsent(w.getWorkerId(), w);
                }
            }
        }

        if (effectiveServiceId != null) {
            for (Worker w : workerRepository.findVerifiedActiveWorkersForService(effectiveServiceId, now)) {
                if (w != null && w.getWorkerId() != null && !candidateMap.containsKey(w.getWorkerId())
                        && Boolean.TRUE.equals(w.getIsVerified())
                        && (w.getBlockedUntil() == null || !w.getBlockedUntil().isAfter(now))
                        && isWorkerEligibilityAllowed(w.getWorkerId(), effectiveServiceId, service)
                        && workerServiceLinkRepository.existsByWorkerIdAndServiceId(w.getWorkerId(), effectiveServiceId)) {
                    candidateMap.put(w.getWorkerId(), w);
                }
            }
        }

        GenderPreference genderPref = service != null && service.getGenderPreference() != null
                ? service.getGenderPreference() : GenderPreference.ANY;

        List<Worker> eligibleWorkers = new ArrayList<>(candidateMap.values());

        String cleanPin = servicePincode != null ? servicePincode.replaceAll("\\D", "") : "";
        List<Worker> exactPincodeMatches = new ArrayList<>();
        List<Worker> unconstrainedNearbyMatches = new ArrayList<>();

        for (Worker w : eligibleWorkers) {
            if (genderPref != GenderPreference.ANY) {
                String wGender = w.getGender() != null ? w.getGender().trim() : "";
                if (!genderPref.name().equalsIgnoreCase(wGender)) {
                    continue;
                }
            }
            if (!availabilityService.isWorkerAvailableForWindow(w.getWorkerId(), start, end)) {
                continue;
            }
            boolean hasCoords = userLat != null && userLng != null
                    && w.getCurrentLat() != null && w.getCurrentLng() != null;
            boolean exactPin = false;
            if (cleanPin.length() == 6 && w.getWorkingPincodes() != null && !w.getWorkingPincodes().isBlank()) {
                List<String> pins = Arrays.stream(w.getWorkingPincodes().split("[,;|\\s]+"))
                        .map(s -> s.replaceAll("\\D", ""))
                        .filter(s -> !s.isBlank())
                        .toList();
                exactPin = pins.contains(cleanPin);
            }
            if (hasCoords) {
                double dist = BookingAssignmentService.calculateHaversineDistance(
                        userLat, userLng, w.getCurrentLat(), w.getCurrentLng());
                if (dist <= 20_000.0) {
                    if (exactPin) {
                        exactPincodeMatches.add(w);
                    } else {
                        unconstrainedNearbyMatches.add(w);
                    }
                }
            } else if (exactPin) {
                exactPincodeMatches.add(w);
            } else {
                unconstrainedNearbyMatches.add(w);
            }
        }

        List<Worker> combined = new ArrayList<>();
        combined.addAll(exactPincodeMatches);
        combined.addAll(unconstrainedNearbyMatches);
        if (combined.isEmpty()) {
            return null;
        }
        if (userLat != null && userLng != null) {
            combined.sort((a, b) -> {
                double distA = (a.getCurrentLat() != null && a.getCurrentLng() != null)
                        ? BookingAssignmentService.calculateHaversineDistance(userLat, userLng, a.getCurrentLat(), a.getCurrentLng())
                        : Double.MAX_VALUE;
                double distB = (b.getCurrentLat() != null && b.getCurrentLng() != null)
                        ? BookingAssignmentService.calculateHaversineDistance(userLat, userLng, b.getCurrentLat(), b.getCurrentLng())
                        : Double.MAX_VALUE;
                return Double.compare(distA, distB);
            });
        }
        return combined.get(0);
    }

    private boolean isWorkerEligibilityAllowed(UUID workerId, UUID serviceId, ServiceEntity service) {
        boolean restricted = ServiceQualificationPolicy.requiresExplicitApproval(service, false);
        if (eligibilityRepository == null || workerId == null || serviceId == null) {
            return !restricted;
        }
        return eligibilityRepository.findByWorker_WorkerIdAndService_ServiceId(workerId, serviceId)
                .map(wse -> wse.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED)
                .orElse(!restricted);
    }

    private LocalTime parseSlotStartTime(String timeSlot) {
        if (timeSlot == null || timeSlot.isBlank()) return LocalTime.of(9, 0);

        // Matches e.g. "09:00 AM" or "9:00 AM" or "09:00"
        String startPart = timeSlot.contains("-") ? timeSlot.split("-")[0].trim() : timeSlot.trim();
        Matcher matcher = Pattern.compile("(\\d{1,2}):(\\d{2})\\s*(AM|PM)?", Pattern.CASE_INSENSITIVE).matcher(startPart);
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

    public BookingResponse mapToResponse(Booking b) {
        ServiceEntity s = b.getService();
        return BookingResponse.builder()
                .bookingId(b.getBookingId())
                .userId(b.getUser() != null ? b.getUser().getUserId() : null)
                .userName(b.contactName())
                .userPhone(b.contactPhone())
                .workerId(b.getWorker() != null ? b.getWorker().getWorkerId() : null)
                .workerName(b.getWorker() != null && b.getWorker().getUser() != null ? b.getWorker().getUser().getFullName() : null)
                .workerPhone(b.getWorker() != null && b.getWorker().getUser() != null ? b.getWorker().getUser().getPhoneNumber() : null)
                .workerAvatarUrl(b.getWorker() != null ? b.getWorker().getAvatarUrl() : null)
                .serviceId(s != null ? s.getServiceId() : null)
                .serviceName(b.getServiceNameSnapshot() != null ? b.getServiceNameSnapshot() : (s != null ? s.getName() : null))
                .serviceNameSnapshot(b.getServiceNameSnapshot())
                .pricingVersion(b.getPricingVersion())
                .pricingType(b.getPricingTypeSnapshot())
                .durationMinutes(b.getDurationMinutes())
                .confirmedDurationMinutes(b.getConfirmedDurationMinutes() != null ? b.getConfirmedDurationMinutes() : b.getDurationMinutes())
                .extendedDurationMinutes(b.getExtendedDurationMinutes() != null ? b.getExtendedDurationMinutes() : 0)
                .workerBufferMinutes(b.getWorkerBufferMinutesSnapshot() != null ? b.getWorkerBufferMinutesSnapshot() : 15)
                .expectedCompletionAt(b.getExpectedCompletionAt() != null ? b.getExpectedCompletionAt() : b.getScheduledEndAt())
                .allowAdditionalTime(s == null || s.getAllowAdditionalTime() == null || Boolean.TRUE.equals(s.getAllowAdditionalTime()))
                .maxExtensionMinutes(s != null && s.getMaxExtensionMinutes() != null ? s.getMaxExtensionMinutes() : 120)
                .taxAmount(b.getTaxAmount())
                .workerPayout(b.getWorkerPayoutSnapshot())
                .platformCommission(b.getPlatformCommissionSnapshot())
                .confirmedQuoteAmount(b.getConfirmedQuoteAmount())
                .quoteConfirmedAt(b.getQuoteConfirmedAt())
                .requireCompletionPhoto(s != null ? s.getRequireCompletionPhoto() : null)
                .requireStartPin(s != null ? s.getRequireStartPin() : null)
                .equipmentRequirements(s != null ? s.getEquipmentRequirements() : null)
                .includedTasks(s != null ? resolution().parseStringListJson(s.getIncludedTasksJson()) : null)
                .excludedTasks(s != null ? resolution().parseStringListJson(s.getExcludedTasksJson()) : null)
                .bookingType(b.getBookingType())
                .status(b.getStatus())
                .pinCode(b.getPinCode())
                .scheduledAt(b.getScheduledAt())
                .scheduledEndAt(b.getScheduledEndAt())
                .startedAt(b.getStartedAt())
                .completedAt(b.getCompletedAt())
                .workerAssignedAt(b.getWorkerAssignedAt())
                .estimatedArrivalMinutes(b.getEstimatedArrivalMinutes())
                .cancellationReason(b.getCancellationReason())
                .cancelledAt(b.getCancelledAt())
                .userLat(b.getUserLat())
                .userLng(b.getUserLng())
                .baseAmount(b.getBaseAmount())
                .extraAmount(b.getExtraAmount())
                .discountAmount(b.getDiscountAmount())
                .totalAmount(b.getTotalAmount())
                .paymentStatus(b.getPaymentStatus())
                .paymentMethod(b.getPaymentMethod())
                .createdAt(b.getCreatedAt())
                .isForFriend(b.getIsForFriend())
                .recipientName(b.getRecipientName())
                .recipientPhone(b.getRecipientPhone())
                .recipientAddress(b.getRecipientAddress())
                .servicePincode(b.getServicePincode())
                .pincode(b.getServicePincode())
                .customerAddress(b.getRecipientAddress())
                .build();
    }
}
