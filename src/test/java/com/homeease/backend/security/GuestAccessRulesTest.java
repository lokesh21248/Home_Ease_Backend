package com.homeease.backend.security;

import com.homeease.backend.controller.GuestSessionController;
import com.homeease.backend.guest.GuestBookingLimiter;
import com.homeease.backend.guest.GuestLimitException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The guest route allow-list, the production switch and the fail-closed limits. */
@SuppressWarnings("unchecked")
class GuestAccessRulesTest {

    private static final String ID = "11111111-1111-4111-8111-111111111111";

    private static boolean allowed(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        return JwtAuthenticationFilter.guestPathAllowed(request);
    }

    @Test
    void every_request_the_customer_booking_journey_makes_is_allowed() {
        for (String get : List.of("services", "services/" + ID, "sub-services", "categories", "banners", "explore",
                "service-detail/" + ID, "slots", "bookings/available-slots", "bookings/available-dates",
                "bookings/nearby-workers", "serviceability/check", "geo/reverse", "bookings/my-bookings",
                "bookings/" + ID, "bookings/" + ID + "/status", "bookings/" + ID + "/service-pin", "tracking/" + ID,
                "tracking/" + ID + "/route", "tracking/latest/" + ID, "user/me", "user/addresses")) {
            assertThat(allowed("GET", "/api/v1/" + get)).as("GET " + get).isTrue();
        }
        for (String post : List.of("bookings", "bookings/instant", "bookings/scheduled", "slot-holds",
                "coupons/validate", "user/addresses", "user/fcm-token", "bookings/" + ID + "/cancel",
                "bookings/" + ID + "/retry-matching", "bookings/" + ID + "/rating", "auth/otp/send")) {
            assertThat(allowed("POST", "/api/v1/" + post)).as("POST " + post).isTrue();
        }
        assertThat(allowed("DELETE", "/api/v1/slot-holds/" + ID)).isTrue();
    }

    @Test
    void partner_admin_and_other_writes_stay_closed() {
        for (String[] call : new String[][] {
                {"GET", "workers/me/requests"}, {"GET", "workers/me"}, {"GET", "admin/bookings"},
                {"GET", "bookings/" + ID + "/history"}, {"POST", "bookings/" + ID + "/accept"},
                {"POST", "bookings/" + ID + "/arrive"}, {"POST", "bookings/" + ID + "/verify-pin"},
                {"POST", "bookings/" + ID + "/complete"}, {"POST", "workers/location"}, {"PATCH", "bookings/" + ID + "/status"},
                {"POST", "tracking/partner/location"}, {"POST", "admin/coupons"}, {"POST", "coupons"},
                {"DELETE", "bookings/" + ID}, {"POST", "cart/checkout"}, {"GET", "user/wallet"}}) {
            assertThat(allowed(call[0], "/api/v1/" + call[1])).as(call[0] + " " + call[1]).isFalse();
        }
    }

    private static boolean scoped(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        return JwtAuthenticationFilter.bookingScopeAllows(request, ID);
    }

    @Test
    void a_booking_credential_reaches_its_own_booking_only() {
        for (String get : List.of("bookings/" + ID, "bookings/" + ID + "/status", "bookings/" + ID + "/service-pin",
                "tracking/" + ID, "tracking/" + ID + "/route", "tracking/" + ID + "/history", "tracking/latest/" + ID,
                "services", "slots", "serviceability/check")) {
            assertThat(scoped("GET", "/api/v1/" + get)).as("GET " + get).isTrue();
        }
        for (String post : List.of("bookings/" + ID + "/cancel", "bookings/" + ID + "/retry-matching",
                "bookings/" + ID + "/rating", "slot-holds")) {
            assertThat(scoped("POST", "/api/v1/" + post)).as("POST " + post).isTrue();
        }
        String other = "22222222-2222-4222-8222-222222222222";
        for (String[] call : new String[][] {
                {"GET", "bookings/" + other}, {"GET", "bookings/" + other + "/status"}, {"GET", "tracking/" + other},
                {"GET", "tracking/latest/" + other}, {"POST", "bookings/" + other + "/cancel"},
                {"GET", "bookings/my-bookings"}, {"POST", "bookings"}, {"POST", "bookings/instant"},
                {"POST", "guest/bookings"}, {"GET", "user/addresses"}, {"GET", "user/me"}, {"GET", "tracking/route"},
                {"POST", "bookings/" + ID + "/accept"}, {"POST", "bookings/" + ID + "/complete"},
                {"POST", "bookings/" + ID + "/verify-pin"}, {"GET", "workers/me/requests"}, {"GET", "admin/bookings"}}) {
            assertThat(scoped(call[0], "/api/v1/" + call[1])).as(call[0] + " " + call[1]).isFalse();
        }
    }

    private static int sessionStatus(boolean enabled, boolean allowInProduction, String profile) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        // an unavailable counter answers 503 GUEST_UNAVAILABLE only when the feature is on
        var controller = new GuestSessionController(mock(UserRepository.class), mock(JwtService.class), redis,
                environment, enabled, allowInProduction);
        Object body = controller.create(new MockHttpServletRequest()).getBody();
        return String.valueOf(body).contains("GUEST_BOOKING_DISABLED") ? 0 : 1;
    }

    @Test
    void guest_booking_is_off_by_default_and_stays_off_in_production_without_the_second_switch() {
        assertThat(sessionStatus(false, false, "dev")).isZero();
        assertThat(sessionStatus(true, false, "dev")).isOne();
        assertThat(sessionStatus(true, false, "prod")).isZero();
        assertThat(sessionStatus(true, false, "production")).isZero();
        assertThat(sessionStatus(true, true, "prod")).isOne();
    }

    private static GuestBookingLimiter limiter(RedisTemplate<String, String> redis, BookingRepository bookings) {
        return new GuestBookingLimiter(redis, bookings, 2, 2, 2, 2);
    }

    @Test
    void limits_refuse_when_exceeded_and_fail_closed_when_unavailable() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        GuestBookingLimiter limiter = limiter(redis, mock(BookingRepository.class));
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn(3L);
        assertThatThrownBy(() -> limiter.checkBooking(UUID.randomUUID(), "9876500000", "k"))
                .isInstanceOfSatisfying(GuestLimitException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        when(redis.execute(any(RedisScript.class), anyList())).thenThrow(new IllegalStateException("redis down"));
        assertThatThrownBy(limiter::checkSlotHold)
                .isInstanceOfSatisfying(GuestLimitException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void repeating_a_request_that_already_booked_uses_no_quota() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        BookingRepository bookings = mock(BookingRepository.class);
        when(bookings.findByIdempotencyKey("done")).thenReturn(Optional.of(new Booking()));
        limiter(redis, bookings).checkBooking(UUID.randomUUID(), "9876500000", "done");
        verifyNoInteractions(redis);
    }
}
