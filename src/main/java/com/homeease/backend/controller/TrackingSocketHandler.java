package com.homeease.backend.controller;

import com.homeease.backend.dto.TrackingDto.LocationUpdateResult;
import com.homeease.backend.dto.WorkerDto.LocationUpdateRequest;
import com.homeease.backend.service.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Controller;

import java.util.UUID;

@Controller
public class TrackingSocketHandler {

    private static final Logger logger = LoggerFactory.getLogger(TrackingSocketHandler.class);

    private final TrackingService trackingService;
    private final SimpMessagingTemplate messagingTemplate;

    @Autowired
    public TrackingSocketHandler(TrackingService trackingService, SimpMessagingTemplate messagingTemplate) {
        this.trackingService = trackingService;
        this.messagingTemplate = messagingTemplate;
    }

    /**
     * STOMP Destination: /app/track/{bookingId}
     * Broadcasts to: /topic/track/{bookingId}
     */
    @MessageMapping("/track/{bookingId}")
    public void processLocationStream(
            @DestinationVariable("bookingId") String bookingIdStr,
            @Payload LocationUpdateRequest locationPayload,
            SimpMessageHeaderAccessor headers) {

        UUID bookingId;
        try {
            bookingId = UUID.fromString(bookingIdStr.trim());
        } catch (Exception e) {
            logger.warn("Invalid bookingId in STOMP track: {}", bookingIdStr);
            return;
        }

        // Identity comes from the signed token presented at CONNECT, never from the message.
        UUID workerUserId = signedInUser(headers);
        if (workerUserId == null) {
            return;
        }

        LocationUpdateResult result = trackingService.updateWorkerLocation(bookingId, workerUserId, locationPayload);
        if (!result.isSuccess()) {
            logger.debug("STOMP location stream ignored for booking {}: {}", bookingId, result.getMessage());
        }
    }

    /**
     * STOMP Destination: /app/tracking/update
     * Handles coordinate payloads with embedded bookingId.
     */
    @MessageMapping("/tracking/update")
    public void processGeneralTrackingStream(@Payload LocationUpdateRequest locationPayload,
                                             SimpMessageHeaderAccessor headers) {
        if (locationPayload.getBookingId() == null || locationPayload.getBookingId().isBlank()) {
            return;
        }

        UUID bookingId;
        try {
            bookingId = UUID.fromString(locationPayload.getBookingId().trim());
        } catch (Exception e) {
            return;
        }

        UUID workerUserId = signedInUser(headers);
        if (workerUserId == null) {
            return;
        }

        trackingService.updateWorkerLocation(bookingId, workerUserId, locationPayload);
    }

    /**
     * WebSocket Reconnection Snapshot Recovery:
     * Immediately pushes the latest known tracking position to the booking tracking topics
     * when a reconnected verified participant requests a snapshot.
     */
    @MessageMapping({ "/tracking/{bookingId}/snapshot", "/track/{bookingId}/snapshot" })
    public void requestSnapshot(
            @DestinationVariable("bookingId") String bookingIdStr,
            SimpMessageHeaderAccessor headers) {
        if (signedInUser(headers) == null) {
            return;
        }
        UUID bookingId;
        try {
            bookingId = UUID.fromString(bookingIdStr.trim());
        } catch (Exception e) {
            return;
        }
        var latest = trackingService.getLatestLocation(bookingId);
        if (latest != null && Boolean.TRUE.equals(latest.getFound())
                && Boolean.TRUE.equals(latest.getTrackingActive())
                && !"SCHEDULED_NO_TRACKING".equalsIgnoreCase(latest.getStatus())) {
            messagingTemplate.convertAndSend("/topic/tracking/" + bookingId, latest);
            messagingTemplate.convertAndSend("/topic/track/" + bookingId, latest);
        }
    }

    private static UUID signedInUser(SimpMessageHeaderAccessor headers) {
        Object user = headers == null || headers.getSessionAttributes() == null ? null
                : headers.getSessionAttributes()
                        .get(com.homeease.backend.config.BookingTopicSecurityInterceptor.ATTR_USER);
        return user instanceof UUID id ? id : null;
    }
}
