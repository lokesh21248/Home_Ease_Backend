package com.homeease.backend.payment;

import com.homeease.backend.dto.BookingDto.InstantBookingRequest;
import com.homeease.backend.dto.BookingDto.ScheduledBookingRequest;
import com.homeease.backend.dto.CartDto.CheckoutFromCartRequest;
import com.homeease.backend.model.enums.PaymentMode;
import com.homeease.backend.service.InstantBookingService;
import com.homeease.backend.service.ScheduledBookingService;
import com.homeease.backend.service.CartCheckoutService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentReleaseGuardTest {
    @Test void cashOnDeliveryRemainsAllowed() {
        assertThatCode(() -> PaymentReleaseGuard.requireCod(PaymentMode.COD)).doesNotThrowAnyException();
    }

    @Test void everyRealBookingEntryRejectsNonCodBeforePersistenceOrDispatch() {
        var instant = mock(InstantBookingService.class, CALLS_REAL_METHODS);
        var scheduled = mock(ScheduledBookingService.class, CALLS_REAL_METHODS);
        var cart = mock(CartCheckoutService.class, CALLS_REAL_METHODS);
        UUID user = UUID.randomUUID();
        for (PaymentMode mode : new PaymentMode[]{PaymentMode.UPI, PaymentMode.CARD, PaymentMode.NET_BANKING}) {
            assertDisabled(() -> instant.createInstantBooking(user,
                    InstantBookingRequest.builder().paymentMethod(mode).build(), "test"));
            assertDisabled(() -> scheduled.createScheduledBooking(user,
                    ScheduledBookingRequest.builder().paymentMethod(mode).build(), "test"));
            assertDisabled(() -> cart.checkout(user,
                    CheckoutFromCartRequest.builder().paymentMethod(mode).build()));
        }
    }

    private static void assertDisabled(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ResponseStatusException.class,
                ex -> assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }
}
