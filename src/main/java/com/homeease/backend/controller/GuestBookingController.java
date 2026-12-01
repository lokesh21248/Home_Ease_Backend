package com.homeease.backend.controller;

import com.homeease.backend.dto.BookingDto.CreateBookingRequest;
import com.homeease.backend.guest.GuestBookingService;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The only anonymous write for bookings; everything after it uses the credential it returns. */
@RestController
@RequestMapping({"/api/v1/guest", "/api/guest"})
public class GuestBookingController {

    private final GuestBookingService guestBookings;

    public GuestBookingController(GuestBookingService guestBookings) {
        this.guestBookings = guestBookings;
    }

    @PostMapping("/bookings")
    public ResponseEntity<GuestBookingService.GuestBooking> create(
            @RequestHeader(value = "X-Idempotency-Key", required = false) String requestKey,
            @Valid @RequestBody CreateBookingRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(guestBookings.book(request, requestKey));
    }
}
