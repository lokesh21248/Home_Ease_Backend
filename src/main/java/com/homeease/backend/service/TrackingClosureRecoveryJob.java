package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.repository.BookingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Repairs Redis after a committed arrival/cancellation/completion, without replaying any booking or PIN action. */
@Component
@ConditionalOnProperty(name = "homeease.tracking.reliability.closure-enabled", havingValue = "true")
public class TrackingClosureRecoveryJob {
    private static final Logger log = LoggerFactory.getLogger(TrackingClosureRecoveryJob.class);
    private static final Set<BookingStage> CLOSED = Set.of(BookingStage.ARRIVED, BookingStage.IN_PROGRESS,
            BookingStage.COMPLETED, BookingStage.CANCELLED);
    private static final int BATCH = 25;
    private final BookingRepository bookings;
    private final RedisTemplate<String, String> redis;
    private final ObjectMapper mapper;
    private int page = 1;

    // The persisted DB stage is terminal for travel. Fence ingestion before removing live coordinates.
    // No-op when Redis is already closed and no active coordinates remain. Never extend TTL on every scan.
    static final DefaultRedisScript<Long> REPAIR = new DefaultRedisScript<>("""
            local assignment = redis.call('GET', KEYS[1])
            local session = redis.call('GET', KEYS[2])
            local hasFix = redis.call('EXISTS', KEYS[3], KEYS[4]) > 0
            if not assignment and not session and not hasFix then return 0 end
            local terminal = cjson.decode(ARGV[1])
            local a = nil
            if assignment then
              local ok, value = pcall(cjson.decode, assignment)
              if ok and type(value) == 'table' then a = value end
            end
            local s = nil
            if session then
              local ok, value = pcall(cjson.decode, session)
              if ok and type(value) == 'table' then s = value end
            end
            local sessionStatus = ARGV[2]
            local repairSession = session and (not s or s.trackingActive ~= false)
            if a and a.trackingActive == false and a.status == terminal.status
               and not hasFix and not repairSession then return 0 end
            redis.call('SET', KEYS[1], ARGV[1], 'EX', 14400)
            if s and repairSession then
              s.trackingActive = false
              s.status = sessionStatus
              s.stoppedAt = ARGV[3]
              s.stopReason = terminal.status
              redis.call('SET', KEYS[2], cjson.encode(s), 'EX', 600)
            elseif session and not s then
              redis.call('DEL', KEYS[2])
            end
            redis.call('DEL', KEYS[3], KEYS[4])
            return 1
            """, Long.class);

    public TrackingClosureRecoveryJob(BookingRepository bookings, RedisTemplate<String, String> redis,
                                      ObjectMapper mapper) {
        this.bookings = bookings;
        this.redis = redis;
        this.mapper = mapper;
    }

    @Scheduled(fixedDelayString = "${homeease.tracking.reliability.closure-interval-ms:15000}")
    public void reconcile() {
        // 48h exceeds the existing live/assignment TTL. Rotate through a bounded batch each tick.
        Instant since = Instant.now().minus(Duration.ofHours(48));
        List<Booking> newest = bookings.findRecentTrackingClosures(CLOSED, since, PageRequest.of(0, BATCH));
        // Recent closures get priority after a brief Redis interruption; older rows are swept in bounded pages.
        repairBatch(newest);
        if (newest.size() == BATCH) {
            List<Booking> older = bookings.findRecentTrackingClosures(CLOSED, since, PageRequest.of(page, BATCH));
            page = older.size() < BATCH ? 1 : page + 1;
            repairBatch(older);
        } else {
            page = 1;
        }
    }

    private void repairBatch(List<Booking> batch) {
        for (Booking booking : batch) {
            try {
                repair(booking);
            } catch (Exception e) {
                log.warn("Tracking closure repair deferred for booking {} ({})",
                        booking.getBookingId(), e.getClass().getSimpleName());
            }
        }
    }

    void repair(Booking booking) throws Exception {
        if (!CLOSED.contains(booking.getStatus())) return;
        UUID id = booking.getBookingId();
        String status = booking.getStatus().name();
        String now = Instant.now().toString();
        ObjectNode tombstone = mapper.createObjectNode();
        tombstone.put("bookingId", id.toString());
        tombstone.put("status", status);
        tombstone.put("trackingActive", false);
        tombstone.put("updatedAt", now);
        if (booking.getUser() != null) tombstone.put("customerId", booking.getUser().getUserId().toString());
        if (booking.getWorker() != null) {
            tombstone.put("workerId", booking.getWorker().getWorkerId().toString());
            if (booking.getWorker().getUser() != null)
                tombstone.put("userId", booking.getWorker().getUser().getUserId().toString());
        }
        Long result = redis.execute(REPAIR, List.of("tracking:assignment:" + id, "tracking:session:" + id,
                        "tracking:booking:" + id, "homeease:tracking:" + id + ":location"),
                mapper.writeValueAsString(tombstone),
                booking.getStatus() == BookingStage.ARRIVED || booking.getStatus() == BookingStage.IN_PROGRESS ? "ARRIVED" : "STOPPED",
                now);
        if (Long.valueOf(1).equals(result)) log.info("Reconciled terminal travel tracking for booking {}", id);
    }
}
