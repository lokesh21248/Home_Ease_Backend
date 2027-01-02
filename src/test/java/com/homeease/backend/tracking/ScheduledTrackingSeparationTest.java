package com.homeease.backend.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.homeease.backend.config.BookingTopicSecurityInterceptor;
import com.homeease.backend.exception.TrackingApiException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.BookingAssignmentRepository;
import com.homeease.backend.repository.BookingLocationHistoryRepository;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.ReassignmentTriggerLogRepository;
import com.homeease.backend.routing.BookingRouteContextLoader;
import com.homeease.backend.routing.RouteContext;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.security.VerifiedCaller;
import com.homeease.backend.service.BookingAssignmentService;
import com.homeease.backend.service.BookingDomainEventService;
import com.homeease.backend.service.BookingOtpService;
import com.homeease.backend.service.ReassignmentService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

class ScheduledTrackingSeparationTest {

    static final double DEST_LAT = 17.4486;
    static final double DEST_LNG = 78.3908;
    static final long NOW = 1_800_000_000_000L;

    @Test
    @DisplayName("ArrivalProximityGuard allows SCHEDULED arrival without GPS fix while still requiring GPS for INSTANT")
    void arrivalProximityGuardSeparatesScheduledFromInstant() {
        LatestFixReader fixReader = mock(LatestFixReader.class);
        when(fixReader.read(any())).thenReturn(Optional.empty());
        ArrivalProximityGuard guard = new ArrivalProximityGuard(
                fixReader, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC), true, 200.0, 120);

        Booking scheduled = Booking.builder()
                .bookingId(UUID.randomUUID())
                .bookingType(BookingType.SCHEDULED)
                .status(BookingStage.CONFIRMED)
                .userLat(DEST_LAT)
                .userLng(DEST_LNG)
                .build();
        assertThatCode(() -> guard.checkManualArrival(scheduled)).doesNotThrowAnyException();
        verifyNoInteractions(fixReader);

        Booking instant = Booking.builder()
                .bookingId(UUID.randomUUID())
                .bookingType(BookingType.INSTANT)
                .status(BookingStage.ON_THE_WAY)
                .userLat(DEST_LAT)
                .userLng(DEST_LNG)
                .build();
        assertThatThrownBy(() -> guard.checkManualArrival(instant))
                .isInstanceOf(TrackingApiException.class)
                .extracting(e -> ((TrackingApiException) e).getCode())
                .isEqualTo(TrackingApiException.Code.LOCATION_REQUIRED);
    }

    @Test
    @DisplayName("ReassignmentService skips T-30 NO_TRAVEL and STALE_GPS for SCHEDULED bookings")
    void reassignmentCronSkipsScheduledBookings() {
        BookingRepository bookingRepo = mock(BookingRepository.class);
        BookingAssignmentRepository assignRepo = mock(BookingAssignmentRepository.class);
        ReassignmentTriggerLogRepository logRepo = mock(ReassignmentTriggerLogRepository.class);
        BookingAssignmentService assignSvc = mock(BookingAssignmentService.class);
        BookingDomainEventService domainEvents = mock(BookingDomainEventService.class);

        Worker worker = new Worker();
        worker.setWorkerId(UUID.randomUUID());
        worker.setLastLocationUpdatedAt(Instant.now().minus(60, ChronoUnit.MINUTES));

        Booking scheduledConfirmed = Booking.builder()
                .bookingId(UUID.randomUUID())
                .bookingType(BookingType.SCHEDULED)
                .status(BookingStage.CONFIRMED)
                .scheduledAt(Instant.now().plus(10, ChronoUnit.MINUTES))
                .worker(worker)
                .build();

        Booking scheduledOnWay = Booking.builder()
                .bookingId(UUID.randomUUID())
                .bookingType(BookingType.SCHEDULED)
                .status(BookingStage.ON_THE_WAY)
                .worker(worker)
                .build();

        when(bookingRepo.findByStatus(BookingStage.CONFIRMED)).thenReturn(List.of(scheduledConfirmed));
        when(bookingRepo.findByStatus(BookingStage.ON_THE_WAY)).thenReturn(List.of(scheduledOnWay));

        ReassignmentService svc = new ReassignmentService(
                bookingRepo, assignRepo, logRepo, assignSvc, domainEvents);
        svc.scanAndTriggerAutomatedReassignments();

        verify(bookingRepo, never()).findByIdForUpdate(any());
        verify(assignSvc, never()).clearTrackingStateForReassignment(any());
        verify(assignSvc, never()).dispatchInstantBookingById(any(), any());
    }

    @Test
    @DisplayName("BookingTopicSecurityInterceptor blocks /topic/tracking/* and /app/track/* for SCHEDULED but allows /topic/booking/* and INSTANT tracking")
    void stompSecurityBlocksLiveTrackingForScheduledAndAllowsInstant() {
        UUID scheduledId = UUID.randomUUID();
        UUID instantId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID workerUserId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();

        BookingRouteContextLoader loader = mock(BookingRouteContextLoader.class);
        when(loader.load(scheduledId)).thenReturn(Optional.of(new RouteContext(
                scheduledId, BookingStage.CONFIRMED,
                customerId, workerUserId, workerId, DEST_LAT, DEST_LNG, BookingType.SCHEDULED)));
        when(loader.load(instantId)).thenReturn(Optional.of(new RouteContext(
                instantId, BookingStage.ON_THE_WAY,
                customerId, workerUserId, workerId, DEST_LAT, DEST_LNG, BookingType.INSTANT)));

        @SuppressWarnings("unchecked")
        ObjectProvider<JwtService> jwtProvider = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<BookingRouteContextLoader> loaderProvider = mock(ObjectProvider.class);
        when(loaderProvider.getObject()).thenReturn(loader);

        BookingTopicSecurityInterceptor interceptor = new BookingTopicSecurityInterceptor(jwtProvider, loaderProvider);
        MessageChannel channel = mock(MessageChannel.class);

        // Customer cannot subscribe to /topic/tracking/{scheduledId} or /topic/track/{scheduledId}
        assertThatThrownBy(() -> interceptor.preSend(
                stompMessage(StompCommand.SUBSCRIBE, "/topic/tracking/" + scheduledId, customerId, false), channel))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("scheduled");
        assertThatThrownBy(() -> interceptor.preSend(
                stompMessage(StompCommand.SUBSCRIBE, "/topic/track/" + scheduledId, customerId, true), channel))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("scheduled");

        // Worker cannot SEND to /app/track/{scheduledId}
        assertThatThrownBy(() -> interceptor.preSend(
                stompMessage(StompCommand.SEND, "/app/track/" + scheduledId, workerUserId, false), channel))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("scheduled");

        // Customer CAN still subscribe to /topic/booking/{scheduledId} for status updates (arrival/completion)
        assertThatCode(() -> interceptor.preSend(
                stompMessage(StompCommand.SUBSCRIBE, "/topic/booking/" + scheduledId, customerId, false), channel))
                .doesNotThrowAnyException();

        // INSTANT booking live tracking subscription remains 100% allowed
        assertThatCode(() -> interceptor.preSend(
                stompMessage(StompCommand.SUBSCRIBE, "/topic/tracking/" + instantId, customerId, false), channel))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("TrackingSnapshotService returns disabled snapshot (null poll intervals) and empty disabled history for SCHEDULED")
    void snapshotAndHistoryDisabledForScheduled() {
        UUID bookingId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID workerUserId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();

        TrackingBookingLoader factsLoader = mock(TrackingBookingLoader.class);
        LatestFixReader fixReader = mock(LatestFixReader.class);
        DeviceStatusStore deviceStatus = mock(DeviceStatusStore.class);
        BookingLocationHistoryRepository historyRepo = mock(BookingLocationHistoryRepository.class);
        BookingOtpService otpService = mock(BookingOtpService.class);

        TrackingBookingLoader.BookingFacts facts = new TrackingBookingLoader.BookingFacts(
                bookingId, BookingStage.CONFIRMED,
                customerId, workerUserId, workerId,
                "Partner", "9999999999", null, 4.9, 10, "AC Service",
                DEST_LAT, DEST_LNG, BookingType.SCHEDULED);
        when(factsLoader.load(bookingId)).thenReturn(Optional.of(facts));

        TrackingSnapshotService svc = new TrackingSnapshotService(
                factsLoader, fixReader, deviceStatus, otpService, historyRepo,
                new TrackingPhaseResolver(30_000L, 150),
                Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));

        VerifiedCaller caller = new VerifiedCaller(customerId, UserRole.CUSTOMER);
        Map<String, Object> snap = svc.snapshot(bookingId, caller);
        assertThat(snap.get("trackingDisabled")).isEqualTo(true);
        assertThat(snap.get("live")).isEqualTo(false);
        assertThat(snap.get("workerLocation")).isNull();
        assertThat(snap.get("recommendedPollIntervalMs")).isNull();
        assertThat(snap.get("recommendedUploadIntervalMs")).isNull();
        verifyNoInteractions(fixReader, deviceStatus);

        Map<String, Object> hist = svc.history(bookingId, caller, 100);
        assertThat(hist.get("trackingDisabled")).isEqualTo(true);
        assertThat(hist.get("count")).isEqualTo(0);
        assertThat((List<?>) hist.get("points")).isEmpty();
        verifyNoInteractions(historyRepo);
    }

    private static Message<byte[]> stompMessage(StompCommand cmd, String destination, UUID userId, boolean admin) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(cmd);
        accessor.setDestination(destination);
        Map<String, Object> attrs = new HashMap<>();
        attrs.put(BookingTopicSecurityInterceptor.ATTR_USER, userId);
        if (admin) {
            attrs.put("booking.verifiedAdmin", true);
        }
        accessor.setSessionAttributes(attrs);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }
}
