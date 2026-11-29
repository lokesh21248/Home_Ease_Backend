package com.homeease.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.repository.*;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * Regression for the false "No Partner Nearby": a partner holding a booking for a later slot was treated as busy and
 * dropped from every instant dispatch until that slot was over.
 */
class ScheduledBusyEligibilityTest {

    private BookingAssignmentService svc;
    private BookingRepository bookings;
    private Worker worker;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        bookings = mock(BookingRepository.class);
        svc = new BookingAssignmentService(mock(WorkerRepository.class), mock(WorkerServiceLinkRepository.class),
                bookings, mock(BookingAssignmentRepository.class), mock(ReviewRepository.class),
                mock(NotificationDeliveryRepository.class), mock(RedisTemplate.class),
                mock(FcmNotificationService.class), mock(BookingDomainEventService.class),
                mock(org.springframework.messaging.simp.SimpMessagingTemplate.class), mock(BookingOtpService.class),
                new com.fasterxml.jackson.databind.ObjectMapper(), mock(DispatchAuditLogRepository.class));
        worker = Worker.builder().workerId(UUID.randomUUID()).isOnline(true).isVerified(true)
                .currentLat(12.9716).currentLng(77.5946).lastLocationUpdatedAt(Instant.now())
                .workingPincodes("560001").build();
    }

    private Booking held(BookingStage stage, Duration startsIn) {
        return Booking.builder().bookingId(UUID.randomUUID()).status(stage)
                .scheduledAt(Instant.now().plus(startsIn)).build();
    }

    private boolean eligibleWhileHolding(Booking booking, Map<String, String> reasons) {
        when(bookings.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(eq(worker.getWorkerId()), any()))
                .thenReturn(List.of(booking));
        return svc.isCandidateEligible(worker, null, null, "560001", reasons);
    }

    @Test
    void a_confirmed_slot_tomorrow_does_not_block_instant_work() {
        assertThat(eligibleWhileHolding(held(BookingStage.CONFIRMED, Duration.ofDays(1)), new LinkedHashMap<>()))
                .isTrue();
    }

    @Test
    void an_accepted_slot_next_week_does_not_block_instant_work() {
        assertThat(eligibleWhileHolding(held(BookingStage.ACCEPTED, Duration.ofDays(7)), new LinkedHashMap<>()))
                .isTrue();
    }

    @Test
    void a_slot_due_within_the_lookahead_blocks_instant_work() {
        Map<String, String> reasons = new LinkedHashMap<>();
        assertThat(eligibleWhileHolding(held(BookingStage.CONFIRMED, Duration.ofMinutes(30)), reasons)).isFalse();
        assertThat(reasons).containsEntry(worker.getWorkerId().toString(), "WORKER_BUSY");
    }

    @Test
    void a_job_under_way_blocks_even_if_its_slot_is_hours_ahead() {
        assertThat(eligibleWhileHolding(held(BookingStage.ON_THE_WAY, Duration.ofHours(3)), new LinkedHashMap<>()))
                .isFalse();
    }

    @Test
    void an_accepted_instant_job_still_blocks() {
        assertThat(eligibleWhileHolding(held(BookingStage.ACCEPTED, Duration.ofMinutes(-5)), new LinkedHashMap<>()))
                .isFalse();
    }

    @Test
    void an_abandoned_record_older_than_twelve_hours_is_ignored() {
        assertThat(eligibleWhileHolding(held(BookingStage.ACCEPTED, Duration.ofHours(-13)), new LinkedHashMap<>()))
                .isTrue();
    }

    @Test
    void slot_windows_overlap_only_when_they_intersect() {
        Instant ten = Instant.parse("2030-01-01T10:00:00Z");
        Booking held = Booking.builder().scheduledAt(ten).scheduledEndAt(ten.plusSeconds(3600)).build();
        assertThat(WorkerBusyRules.slotsOverlap(held,
                Booking.builder().scheduledAt(ten.plusSeconds(1800)).build())).isTrue();
        assertThat(WorkerBusyRules.slotsOverlap(held,
                Booking.builder().scheduledAt(ten.plusSeconds(3600)).build())).isFalse();
    }
}
