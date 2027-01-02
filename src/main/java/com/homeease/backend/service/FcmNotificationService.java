package com.homeease.backend.service;

import com.google.api.core.ApiFuture;
import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.AndroidNotification;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.Message;
import com.homeease.backend.model.entity.Notification;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.NotifyStatus;
import com.homeease.backend.repository.NotificationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
public class FcmNotificationService {

    private static final Logger logger = LoggerFactory.getLogger(FcmNotificationService.class);
    private static final long FCM_SEND_TIMEOUT_SECONDS = 5L;

    private final NotificationRepository notificationRepository;
    private final RedisTemplate<String, String> redisTemplate;

    public FcmNotificationService(NotificationRepository notificationRepository) {
        this(notificationRepository, null);
    }

    @Autowired
    public FcmNotificationService(NotificationRepository notificationRepository,
                                  @Autowired(required = false) RedisTemplate<String, String> redisTemplate) {
        this.notificationRepository = notificationRepository;
        this.redisTemplate = redisTemplate;
    }

    public void sendPushNotification(UUID recipientUserId, String title, String body) {
        sendPushNotification(recipientUserId, null, null, title, body, Collections.emptyMap());
    }

    public void sendPushNotification(UUID recipientUserId, String title, String body, Map<String, String> data) {
        sendPushNotification(recipientUserId, null, null, title, body, data);
    }

    /**
     * Dispatches an FCM push notification to the recipient's user topic and registered device token (if any),
     * attaches structured navigation data (e.g. bookingId, bookingType, scheduledDate, scheduledTime),
     * and persists a Notification record with the honest delivery outcome (SENT vs FAILED).
     */
    public boolean sendPushNotification(UUID recipientUserId,
                                        User recipientUser,
                                        Worker recipientWorker,
                                        String title,
                                        String body,
                                        Map<String, String> data) {
        if (recipientUserId == null) {
            return false;
        }

        Map<String, String> payloadData = new LinkedHashMap<>();
        if (data != null) {
            for (Map.Entry<String, String> entry : data.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    payloadData.put(entry.getKey(), entry.getValue());
                }
            }
        }
        payloadData.put("title", title != null ? title : "");
        payloadData.put("body", body != null ? body : "");

        boolean anyDelivered = false;
        try {
            if (!FirebaseApp.getApps().isEmpty()) {
                // High-priority Android notification payload to wake device from Doze mode
                com.google.firebase.messaging.Notification fcmNotif =
                        com.google.firebase.messaging.Notification.builder()
                                .setTitle(title)
                                .setBody(body)
                                .build();

                AndroidConfig androidConfig = AndroidConfig.builder()
                        .setPriority(AndroidConfig.Priority.HIGH)
                        .setNotification(AndroidNotification.builder()
                                .setTitle(title)
                                .setBody(body)
                                .setChannelId("job_alerts")
                                .setPriority(AndroidNotification.Priority.MAX)
                                .setDefaultSound(true)
                                .setDefaultVibrateTimings(true)
                                .build())
                        .build();

                // 1. Send to user topic: user_{userId}
                try {
                    Message topicMessage = Message.builder()
                            .setNotification(fcmNotif)
                            .putAllData(payloadData)
                            .setAndroidConfig(androidConfig)
                            .setTopic("user_" + recipientUserId)
                            .build();

                    ApiFuture<String> topicFuture = FirebaseMessaging.getInstance().sendAsync(topicMessage);
                    String messageId = topicFuture.get(FCM_SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    if (messageId != null && !messageId.isBlank()) {
                        anyDelivered = true;
                        logger.info("FCM push notification dispatched to topic user_{}: {} (msgId={})",
                                recipientUserId, title, messageId);
                    }
                } catch (Exception topicEx) {
                    logger.warn("FCM topic send failed for user_{}: {}", recipientUserId, topicEx.getMessage());
                }

                // 2. Also send directly to device token if stored in Redis (for devices not subscribed to topic)
                if (redisTemplate != null) {
                    try {
                        String deviceToken = redisTemplate.opsForValue().get("fcm_token:" + recipientUserId);
                        if (deviceToken != null && !deviceToken.isBlank() && !deviceToken.startsWith("fcm_mock_token_")) {
                            Message directMessage = Message.builder()
                                    .setNotification(fcmNotif)
                                    .putAllData(payloadData)
                                    .setAndroidConfig(androidConfig)
                                    .setToken(deviceToken)
                                    .build();
                            ApiFuture<String> directFuture = FirebaseMessaging.getInstance().sendAsync(directMessage);
                            String messageId = directFuture.get(FCM_SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                            if (messageId != null && !messageId.isBlank()) {
                                anyDelivered = true;
                                logger.info("FCM direct device push dispatched to user_{} (msgId={})",
                                        recipientUserId, messageId);
                            }
                        }
                    } catch (Exception redisEx) {
                        logger.warn("FCM direct device token push failed for user_{}: {}",
                                recipientUserId, redisEx.getMessage());
                    }
                }
            } else {
                logger.warn("FCM push skipped: FirebaseApp is not initialized (credentials file missing). Recording FAILED status.");
            }
        } catch (Exception e) {
            logger.warn("FCM push notification send error for user_{}: {}", recipientUserId, e.getMessage());
        }

        // Persist notification record linked to the recipient with honest delivery status
        try {
            Notification notification = Notification.builder()
                    .user(recipientUser)
                    .worker(recipientWorker)
                    .title(title)
                    .message(body)
                    .type("PUSH")
                    .scheduledAt(Instant.now())
                    .sentAt(anyDelivered ? Instant.now() : null)
                    .status(anyDelivered ? NotifyStatus.SENT : NotifyStatus.FAILED)
                    .build();
            notificationRepository.save(notification);
        } catch (Exception persistEx) {
            logger.warn("Failed to persist notification row for user_{}: {}", recipientUserId, persistEx.getMessage());
        }

        return anyDelivered;
    }
}
