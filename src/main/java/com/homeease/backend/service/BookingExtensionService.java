package com.homeease.backend.service;

import com.homeease.backend.dto.BookingDto.BookingExtensionResponse;
import com.homeease.backend.dto.BookingDto.RequestExtensionRequest;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.exception.ScheduleConflictException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
public class BookingExtensionService {

    private static final Logger logger = LoggerFactory.getLogger(BookingExtensionService.class);
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");

    private final BookingRepository bookingRepository;
    private final BookingDurationExtensionRepository extensionRepository;
    private final WorkerRepository workerRepository;
    private final WorkerAvailabilityService workerAvailabilityService;
    private final ServiceDefaultResolutionService resolutionService;
    private final BookingDomainEventService domainEventService;
    private final SimpMessagingTemplate messagingTemplate;
    private final FcmNotificationService fcmNotificationService;

    @Autowired(required = false)
    private BookingPricingDetailRepository pricingDetailRepository;

    @Autowired(required = false)
    private BookingSlotRepository bookingSlotRepository;

    @Autowired
    public BookingExtensionService(BookingRepository bookingRepository,
                                   BookingDurationExtensionRepository extensionRepository,
                                   WorkerRepository workerRepository,
                                   WorkerAvailabilityService workerAvailabilityService,
                                   ServiceDefaultResolutionService resolutionService,
                                   BookingDomainEventService domainEventService,
                                   SimpMessagingTemplate messagingTemplate,
                                   FcmNotificationService fcmNotificationService) {
        this.bookingRepository = bookingRepository;
        this.extensionRepository = extensionRepository;
        this.workerRepository = workerRepository;
        this.workerAvailabilityService = workerAvailabilityService;
        this.resolutionService = resolutionService;
        this.domainEventService = domainEventService;
        this.messagingTemplate = messagingTemplate;
        this.fcmNotificationService = fcmNotificationService;
    }

    @Transactional(readOnly = true)
    public List<BookingExtensionResponse> getExtensionsForBooking(UUID bookingId) {
        return extensionRepository.findByBooking_BookingIdOrderByRequestedAtDesc(bookingId)
                .stream()
                .map(BookingExtensionService::toResponse)
                .toList();
    }

    @Transactional
    public BookingExtensionResponse requestExtension(UUID bookingId, UUID workerUserId, RequestExtensionRequest req) {
        if (req == null || req.getAdditionalMinutes() == null || req.getAdditionalMinutes() <= 0) {
            throw new BadRequestException("Additional service duration must be a positive number of minutes.");
        }
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        Worker worker = booking.getWorker();
        boolean isAssignedWorker = worker != null && workerUserId != null
                && (workerUserId.equals(worker.getWorkerId())
                || (worker.getUser() != null && workerUserId.equals(worker.getUser().getUserId())));
        if (!isAssignedWorker) {
            throw new SecurityException("Only the assigned partner can request additional time for this booking.");
        }
        if (booking.getStatus() != BookingStage.IN_PROGRESS && booking.getStatus() != BookingStage.ARRIVED) {
            throw new IllegalStateException("Additional service time can only be requested while service is arrived or in progress.");
        }
        if (extensionRepository.existsByBooking_BookingIdAndStatus(bookingId, ExtensionRequestStatus.PENDING)) {
            throw new IllegalStateException("A time extension request is already awaiting customer approval.");
        }

        ServiceEntity service = booking.getService();
        if (service != null && Boolean.FALSE.equals(service.getAllowAdditionalTime())) {
            throw new BadRequestException("This service does not allow additional duration extensions.");
        }
        int additionalMins = req.getAdditionalMinutes();
        int maxExtensionMins = (service != null && service.getMaxExtensionMinutes() != null)
                ? service.getMaxExtensionMinutes() : 120;
        int alreadyExtended = booking.getExtendedDurationMinutes() != null ? booking.getExtendedDurationMinutes() : 0;
        if (maxExtensionMins > 0 && alreadyExtended + additionalMins > maxExtensionMins) {
            throw new BadRequestException("Total extended time (" + (alreadyExtended + additionalMins)
                    + " mins) exceeds maximum allowed extension (" + maxExtensionMins + " mins).");
        }

        // Acquire worker lock and verify no schedule/break/buffer conflict for [currentEnd, proposedEnd + buffer]
        workerRepository.lockWorkerAcceptance("worker_accept:" + worker.getWorkerId());
        Instant baseStart = booking.getStartedAt() != null
                ? booking.getStartedAt()
                : (booking.getScheduledAt() != null ? booking.getScheduledAt() : Instant.now());
        int currentDurationMins = booking.getDurationMinutes() != null && booking.getDurationMinutes() > 0
                ? booking.getDurationMinutes() : 60;
        Instant currentEnd = booking.getExpectedCompletionAt() != null
                ? booking.getExpectedCompletionAt()
                : (booking.getScheduledEndAt() != null
                        ? booking.getScheduledEndAt()
                        : baseStart.plus(currentDurationMins, ChronoUnit.MINUTES));
        Instant proposedEnd = currentEnd.plus(additionalMins, ChronoUnit.MINUTES);
        int bufferMins = booking.getWorkerBufferMinutesSnapshot() != null
                ? booking.getWorkerBufferMinutesSnapshot()
                : (service != null && service.getBufferDurationMinutes() != null ? service.getBufferDurationMinutes() : 15);

        Optional<ScheduleConflictException> conflict = workerAvailabilityService.explainWorkerConflict(
                worker.getWorkerId(), currentEnd, proposedEnd, bufferMins, bookingId);
        if (conflict.isPresent()) {
            throw conflict.get();
        }

        ExtensionPricing pricing = computeExtensionPricing(booking, additionalMins);

        BookingDurationExtension ext = BookingDurationExtension.builder()
                .booking(booking)
                .worker(worker)
                .customer(booking.getUser())
                .additionalMinutes(additionalMins)
                .baseAdditionalAmount(pricing.baseAdditional())
                .taxAmount(pricing.taxAmount())
                .totalAdditionalAmount(pricing.totalAdditional())
                .workerPayoutDelta(pricing.workerPayoutDelta())
                .platformCommissionDelta(pricing.commissionDelta())
                .status(ExtensionRequestStatus.PENDING)
                .reason(req.getReason() != null && !req.getReason().isBlank() ? req.getReason().trim() : null)
                .previousDurationMinutes(currentDurationMins)
                .proposedDurationMinutes(currentDurationMins + additionalMins)
                .previousScheduledEndAt(currentEnd)
                .proposedScheduledEndAt(proposedEnd)
                .build();
        ext = extensionRepository.save(ext);

        recordDomainEventSafely(booking, BookingEventType.EXTENSION_REQUESTED, BookingActorType.WORKER, workerUserId);
        broadcastExtensionEvent("EXTENSION_REQUESTED", booking, ext);

        if (booking.getUser() != null) {
            try {
                fcmNotificationService.sendPushNotification(
                        booking.getUser().getUserId(),
                        "Extra Time Requested (+" + additionalMins + " mins)",
                        "Your service partner requested " + additionalMins + " extra minutes (+"
                                + "₹" + pricing.totalAdditional() + "). Open booking to approve or decline.");
            } catch (Exception e) {
                logger.debug("FCM skipped for extension request {}: {}", ext.getExtensionId(), e.getMessage());
            }
        }

        return toResponse(ext);
    }

    @Transactional
    public BookingExtensionResponse respondToExtension(
            UUID bookingId, UUID extensionId, UUID callerUserId, boolean isAdmin, boolean approve, String rejectionReason) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        boolean isCustomer = booking.getUser() != null && callerUserId != null
                && booking.getUser().getUserId().equals(callerUserId);
        if (!isAdmin && !isCustomer) {
            throw new SecurityException("Only the customer who placed this booking can approve or reject time extensions.");
        }

        BookingDurationExtension ext = extensionRepository.findByExtensionIdAndBooking_BookingId(extensionId, bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Extension request not found: " + extensionId));

        if (ext.getStatus() != ExtensionRequestStatus.PENDING) {
            throw new IllegalStateException("Extension request has already been " + ext.getStatus().name().toLowerCase(Locale.ROOT) + ".");
        }

        Instant now = Instant.now();
        if (!approve) {
            ext.setStatus(ExtensionRequestStatus.REJECTED);
            ext.setRejectionReason(rejectionReason != null && !rejectionReason.isBlank() ? rejectionReason.trim() : "Declined by customer");
            ext.setRespondedAt(now);
            ext.setRespondedBy(callerUserId);
            BookingDurationExtension savedRejected = extensionRepository.save(ext);

            recordDomainEventSafely(booking, BookingEventType.EXTENSION_REJECTED, BookingActorType.CUSTOMER, callerUserId);
            broadcastExtensionEvent("EXTENSION_REJECTED", booking, savedRejected);
            notifyWorkerDecision(booking, savedRejected, false);
            return toResponse(savedRejected);
        }

        final Instant proposedEnd = ext.getProposedScheduledEndAt();

        // Re-validate worker availability under lock before confirming customer approval
        Worker worker = booking.getWorker();
        if (worker != null) {
            workerRepository.lockWorkerAcceptance("worker_accept:" + worker.getWorkerId());
            int bufferMins = booking.getWorkerBufferMinutesSnapshot() != null ? booking.getWorkerBufferMinutesSnapshot() : 15;
            Optional<ScheduleConflictException> conflict = workerAvailabilityService.explainWorkerConflict(
                    worker.getWorkerId(), ext.getPreviousScheduledEndAt(), proposedEnd, bufferMins, bookingId);
            if (conflict.isPresent()) {
                throw conflict.get();
            }
        }

        final int updatedDurationMins = ext.getProposedDurationMinutes() != null
                ? ext.getProposedDurationMinutes()
                : ((booking.getDurationMinutes() != null ? booking.getDurationMinutes() : 60) + ext.getAdditionalMinutes());
        int prevExtended = booking.getExtendedDurationMinutes() != null ? booking.getExtendedDurationMinutes() : 0;

        booking.setDurationMinutes(updatedDurationMins);
        booking.setExtendedDurationMinutes(prevExtended + ext.getAdditionalMinutes());
        booking.setScheduledEndAt(proposedEnd);
        booking.setExpectedCompletionAt(proposedEnd);

        BigDecimal currentExtra = booking.getExtraAmount() != null ? booking.getExtraAmount() : BigDecimal.ZERO;
        BigDecimal currentTax = booking.getTaxAmount() != null ? booking.getTaxAmount() : BigDecimal.ZERO;
        BigDecimal currentTotal = booking.getTotalAmount() != null ? booking.getTotalAmount() : BigDecimal.ZERO;
        booking.setExtraAmount(currentExtra.add(ext.getBaseAdditionalAmount()).setScale(2, RoundingMode.HALF_UP));
        booking.setTaxAmount(currentTax.add(ext.getTaxAmount()).setScale(2, RoundingMode.HALF_UP));
        booking.setTotalAmount(currentTotal.add(ext.getTotalAdditionalAmount()).setScale(2, RoundingMode.HALF_UP));

        BigDecimal currentPayout = booking.getWorkerPayoutSnapshot();
        if (currentPayout != null) {
            booking.setWorkerPayoutSnapshot(currentPayout.add(ext.getWorkerPayoutDelta()).setScale(2, RoundingMode.HALF_UP));
        }
        BigDecimal currentCommission = booking.getPlatformCommissionSnapshot();
        if (currentCommission != null) {
            booking.setPlatformCommissionSnapshot(currentCommission.add(ext.getPlatformCommissionDelta()).setScale(2, RoundingMode.HALF_UP));
        }
        final Booking savedBooking = bookingRepository.save(booking);
        final BigDecimal baseAdditional = ext.getBaseAdditionalAmount();

        // Keep slot reservation end window in sync
        if (bookingSlotRepository != null && savedBooking.getSlotId() != null) {
            bookingSlotRepository.findById(savedBooking.getSlotId()).ifPresent(slot -> {
                slot.setEndTimestamp(proposedEnd);
                slot.setEndTime(proposedEnd.atZone(IST_ZONE).toLocalTime());
                bookingSlotRepository.save(slot);
            });
        }

        // Keep immutable pricing details ledger aligned
        if (pricingDetailRepository != null) {
            pricingDetailRepository.findByBooking_BookingId(bookingId).ifPresent(pd -> {
                pd.setAdditionalCharges((pd.getAdditionalCharges() != null ? pd.getAdditionalCharges() : BigDecimal.ZERO)
                        .add(baseAdditional).setScale(2, RoundingMode.HALF_UP));
                pd.setTaxAmount(savedBooking.getTaxAmount());
                pd.setFinalPayableAmount(savedBooking.getTotalAmount());
                pd.setDurationMinutes(updatedDurationMins);
                if (savedBooking.getWorkerPayoutSnapshot() != null) {
                    pd.setWorkerPayoutAmount(savedBooking.getWorkerPayoutSnapshot());
                }
                if (savedBooking.getPlatformCommissionSnapshot() != null) {
                    pd.setPlatformCommissionAmount(savedBooking.getPlatformCommissionSnapshot());
                }
                pricingDetailRepository.save(pd);
            });
        }

        ext.setStatus(ExtensionRequestStatus.APPROVED);
        ext.setRespondedAt(now);
        ext.setRespondedBy(callerUserId);
        BookingDurationExtension savedApproved = extensionRepository.save(ext);

        recordDomainEventSafely(savedBooking, BookingEventType.EXTENSION_APPROVED, BookingActorType.CUSTOMER, callerUserId);
        broadcastExtensionEvent("EXTENSION_APPROVED", savedBooking, savedApproved);
        notifyWorkerDecision(savedBooking, savedApproved, true);
        return toResponse(savedApproved);
    }

    private record ExtensionPricing(
            BigDecimal baseAdditional,
            BigDecimal taxAmount,
            BigDecimal totalAdditional,
            BigDecimal workerPayoutDelta,
            BigDecimal commissionDelta) { }

    private ExtensionPricing computeExtensionPricing(Booking booking, int additionalMins) {
        ServiceEntity service = booking.getService();
        BigDecimal preTaxBase;
        if (service != null) {
            BigDecimal effectiveBase = booking.getBaseAmount() != null && booking.getBaseAmount().compareTo(BigDecimal.ZERO) > 0
                    ? booking.getBaseAmount()
                    : resolutionService.resolveEffectiveBasePrice(service);
            int baseDur = (booking.getConfirmedDurationMinutes() != null && booking.getConfirmedDurationMinutes() > 0)
                    ? booking.getConfirmedDurationMinutes()
                    : resolutionService.resolveEffectiveMinutes(service);
            BigDecimal intervalCharge = resolutionService.calculateExtraDurationCharge(service, effectiveBase, baseDur, additionalMins);
            if (intervalCharge.compareTo(BigDecimal.ZERO) > 0) {
                preTaxBase = intervalCharge;
            } else if (service.getHourlyPrice() != null && service.getHourlyPrice().compareTo(BigDecimal.ZERO) > 0) {
                preTaxBase = service.getHourlyPrice()
                        .multiply(BigDecimal.valueOf(additionalMins))
                        .divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
            } else {
                preTaxBase = effectiveBase
                        .multiply(BigDecimal.valueOf(additionalMins))
                        .divide(BigDecimal.valueOf(Math.max(15, baseDur)), 2, RoundingMode.HALF_UP);
            }
        } else {
            BigDecimal bAmt = booking.getBaseAmount() != null ? booking.getBaseAmount() : BigDecimal.ZERO;
            int dur = booking.getDurationMinutes() != null && booking.getDurationMinutes() > 0 ? booking.getDurationMinutes() : 60;
            preTaxBase = bAmt.multiply(BigDecimal.valueOf(additionalMins))
                    .divide(BigDecimal.valueOf(dur), 2, RoundingMode.HALF_UP);
        }
        preTaxBase = preTaxBase.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);

        BigDecimal gstPct = BigDecimal.ZERO;
        if (service != null && service.getGstPercentage() != null) {
            gstPct = service.getGstPercentage().max(BigDecimal.ZERO);
        } else if (booking.getBaseAmount() != null && booking.getBaseAmount().compareTo(BigDecimal.ZERO) > 0
                && booking.getTaxAmount() != null && booking.getTaxAmount().compareTo(BigDecimal.ZERO) > 0) {
            gstPct = booking.getTaxAmount().multiply(BigDecimal.valueOf(100))
                    .divide(booking.getBaseAmount(), 2, RoundingMode.HALF_UP);
        }
        BigDecimal taxDelta = gstPct.compareTo(BigDecimal.ZERO) > 0
                ? preTaxBase.multiply(gstPct).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        BigDecimal totalDelta = preTaxBase.add(taxDelta).setScale(2, RoundingMode.HALF_UP);

        BigDecimal payoutRatio = new BigDecimal("0.80");
        if (booking.getBaseAmount() != null && booking.getBaseAmount().compareTo(BigDecimal.ZERO) > 0
                && booking.getWorkerPayoutSnapshot() != null) {
            payoutRatio = booking.getWorkerPayoutSnapshot()
                    .divide(booking.getBaseAmount(), 6, RoundingMode.HALF_UP)
                    .min(BigDecimal.ONE)
                    .max(BigDecimal.ZERO);
        }
        BigDecimal payoutDelta = preTaxBase.multiply(payoutRatio).setScale(2, RoundingMode.HALF_UP);
        BigDecimal commDelta = preTaxBase.subtract(payoutDelta).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        return new ExtensionPricing(preTaxBase, taxDelta, totalDelta, payoutDelta, commDelta);
    }

    private void recordDomainEventSafely(Booking booking, BookingEventType eventType, BookingActorType actorType, UUID actorId) {
        try {
            domainEventService.recordEvent(
                    booking,
                    eventType,
                    booking.getStatus(),
                    booking.getStatus(),
                    actorType,
                    actorId);
        } catch (Exception e) {
            logger.warn("Domain event skipped for {}: {}", eventType, e.getMessage());
        }
    }

    private void broadcastExtensionEvent(String eventType, Booking booking, BookingDurationExtension ext) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("type", eventType);
            payload.put("bookingId", booking.getBookingId().toString());
            payload.put("extensionId", ext.getExtensionId().toString());
            payload.put("status", booking.getStatus().name());
            payload.put("extensionStatus", ext.getStatus().name());
            payload.put("additionalMinutes", ext.getAdditionalMinutes());
            payload.put("totalAdditionalAmount", ext.getTotalAdditionalAmount());
            payload.put("workerPayoutDelta", ext.getWorkerPayoutDelta());
            payload.put("durationMinutes", booking.getDurationMinutes());
            payload.put("expectedCompletionAt", booking.getExpectedCompletionAt() != null ? booking.getExpectedCompletionAt().toString() : null);
            payload.put("totalAmount", booking.getTotalAmount());
            payload.put("workerPayout", booking.getWorkerPayoutSnapshot());

            messagingTemplate.convertAndSend("/topic/booking/" + booking.getBookingId(), payload);
            if (booking.getUser() != null) {
                messagingTemplate.convertAndSend("/topic/customer/" + booking.getUser().getUserId() + "/booking", payload);
            }
            if (booking.getWorker() != null) {
                UUID wId = booking.getWorker().getWorkerId();
                messagingTemplate.convertAndSend("/topic/worker/" + wId + "/stream", payload);
                if (booking.getWorker().getUser() != null) {
                    messagingTemplate.convertAndSend("/topic/worker/" + booking.getWorker().getUser().getUserId() + "/booking", payload);
                }
            }
        } catch (Exception e) {
            logger.debug("Extension STOMP broadcast skipped: {}", e.getMessage());
        }
    }

    private void notifyWorkerDecision(Booking booking, BookingDurationExtension ext, boolean approved) {
        if (booking.getWorker() == null || booking.getWorker().getUser() == null) return;
        try {
            String title = approved
                    ? "Additional Time Approved (+" + ext.getAdditionalMinutes() + " mins)"
                    : "Additional Time Declined";
            String msg = approved
                    ? "Customer approved +" + ext.getAdditionalMinutes() + " mins. Updated payout added: +₹" + ext.getWorkerPayoutDelta()
                    : "Customer declined the +" + ext.getAdditionalMinutes() + " min extension request.";
            fcmNotificationService.sendPushNotification(booking.getWorker().getUser().getUserId(), title, msg);
        } catch (Exception ignored) {}
    }

    public static BookingExtensionResponse toResponse(BookingDurationExtension ext) {
        if (ext == null) return null;
        return BookingExtensionResponse.builder()
                .extensionId(ext.getExtensionId())
                .bookingId(ext.getBooking() != null ? ext.getBooking().getBookingId() : null)
                .workerId(ext.getWorker() != null ? ext.getWorker().getWorkerId() : null)
                .additionalMinutes(ext.getAdditionalMinutes())
                .baseAdditionalAmount(ext.getBaseAdditionalAmount())
                .taxAmount(ext.getTaxAmount())
                .totalAdditionalAmount(ext.getTotalAdditionalAmount())
                .workerPayoutDelta(ext.getWorkerPayoutDelta())
                .platformCommissionDelta(ext.getPlatformCommissionDelta())
                .status(ext.getStatus() != null ? ext.getStatus().name() : null)
                .reason(ext.getReason())
                .rejectionReason(ext.getRejectionReason())
                .previousDurationMinutes(ext.getPreviousDurationMinutes())
                .proposedDurationMinutes(ext.getProposedDurationMinutes())
                .previousScheduledEndAt(ext.getPreviousScheduledEndAt())
                .proposedScheduledEndAt(ext.getProposedScheduledEndAt())
                .requestedAt(ext.getRequestedAt())
                .respondedAt(ext.getRespondedAt())
                .build();
    }
}
