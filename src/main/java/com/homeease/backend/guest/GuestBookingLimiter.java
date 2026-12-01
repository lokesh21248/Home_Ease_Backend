package com.homeease.backend.guest;

import com.homeease.backend.repository.BookingRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.UUID;

/**
 * Hourly abuse limits for unverified customers. A guest booking dispatches a real partner without any proof of who
 * asked, so it is limited per guest session, per contact number and per client address. Fails closed: if the counters
 * cannot be read, the booking is refused.
 */
@Component
public class GuestBookingLimiter {

    private static final Logger logger = LoggerFactory.getLogger(GuestBookingLimiter.class);
    private static final DefaultRedisScript<Long> COUNT = new DefaultRedisScript<>(
            "local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('EXPIRE',KEYS[1],3600) end; return n",
            Long.class);

    private final RedisTemplate<String, String> redis;
    private final BookingRepository bookings;
    private final int perSession;
    private final int perPhone;
    private final int perAddress;
    private final int holdsPerAddress;

    public GuestBookingLimiter(RedisTemplate<String, String> redis, BookingRepository bookings,
            @Value("${homeease.guest.limits.bookings-per-session-per-hour:5}") int perSession,
            @Value("${homeease.guest.limits.bookings-per-phone-per-hour:5}") int perPhone,
            @Value("${homeease.guest.limits.bookings-per-ip-per-hour:20}") int perAddress,
            @Value("${homeease.guest.limits.slot-holds-per-ip-per-hour:60}") int holdsPerAddress) {
        this.redis = redis;
        this.bookings = bookings;
        this.perSession = perSession;
        this.perPhone = perPhone;
        this.perAddress = perAddress;
        this.holdsPerAddress = holdsPerAddress;
    }

    /** Call before creating a guest booking. A repeat of an already-created request does not use up quota. */
    public void checkBooking(UUID guestId, String contactPhone, String idempotencyKey) {
        if (idempotencyKey != null && !idempotencyKey.isBlank()
                && bookings.findByIdempotencyKey(idempotencyKey.trim()).isPresent()) {
            return;
        }
        String phone = contactPhone == null ? "" : contactPhone.replaceAll("[^0-9]", "");
        if (phone.length() > 10) {
            phone = phone.substring(phone.length() - 10);
        }
        if (guestId != null) {
            require("session:" + guestId, perSession);
        }
        require("phone:" + phone, perPhone);
        require("ip:" + clientAddress(), perAddress);
    }

    /** Slot holds are open to anonymous callers and consume capacity, so they are limited per client address. */
    public void checkSlotHold() {
        require("hold-ip:" + clientAddress(), holdsPerAddress);
    }

    private void require(String subject, int limit) {
        Long count;
        try {
            count = redis.execute(COUNT, List.of("guest:limit:" + subject));
        } catch (RuntimeException e) {
            logger.warn("Guest rate limit unavailable: {}", e.getClass().getSimpleName());
            count = null;
        }
        if (count == null) {
            throw new GuestLimitException(HttpStatus.SERVICE_UNAVAILABLE, "GUEST_UNAVAILABLE",
                    "Guest booking is temporarily unavailable. Please try again shortly.");
        }
        if (count > limit) {
            throw new GuestLimitException(HttpStatus.TOO_MANY_REQUESTS, "GUEST_RATE_LIMITED",
                    "Too many requests. Please try again later.");
        }
    }

    /** The client address; behind Nginx this relies on server.forward-headers-strategy. */
    private static String clientAddress() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            return request.getRemoteAddr();
        }
        return "unknown";
    }
}
