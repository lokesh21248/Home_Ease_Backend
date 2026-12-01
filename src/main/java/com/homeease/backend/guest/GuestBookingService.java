package com.homeease.backend.guest;

import com.homeease.backend.dto.BookingDto.BookingResponse;
import com.homeease.backend.dto.BookingDto.CreateBookingRequest;
import com.homeease.backend.dto.BookingRequests;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.enums.PaymentMode;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.UserRepository;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.service.BookingStateMachine;
import com.homeease.backend.service.InstantBookingService;
import com.homeease.backend.service.ScheduledBookingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Booking without a customer sign-in. The caller gives a name, a mobile number and a service address, and receives a
 * credential that is good for that one booking only.
 */
@Service
public class GuestBookingService {

    private static final Logger logger = LoggerFactory.getLogger(GuestBookingService.class);
    private static final Pattern REQUEST_KEY = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern MOBILE = Pattern.compile("(?:\\+91|0)?[6-9][0-9]{9}");

    /** A created (or repeated) guest booking and the credential for it. */
    public record GuestBooking(BookingResponse booking, String accessToken, Instant accessTokenExpiresAt) { }

    private final GuestBookingSwitch feature;
    private final GuestBookingLimiter limiter;
    private final UserRepository users;
    private final BookingRepository bookings;
    private final InstantBookingService instantBookings;
    private final ScheduledBookingService scheduledBookings;
    private final BookingStateMachine bookingViews;
    private final JwtService jwt;
    private final RedisTemplate<String, String> redis;
    private final TransactionTemplate transactions;

    public GuestBookingService(GuestBookingSwitch feature, GuestBookingLimiter limiter, UserRepository users,
            BookingRepository bookings, InstantBookingService instantBookings,
            ScheduledBookingService scheduledBookings, BookingStateMachine bookingViews, JwtService jwt,
            RedisTemplate<String, String> redis, TransactionTemplate transactions) {
        this.feature = feature;
        this.limiter = limiter;
        this.users = users;
        this.bookings = bookings;
        this.instantBookings = instantBookings;
        this.scheduledBookings = scheduledBookings;
        this.bookingViews = bookingViews;
        this.jwt = jwt;
        this.redis = redis;
        this.transactions = transactions;
    }

    /**
     * @param requestKey a random UUID chosen by the app for this checkout. Repeating it with the same mobile number
     *                   returns the same booking (a double tap or a retry after a lost response).
     */
    public GuestBooking book(CreateBookingRequest request, String requestKey) {
        if (!feature.isOn()) {
            throw new GuestLimitException(HttpStatus.SERVICE_UNAVAILABLE, "GUEST_BOOKING_DISABLED",
                    "Booking without sign-in is not enabled on this server.");
        }
        String phone = validate(request, requestKey);

        Optional<GuestBooking> repeat = repeatOf(requestKey, phone);
        if (repeat.isPresent()) {
            return repeat.get();
        }

        String lock = "guest:booking-in-progress:" + requestKey;
        if (!Boolean.TRUE.equals(acquire(lock))) {
            throw new IllegalStateException("This booking is already being placed. Please wait a moment.");
        }
        try {
            repeat = repeatOf(requestKey, phone);
            if (repeat.isPresent()) {
                return repeat.get();
            }
            limiter.checkBooking(null, phone, null);
            User guest = users.save(GuestIdentity.newGuest(request.getRecipientName().trim()));
            BookingResponse booking;
            try {
                request.setIsForFriend(false);
                booking = BookingRequests.isScheduled(request)
                        ? scheduledBookings.createScheduledBooking(guest.getUserId(),
                                BookingRequests.toScheduled(request), requestKey)
                        : instantBookings.createInstantBooking(guest.getUserId(),
                                BookingRequests.toInstant(request), requestKey);
            } catch (RuntimeException e) {
                discard(guest);
                throw e;
            }
            return credential(booking, guest);
        } finally {
            release(lock);
        }
    }

    private static String validate(CreateBookingRequest request, String requestKey) {
        if (requestKey == null || !REQUEST_KEY.matcher(requestKey).matches()) {
            throw new IllegalArgumentException("A random X-Idempotency-Key (UUID) is required.");
        }
        String name = request.getRecipientName();
        if (name == null || name.isBlank() || name.trim().length() > 100) {
            throw new IllegalArgumentException("Enter your name.");
        }
        String phone = request.getRecipientPhone() == null ? ""
                : request.getRecipientPhone().replaceAll("[\\s-]", "");
        if (!MOBILE.matcher(phone).matches()) {
            throw new IllegalArgumentException("Enter a valid 10-digit mobile number.");
        }
        String address = request.getRecipientAddress();
        if (address == null || address.isBlank() || address.length() > 500) {
            throw new IllegalArgumentException("Enter the service address.");
        }
        if (request.getPaymentMethod() != PaymentMode.COD) {
            throw new IllegalArgumentException("Booking without sign-in requires cash on delivery.");
        }
        return lastTenDigits(phone);
    }

    private static String lastTenDigits(String phone) {
        String digits = phone == null ? "" : phone.replaceAll("[^0-9]", "");
        return digits.length() > 10 ? digits.substring(digits.length() - 10) : digits;
    }

    /** The earlier booking for this key, only for someone who also knows its mobile number. */
    private Optional<GuestBooking> repeatOf(String requestKey, String phone) {
        return Optional.ofNullable(transactions.execute(status -> {
            Booking existing = bookings.findByIdempotencyKey(requestKey).orElse(null);
            if (existing == null) {
                return null;
            }
            User owner = existing.getUser();
            if (owner == null || !GuestIdentity.isGuestMarker(owner.getPhoneNumber())
                    || !lastTenDigits(existing.getRecipientPhone()).equals(phone)) {
                throw new SecurityException("This request key belongs to another booking.");
            }
            return credential(bookingViews.getBookingById(existing.getBookingId()), owner);
        }));
    }

    /** Valid for a week, and at least three days past a later appointment. */
    private GuestBooking credential(BookingResponse booking, User guest) {
        Instant expires = Instant.now().plus(7, ChronoUnit.DAYS);
        if (booking.getScheduledAt() != null && booking.getScheduledAt().plus(3, ChronoUnit.DAYS).isAfter(expires)) {
            expires = booking.getScheduledAt().plus(3, ChronoUnit.DAYS);
        }
        return new GuestBooking(booking, jwt.generateBookingToken(guest, booking.getBookingId(), expires), expires);
    }

    private Boolean acquire(String lock) {
        try {
            return redis.opsForValue().setIfAbsent(lock, "1", Duration.ofSeconds(60));
        } catch (RuntimeException e) {
            logger.warn("Guest booking lock unavailable: {}", e.getClass().getSimpleName());
            throw new GuestLimitException(HttpStatus.SERVICE_UNAVAILABLE, "GUEST_UNAVAILABLE",
                    "Booking is temporarily unavailable. Please try again shortly.");
        }
    }

    private void release(String lock) {
        try {
            redis.delete(lock);
        } catch (RuntimeException e) {
            logger.debug("Guest booking lock expires by itself: {}", e.getClass().getSimpleName());
        }
    }

    /** Removes the placeholder account of a booking that was refused; it may already be referenced. */
    private void discard(User guest) {
        try {
            users.delete(guest);
        } catch (RuntimeException e) {
            logger.debug("Unused guest account kept: {}", e.getClass().getSimpleName());
        }
    }
}
