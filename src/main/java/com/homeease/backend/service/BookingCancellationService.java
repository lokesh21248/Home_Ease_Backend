package com.homeease.backend.service;

import com.homeease.backend.dto.BookingDto.BookingResponse;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.BookingSlot;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingActorType;
import com.homeease.backend.model.enums.BookingEventType;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.BookingSlotRepository;
import com.homeease.backend.repository.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@Service
public class BookingCancellationService {

    private static final Logger logger = LoggerFactory.getLogger(BookingCancellationService.class);

    private final BookingRepository bookingRepository;
    private final BookingSlotRepository slotRepository;
    private final UserRepository userRepository;
    private final BookingNotificationService notificationService;
    private final BookingDomainEventService domainEventService;
    private final RedisTemplate<String, String> redisTemplate;
    private final TrackingService trackingService;

    @Autowired(required = false)
    private WorkerAvailabilityService workerAvailabilityService;

    @Autowired
    public BookingCancellationService(BookingRepository bookingRepository,
                                      BookingSlotRepository slotRepository,
                                      UserRepository userRepository,
                                      BookingNotificationService notificationService,
                                      BookingDomainEventService domainEventService,
                                      RedisTemplate<String, String> redisTemplate,
                                      @Autowired(required = false) TrackingService trackingService) {
        this.bookingRepository = bookingRepository;
        this.slotRepository = slotRepository;
        this.userRepository = userRepository;
        this.notificationService = notificationService;
        this.domainEventService = domainEventService;
        this.redisTemplate = redisTemplate;
        this.trackingService = trackingService;
    }

    public BookingCancellationService(BookingRepository bookingRepository,
                                      BookingSlotRepository slotRepository,
                                      UserRepository userRepository,
                                      BookingNotificationService notificationService,
                                      BookingDomainEventService domainEventService,
                                      RedisTemplate<String, String> redisTemplate) {
        this(bookingRepository, slotRepository, userRepository, notificationService, domainEventService, redisTemplate, null);
    }

    @Transactional
    public BookingResponse cancelBooking(UUID bookingId, UUID callerUserId, String reason) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));

        User caller = userRepository.findById(callerUserId).orElse(null);
        boolean isCustomer = booking.getUser() != null && booking.getUser().getUserId().equals(callerUserId);
        boolean isWorker = booking.getWorker() != null && booking.getWorker().getUser() != null &&
                booking.getWorker().getUser().getUserId().equals(callerUserId);
        boolean isAdmin = caller != null && caller.getRole() == UserRole.ADMIN;

        if (!isCustomer && !isWorker && !isAdmin) {
            throw new SecurityException("User " + callerUserId + " is not authorized to cancel booking " + bookingId);
        }

        if (booking.getStatus() == BookingStage.COMPLETED) {
            throw new IllegalStateException("Completed bookings cannot be cancelled.");
        }
        if (booking.getStatus() == BookingStage.IN_PROGRESS) {
            throw new IllegalStateException("Service is already in progress and cannot be cancelled directly. Please contact support.");
        }
        if (booking.getStatus() == BookingStage.CANCELLED) {
            return mapToResponse(booking); // Idempotent for authorized participants only
        }

        // Scheduled worker cancellation requires a mandatory reason and attempts controlled reassignment
        // to another eligible worker before cancelling so scheduled bookings are never silently left unassigned.
        if (isWorker && booking.getBookingType() == BookingType.SCHEDULED) {
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("A cancellation reason is required when a partner cancels a scheduled booking.");
            }
            Booking reassigned = tryControlledScheduledReassignment(booking, callerUserId, reason.trim());
            if (reassigned != null) {
                return mapToResponse(reassigned);
            }
        }

        String roleLabel = isCustomer ? "Customer" : (isWorker ? "Partner" : "Support Admin");
        BookingActorType actorType = isCustomer ? BookingActorType.CUSTOMER : (isWorker ? BookingActorType.WORKER : BookingActorType.ADMIN);

        BookingStage previousStage = booking.getStatus();
        String cancellationReason = reason != null && !reason.isBlank() ? reason.trim() : "Cancelled by " + roleLabel;
        Instant now = Instant.now();

        try {
            int updated = bookingRepository.directCancelBooking(bookingId, cancellationReason, caller, now);
            if (updated > 0) {
                booking = bookingRepository.findById(bookingId).orElse(booking);
            } else {
                Booking refreshed = bookingRepository.findById(bookingId).orElse(null);
                if (refreshed != null) {
                    if (refreshed.getStatus() == BookingStage.COMPLETED) {
                        throw new IllegalStateException("Completed bookings cannot be cancelled.");
                    }
                    if (refreshed.getStatus() == BookingStage.IN_PROGRESS) {
                        throw new IllegalStateException("Service is already in progress and cannot be cancelled directly. Please contact support.");
                    }
                    if (refreshed.getStatus() == BookingStage.CANCELLED) {
                        return mapToResponse(refreshed);
                    }
                    booking = refreshed;
                }
                booking.setStatus(BookingStage.CANCELLED);
                booking.setCancellationReason(cancellationReason);
                booking.setCancelledBy(caller);
                booking.setCancelledAt(now);
                if (booking.getVersion() == null) {
                    booking.setVersion(0);
                }
                booking = bookingRepository.saveAndFlush(booking);
            }
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            logger.warn("Standard cancellation save hit conflict for booking {}, executing direct atomic update: {}", bookingId, ex.getMessage());
            int retried = bookingRepository.directCancelBooking(bookingId, cancellationReason, caller, now);
            Booking refreshed = bookingRepository.findById(bookingId).orElse(booking);
            if (retried == 0) {
                if (refreshed.getStatus() == BookingStage.COMPLETED) {
                    throw new IllegalStateException("Completed bookings cannot be cancelled.");
                }
                if (refreshed.getStatus() == BookingStage.IN_PROGRESS) {
                    throw new IllegalStateException("Service is already in progress and cannot be cancelled directly. Please contact support.");
                }
                if (refreshed.getStatus() == BookingStage.CANCELLED) {
                    return mapToResponse(refreshed);
                }
                throw new IllegalStateException("Booking cannot be cancelled while in status: " + refreshed.getStatus());
            }
            booking = refreshed;
        }

        // Release slot(s) if booking was scheduled (handles both slotId link and booking_id FK)
        java.util.Set<java.util.UUID> releasedSlotIds = new java.util.HashSet<>();
        if (booking.getSlotId() != null) {
            slotRepository.findById(booking.getSlotId()).ifPresent(slot -> {
                slot.setStatus("CANCELLED");
                slot.setLockedUntil(now);
                slotRepository.save(slot);
                releasedSlotIds.add(slot.getSlotId());
                invalidateSlotCache(slot.getServiceId(), slot.getSlotDate());
            });
        }
        java.util.List<BookingSlot> linkedSlots = slotRepository.findByBooking_BookingId(bookingId);
        if (linkedSlots != null) {
            for (BookingSlot slot : linkedSlots) {
                if (slot != null && !releasedSlotIds.contains(slot.getSlotId())
                        && ("RESERVED".equals(slot.getStatus()) || "CONFIRMED".equals(slot.getStatus()))) {
                    slot.setStatus("CANCELLED");
                    slot.setLockedUntil(now);
                    slotRepository.save(slot);
                    invalidateSlotCache(slot.getServiceId(), slot.getSlotDate());
                }
            }
        }
        // Clean tracking caches in Redis and stop tracking session immediately
        try {
            redisTemplate.delete("tracking:assignment:" + bookingId);
            redisTemplate.delete("tracking:booking:" + bookingId);
            redisTemplate.delete("homeease:tracking:" + bookingId + ":location");
            redisTemplate.delete("homeease:tracking:" + bookingId + ":route");
            redisTemplate.delete("tracking:seq:" + bookingId);
            redisTemplate.delete("tracking:device:" + bookingId);
        } catch (Exception ignored) {}

        if (trackingService != null) {
            try {
                trackingService.stopTracking(bookingId, "CANCELLED");
            } catch (Exception e) {
                logger.warn("Tracking stop on cancel skipped for booking {}: {}", bookingId, e.getMessage());
            }
        }

        // Record domain event
        domainEventService.recordEvent(
                booking,
                BookingEventType.BOOKING_CANCELLED,
                previousStage,
                BookingStage.CANCELLED,
                actorType,
                callerUserId
        );

        // Push notifications & invalidate calendar cache strictly after DB commit
        final Booking cancelledBooking = booking;
        final String finalReason = booking.getCancellationReason();
        runAfterCommit(() -> {
            if (workerAvailabilityService != null) {
                workerAvailabilityService.invalidateCalendarCache();
            }
            notificationService.notifyBookingCancelled(cancelledBooking, finalReason, roleLabel);
        });

        return mapToResponse(booking);
    }

    /**
     * Controlled reassignment when an assigned partner cancels a SCHEDULED booking.
     * Finds another verified, service-qualified, available worker for the exact window.
     * Returns the reassigned booking if a replacement was found, or null to proceed with cancellation.
     */
    private Booking tryControlledScheduledReassignment(Booking booking, UUID callerUserId, String reason) {
        if (workerAvailabilityService == null || booking.getScheduledAt() == null || booking.getWorker() == null) {
            return null;
        }
        UUID cancellingWorkerId = booking.getWorker().getWorkerId();
        UUID serviceId = booking.getService() != null ? booking.getService().getServiceId() : null;
        UUID subServiceId = null;
        Instant start = booking.getScheduledAt();
        Instant end = booking.getScheduledEndAt() != null
                ? booking.getScheduledEndAt()
                : start.plusSeconds(Math.max(1, booking.getDurationMinutes() != null ? booking.getDurationMinutes() : 60) * 60L);
        int bufferMins = booking.getWorkerBufferMinutesSnapshot() != null
                ? booking.getWorkerBufferMinutesSnapshot()
                : workerAvailabilityService.getEffectiveBufferDurationMinutes(serviceId);

        String cleanPin = PincodeUtils.normalize(booking.getServicePincode());
        java.util.List<Worker> eligible = cleanPin != null
                ? workerAvailabilityService.findEligibleWorkersForScheduledSlot(serviceId, subServiceId, cleanPin)
                : workerAvailabilityService.findEligibleWorkersForScheduledSlot(serviceId, subServiceId);
        if (eligible == null || eligible.isEmpty()) {
            return null;
        }

        Worker replacement = null;
        for (Worker candidate : eligible) {
            if (candidate == null || candidate.getWorkerId() == null || candidate.getWorkerId().equals(cancellingWorkerId)) {
                continue;
            }
            if (workerAvailabilityService.isWorkerAvailableForWindow(
                    candidate.getWorkerId(), start, end, bufferMins, booking.getSlotId())) {
                replacement = candidate;
                break;
            }
        }
        if (replacement == null) {
            return null;
        }

        BookingStage previousStage = booking.getStatus();
        Instant now = Instant.now();
        booking.setWorker(replacement);
        booking.setStatus(BookingStage.CONFIRMED);
        booking.setWorkerAssignedAt(now);
        Booking saved = bookingRepository.saveAndFlush(booking);

        // Move linked BookingSlot(s) to the replacement worker so slot conflict protection transfers atomically
        final Worker newWorker = replacement;
        java.util.Set<UUID> movedSlotIds = new java.util.HashSet<>();
        if (saved.getSlotId() != null) {
            slotRepository.findById(saved.getSlotId()).ifPresent(slot -> {
                slot.setWorker(newWorker);
                slot.setStatus("CONFIRMED");
                slotRepository.save(slot);
                movedSlotIds.add(slot.getSlotId());
                invalidateSlotCache(slot.getServiceId(), slot.getSlotDate());
            });
        }
        java.util.List<BookingSlot> linkedSlots = slotRepository.findByBooking_BookingId(saved.getBookingId());
        if (linkedSlots != null) {
            for (BookingSlot slot : linkedSlots) {
                if (slot != null && !movedSlotIds.contains(slot.getSlotId())
                        && ("RESERVED".equals(slot.getStatus()) || "CONFIRMED".equals(slot.getStatus()))) {
                    slot.setWorker(newWorker);
                    slot.setStatus("CONFIRMED");
                    slotRepository.save(slot);
                    invalidateSlotCache(slot.getServiceId(), slot.getSlotDate());
                }
            }
        }

        domainEventService.recordEvent(
                saved,
                BookingEventType.PARTNER_REASSIGNED,
                previousStage,
                BookingStage.CONFIRMED,
                BookingActorType.WORKER,
                callerUserId
        );

        logger.info("SCHEDULED_REASSIGNED: bookingId={}, fromWorker={}, toWorker={}, reason={}",
                saved.getBookingId(), cancellingWorkerId, replacement.getWorkerId(), reason);

        final Booking reassignedBooking = saved;
        runAfterCommit(() -> {
            if (workerAvailabilityService != null) {
                workerAvailabilityService.invalidateCalendarCache();
            }
            notificationService.notifyBookingConfirmed(reassignedBooking);
        });

        return saved;
    }

    private void runAfterCommit(Runnable action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    });
        } else {
            action.run();
        }
    }

    private void invalidateSlotCache(UUID serviceId, java.time.LocalDate date) {
        if (redisTemplate == null || serviceId == null || date == null) return;
        try {
            String pattern = String.format("cache:slots:%s:*:%s*", serviceId, date);
            org.springframework.data.redis.core.ScanOptions opts =
                    org.springframework.data.redis.core.ScanOptions.scanOptions().match(pattern).count(100).build();
            java.util.Set<String> keys = new java.util.LinkedHashSet<>();
            try (org.springframework.data.redis.core.Cursor<String> cursor = redisTemplate.scan(opts)) {
                if (cursor != null) {
                    while (cursor.hasNext()) keys.add(cursor.next());
                }
            }
            if (!keys.isEmpty()) redisTemplate.delete(keys);
        } catch (Exception ignored) {}
    }

    public BookingResponse mapToResponse(Booking b) {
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
                .serviceName(b.getService() != null ? b.getService().getName() : null)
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
                .build();
    }
}

