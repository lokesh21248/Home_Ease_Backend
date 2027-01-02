package com.homeease.backend.service;

import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.Worker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;

@Service
public class BookingNotificationService {

    private static final Logger logger = LoggerFactory.getLogger(BookingNotificationService.class);
    private static final ZoneId IST_ZONE = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("dd MMM yyyy, hh:mm a");
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("hh:mm a");
    private static final long CONFIRM_DEDUP_WINDOW_MS = 60_000L;

    private final java.util.concurrent.ConcurrentHashMap<String, Long> recentConfirmNotifications =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final FcmNotificationService fcmNotificationService;
    private final SimpMessagingTemplate messagingTemplate;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public BookingNotificationService(FcmNotificationService fcmNotificationService,
                                      SimpMessagingTemplate messagingTemplate) {
        this.fcmNotificationService = fcmNotificationService;
        this.messagingTemplate = messagingTemplate;
    }

    private Map<String, Object> buildWorkerBookingPayload(Booking booking, String eventType) {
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
        payload.put("type", eventType);
        payload.put("bookingId", booking.getBookingId().toString());
        if (booking.getService() != null && booking.getService().getServiceId() != null) {
            payload.put("serviceId", booking.getService().getServiceId().toString());
        }
        payload.put("serviceName", serviceName);
        payload.put("subServiceName", serviceName);
        payload.put("bookingType", booking.getBookingType() != null ? booking.getBookingType().name() : "INSTANT");
        payload.put("totalAmount", booking.getTotalAmount());
        if (booking.getWorkerPayoutSnapshot() != null) {
            payload.put("workerPayout", booking.getWorkerPayoutSnapshot());
        }
        if (booking.getDurationMinutes() != null) {
            payload.put("durationMinutes", booking.getDurationMinutes());
        }
        if (booking.getConfirmedDurationMinutes() != null) {
            payload.put("confirmedDurationMinutes", booking.getConfirmedDurationMinutes());
        }
        if (booking.getWorkerBufferMinutesSnapshot() != null) {
            payload.put("workerBufferMinutes", booking.getWorkerBufferMinutesSnapshot());
        }
        if (booking.getExpectedCompletionAt() != null) {
            payload.put("expectedCompletionAt", booking.getExpectedCompletionAt().toString());
        }
        // How the customer chose to pay (COD / UPI / CARD / NET_BANKING), so the partner is told what to collect
        // instead of the app guessing "Online Payment".
        if (booking.getPaymentMethod() != null) {
            payload.put("paymentMethod", booking.getPaymentMethod().name());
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
        payload.put("status", booking.getStatus() != null ? booking.getStatus().name() : "REQUESTED");
        if (booking.getWorker() != null && booking.getWorker().getWorkerId() != null) {
            payload.put("workerId", booking.getWorker().getWorkerId().toString());
        }
        if (booking.getScheduledAt() != null) {
            var zdt = booking.getScheduledAt().atZone(IST_ZONE);
            payload.put("scheduledAt", booking.getScheduledAt().toString());
            payload.put("scheduledDate", DATE_FORMATTER.format(zdt));
            payload.put("scheduledTime", TIME_FORMATTER.format(zdt));
        }
        if (booking.getScheduledEndAt() != null) {
            payload.put("scheduledEndAt", booking.getScheduledEndAt().toString());
        }
        if (booking.getCreatedAt() != null) {
            payload.put("createdAt", booking.getCreatedAt().toString());
        }
        return payload;
    }

    public void notifyNewBookingRequest(Worker candidate, Booking booking) {
        if (candidate == null || candidate.getUser() == null) return;
        String serviceName = booking.getService() != null ? booking.getService().getName() : "Home Service";
        String typeLabel = "INSTANT".equalsIgnoreCase(booking.getBookingType().name()) ? "Instant Job" : "Scheduled Job";

        String title = "New " + typeLabel + " Alert!";
        String body = "Customer requested " + serviceName + " near your area. Tap to accept now!";

        fcmNotificationService.sendPushNotification(candidate.getUser().getUserId(), title, body);

        // Also broadcast WebSocket event for real-time mobile app push
        try {
            Map<String, Object> payload = buildWorkerBookingPayload(booking, "NEW_JOB_REQUEST");

            // Broadcast on workerId channel
            messagingTemplate.convertAndSend("/topic/worker/" + candidate.getWorkerId() + "/requests", payload);

            // Also broadcast on userId channel for client flexibility
            if (candidate.getUser() != null && candidate.getUser().getUserId() != null) {
                messagingTemplate.convertAndSend("/topic/worker/" + candidate.getUser().getUserId() + "/requests", payload);
            }
        } catch (Exception e) {
            logger.debug("WebSocket broadcast skipped: {}", e.getMessage());
        }
    }

    public void notifyWorkerAccepted(Booking booking) {
        if (booking.getUser() == null) return;
        String workerName = booking.getWorker() != null && booking.getWorker().getUser() != null
                ? booking.getWorker().getUser().getFullName() : "Professional";

        String title = "Partner Assigned!";
        // The start PIN is issued when the partner arrives; it is not known (and must not be promised) now.
        String body = workerName + " accepted your request. Your 4-digit start PIN appears in the app when your partner arrives.";

        fcmNotificationService.sendPushNotification(booking.getUser().getUserId(), title, body);

        // Broadcast to customer booking channel
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("type", "WORKER_ACCEPTED");
            payload.put("bookingId", booking.getBookingId().toString());
            payload.put("workerName", workerName);
            payload.put("workerPhone", booking.getWorker() != null && booking.getWorker().getUser() != null
                    ? booking.getWorker().getUser().getPhoneNumber() : "");
            // No PIN on the shared booking topic.
            payload.put("status", booking.getStatus().name());
            messagingTemplate.convertAndSend("/topic/booking/" + booking.getBookingId(), payload);
        } catch (Exception e) {
            logger.debug("WebSocket broadcast skipped: {}", e.getMessage());
        }
    }

    private Map<String, String> buildFcmBookingData(Booking booking, String eventType) {
        Map<String, String> data = new HashMap<>();
        if (eventType != null) data.put("type", eventType);
        if (booking.getBookingId() != null) data.put("bookingId", booking.getBookingId().toString());
        if (booking.getBookingType() != null) data.put("bookingType", booking.getBookingType().name());
        if (booking.getService() != null && booking.getService().getName() != null) {
            data.put("serviceName", booking.getService().getName());
        }
        if (booking.getStatus() != null) data.put("status", booking.getStatus().name());
        if (booking.getScheduledAt() != null) {
            var zdt = booking.getScheduledAt().atZone(IST_ZONE);
            data.put("scheduledAt", booking.getScheduledAt().toString());
            data.put("scheduledDate", DATE_FORMATTER.format(zdt));
            data.put("scheduledTime", TIME_FORMATTER.format(zdt));
        }
        return data;
    }

    private boolean isDuplicateConfirmation(java.util.UUID bookingId, java.util.UUID workerId) {
        if (bookingId == null) return false;
        long now = System.currentTimeMillis();
        recentConfirmNotifications.entrySet().removeIf(e -> now - e.getValue() > CONFIRM_DEDUP_WINDOW_MS);
        String key = bookingId + ":" + (workerId != null ? workerId : "NONE");
        Long prev = recentConfirmNotifications.putIfAbsent(key, now);
        return prev != null && (now - prev) <= CONFIRM_DEDUP_WINDOW_MS;
    }

    public void notifyBookingConfirmed(Booking booking) {
        if (booking == null || booking.getUser() == null) return;
        final java.util.UUID bookingId = booking.getBookingId();
        final Worker assignedWorker = booking.getWorker();
        final java.util.UUID workerId = assignedWorker != null ? assignedWorker.getWorkerId() : null;
        final java.util.UUID workerUserId = (assignedWorker != null && assignedWorker.getUser() != null)
                ? assignedWorker.getUser().getUserId() : null;
        final var customerUser = booking.getUser();
        final java.util.UUID customerUserId = customerUser.getUserId();

        String timeStr = booking.getScheduledAt() != null
                ? DATE_TIME_FORMATTER.format(booking.getScheduledAt().atZone(IST_ZONE))
                : "soon";
        String serviceName = booking.getServiceNameSnapshot() != null
                ? booking.getServiceNameSnapshot()
                : (booking.getService() != null ? booking.getService().getName() : "Home Service");

        String customerTitle = "Booking Confirmed!";
        String customerBody = "Your scheduled service is confirmed for " + timeStr + ". Your 4-digit start PIN appears in the app when your partner arrives.";
        String workerTitle = "Scheduled Booking Confirmed";
        String workerBody = "New scheduled job: " + serviceName + " on " + timeStr + ".";

        Map<String, String> fcmData = buildFcmBookingData(booking, "SCHEDULED_BOOKING_CONFIRMED");
        Map<String, Object> wsPayload = buildWorkerBookingPayload(booking, "SCHEDULED_BOOKING_CONFIRMED");

        // Send BOTH FCM push and STOMP WebSocket strictly after DB transaction commits so workers never receive
        // phantom notifications for rolled-back bookings.
        AfterCommit.run(transactionManager, "scheduled booking notifications " + bookingId, () -> {
            if (isDuplicateConfirmation(bookingId, workerId)) {
                logger.debug("Skipping duplicate SCHEDULED_BOOKING_CONFIRMED notification for booking={} worker={}",
                        bookingId, workerId);
                return;
            }
            try {
                fcmNotificationService.sendPushNotification(customerUserId, customerUser, null, customerTitle, customerBody, fcmData);
            } catch (Exception e) {
                logger.warn("Customer FCM notification failed for scheduled booking {}: {}", bookingId, e.getMessage());
            }

            if (assignedWorker != null && workerUserId != null) {
                try {
                    fcmNotificationService.sendPushNotification(workerUserId, assignedWorker.getUser(), assignedWorker, workerTitle, workerBody, fcmData);
                } catch (Exception e) {
                    logger.warn("Worker FCM notification failed for scheduled booking {}: {}", bookingId, e.getMessage());
                }

                try {
                    if (workerId != null) {
                        messagingTemplate.convertAndSend("/topic/worker/" + workerId + "/requests", wsPayload);
                        messagingTemplate.convertAndSend("/topic/worker/" + workerId + "/stream", wsPayload);
                        messagingTemplate.convertAndSend("/topic/workers/" + workerId + "/bookings", wsPayload);
                    }
                    messagingTemplate.convertAndSend("/topic/worker/" + workerUserId + "/requests", wsPayload);
                    messagingTemplate.convertAndSend("/topic/worker/" + workerUserId + "/stream", wsPayload);
                } catch (Exception e) {
                    logger.warn("Scheduled WebSocket broadcast failed for booking {}: {}", bookingId, e.getMessage());
                }
            }
        });
    }

    public void notifyWorkerRejected(Worker worker, Booking booking) {
        if (worker == null || worker.getUser() == null) return;
        fcmNotificationService.sendPushNotification(
                worker.getUser().getUserId(),
                "Job Rejected",
                "Job request rejected. Account temporarily locked for 1 hour."
        );
    }

    public void notifyUpcomingBookingReminder(Booking booking) {
        if (booking.getUser() == null) return;
        String timeStr = booking.getScheduledAt() != null
                ? DATE_TIME_FORMATTER.format(booking.getScheduledAt().atZone(IST_ZONE))
                : "shortly";

        fcmNotificationService.sendPushNotification(
                booking.getUser().getUserId(),
                "Upcoming Service Reminder",
                "Your scheduled service is coming up at " + timeStr + "."
        );

        if (booking.getWorker() != null && booking.getWorker().getUser() != null) {
            fcmNotificationService.sendPushNotification(
                    booking.getWorker().getUser().getUserId(),
                    "Upcoming Job Reminder",
                    "Your scheduled job starts at " + timeStr + ". Please arrive on time."
            );
        }
    }

    public void notifyBookingCancelled(Booking booking, String reason, String cancelledByRole) {
        String title = "Booking Cancelled";
        String body = "Booking #" + booking.getBookingId().toString().substring(0, 8) +
                " was cancelled by " + cancelledByRole + ". Reason: " + (reason != null ? reason : "Not specified");

        if (booking.getUser() != null) {
            fcmNotificationService.sendPushNotification(booking.getUser().getUserId(), title, body);
        }
        if (booking.getWorker() != null && booking.getWorker().getUser() != null) {
            fcmNotificationService.sendPushNotification(booking.getWorker().getUser().getUserId(), title, body);
        }

        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("type", "BOOKING_CANCELLED");
            payload.put("bookingId", booking.getBookingId().toString());
            payload.put("status", "CANCELLED");
            payload.put("reason", reason);
            messagingTemplate.convertAndSend("/topic/booking/" + booking.getBookingId(), payload);
        } catch (Exception e) {
            logger.debug("WebSocket broadcast skipped: {}", e.getMessage());
        }
    }

    public void notifyBookingRescheduled(Booking booking, Instant oldScheduledAt, String reason) {
        String newTimeStr = booking.getScheduledAt() != null
                ? DATE_TIME_FORMATTER.format(booking.getScheduledAt().atZone(IST_ZONE))
                : "updated time";

        String title = "Booking Rescheduled";
        String body = "Your booking #" + booking.getBookingId().toString().substring(0, 8) +
                " has been rescheduled to " + newTimeStr + ". Reason: " + (reason != null ? reason : "Schedule adjustment");

        if (booking.getUser() != null) {
            fcmNotificationService.sendPushNotification(booking.getUser().getUserId(), title, body);
        }
        if (booking.getWorker() != null && booking.getWorker().getUser() != null) {
            fcmNotificationService.sendPushNotification(
                    booking.getWorker().getUser().getUserId(),
                    "Job Rescheduled",
                    "Assigned booking #" + booking.getBookingId().toString().substring(0, 8) + " moved to " + newTimeStr
            );
        }

        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("type", "BOOKING_RESCHEDULED");
            payload.put("bookingId", booking.getBookingId().toString());
            payload.put("newScheduledAt", booking.getScheduledAt().toString());
            payload.put("reason", reason);
            messagingTemplate.convertAndSend("/topic/booking/" + booking.getBookingId(), payload);
        } catch (Exception e) {
            logger.debug("WebSocket broadcast skipped: {}", e.getMessage());
        }
    }

    public void notifyWorkerReassigned(Booking booking, Worker oldWorker, String reason) {
        if (booking == null) return;
        final java.util.UUID bookingId = booking.getBookingId();
        final Worker newWorker = booking.getWorker();
        String workerName = newWorker != null && newWorker.getUser() != null
                ? newWorker.getUser().getFullName() : "a new service professional";

        String title = "Service Partner Updated";
        String body = "Your booking has been reassigned to " + workerName + ". Reason: " + (reason != null ? reason : "Partner reassignment");
        Map<String, String> fcmData = buildFcmBookingData(booking, "WORKER_REASSIGNED");
        Map<String, Object> newWorkerWsPayload = buildWorkerBookingPayload(booking, "SCHEDULED_BOOKING_CONFIRMED");
        newWorkerWsPayload.put("reassigned", true);

        Map<String, Object> bookingPayload = new HashMap<>();
        bookingPayload.put("type", "WORKER_REASSIGNED");
        bookingPayload.put("bookingId", bookingId.toString());
        bookingPayload.put("workerId", newWorker != null ? newWorker.getWorkerId().toString() : null);
        bookingPayload.put("workerName", workerName);

        AfterCommit.run(transactionManager, "worker reassigned notifications " + bookingId, () -> {
            if (booking.getUser() != null) {
                try {
                    fcmNotificationService.sendPushNotification(booking.getUser().getUserId(), booking.getUser(), null, title, body, fcmData);
                } catch (Exception e) {
                    logger.warn("Customer reassign FCM failed for {}: {}", bookingId, e.getMessage());
                }
            }
            if (oldWorker != null && oldWorker.getUser() != null) {
                try {
                    fcmNotificationService.sendPushNotification(
                            oldWorker.getUser().getUserId(),
                            oldWorker.getUser(),
                            oldWorker,
                            "Job Reassigned",
                            "Booking #" + bookingId.toString().substring(0, 8) + " has been reassigned to another partner.",
                            fcmData
                    );
                } catch (Exception e) {
                    logger.warn("Old worker reassign FCM failed for {}: {}", bookingId, e.getMessage());
                }
            }
            if (newWorker != null && newWorker.getUser() != null) {
                try {
                    fcmNotificationService.sendPushNotification(
                            newWorker.getUser().getUserId(),
                            newWorker.getUser(),
                            newWorker,
                            "New Job Assigned",
                            "You have been assigned to booking #" + bookingId.toString().substring(0, 8) + ".",
                            buildFcmBookingData(booking, "SCHEDULED_BOOKING_CONFIRMED")
                    );
                } catch (Exception e) {
                    logger.warn("New worker reassign FCM failed for {}: {}", bookingId, e.getMessage());
                }
                try {
                    if (newWorker.getWorkerId() != null) {
                        messagingTemplate.convertAndSend("/topic/worker/" + newWorker.getWorkerId() + "/requests", newWorkerWsPayload);
                        messagingTemplate.convertAndSend("/topic/worker/" + newWorker.getWorkerId() + "/stream", newWorkerWsPayload);
                        messagingTemplate.convertAndSend("/topic/workers/" + newWorker.getWorkerId() + "/bookings", newWorkerWsPayload);
                    }
                    messagingTemplate.convertAndSend("/topic/worker/" + newWorker.getUser().getUserId() + "/requests", newWorkerWsPayload);
                    messagingTemplate.convertAndSend("/topic/worker/" + newWorker.getUser().getUserId() + "/stream", newWorkerWsPayload);
                } catch (Exception e) {
                    logger.warn("New worker reassign WS broadcast failed for {}: {}", bookingId, e.getMessage());
                }
            }
            try {
                messagingTemplate.convertAndSend("/topic/booking/" + bookingId, bookingPayload);
            } catch (Exception e) {
                logger.debug("WebSocket broadcast skipped: {}", e.getMessage());
            }
        });
    }
}

