package com.homeease.backend.dto;

import com.homeease.backend.dto.BookingDto.CreateBookingRequest;
import com.homeease.backend.dto.BookingDto.InstantBookingRequest;
import com.homeease.backend.dto.BookingDto.ScheduledBookingRequest;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.service.WorkerAvailabilityService;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/** Turns the app's single checkout request into the instant or scheduled request. */
public final class BookingRequests {

    private BookingRequests() {
    }

    public static boolean isScheduled(CreateBookingRequest request) {
        return request.getBookingType() == BookingType.SCHEDULED
                || (request.getScheduledAt() != null
                        && request.getScheduledAt().isAfter(Instant.now().plus(45, ChronoUnit.MINUTES)));
    }

    public static ScheduledBookingRequest toScheduled(CreateBookingRequest request) {
        LocalDate date = request.getScheduledDate() != null
                ? request.getScheduledDate()
                : (request.getScheduledAt() != null
                        ? request.getScheduledAt().atZone(WorkerAvailabilityService.IST_ZONE).toLocalDate()
                        : LocalDate.now(WorkerAvailabilityService.IST_ZONE));
        String timeSlot = (request.getTimeSlot() != null && !request.getTimeSlot().isBlank())
                ? request.getTimeSlot()
                : (request.getScheduledAt() != null
                        ? request.getScheduledAt().atZone(WorkerAvailabilityService.IST_ZONE).toLocalTime().toString()
                        : "09:00 AM");

        return ScheduledBookingRequest.builder()
                .serviceId(request.getServiceId())
                .subServices(request.getSubServices())
                .quantity(request.getQuantity())
                .durationId(request.getDurationId())
                .packageId(request.getPackageId())
                .addons(request.getAddons())
                .couponCode(request.getCouponCode())
                .scheduledDate(date)
                .timeSlot(timeSlot)
                .userLat(request.getUserLat())
                .userLng(request.getUserLng())
                .paymentMethod(request.getPaymentMethod())
                .pincode(request.getPincode())
                .addressId(request.getAddressId())
                .isForFriend(request.getIsForFriend())
                .recipientName(request.getRecipientName())
                .recipientPhone(request.getRecipientPhone())
                .recipientAddress(request.getRecipientAddress())
                .holdId(request.getHoldId())
                .lockToken(request.getLockToken())
                .requestedDurationMinutes(request.getRequestedDurationMinutes())
                .expectedPricingVersion(request.getExpectedPricingVersion())
                .quoteConfirmed(request.getQuoteConfirmed())
                .confirmedQuoteAmount(request.getConfirmedQuoteAmount())
                .confirmedQuoteReference(request.getConfirmedQuoteReference())
                .build();
    }

    public static InstantBookingRequest toInstant(CreateBookingRequest request) {
        return InstantBookingRequest.builder()
                .serviceId(request.getServiceId())
                .subServices(request.getSubServices())
                .quantity(request.getQuantity())
                .durationId(request.getDurationId())
                .packageId(request.getPackageId())
                .addons(request.getAddons())
                .couponCode(request.getCouponCode())
                .userLat(request.getUserLat())
                .userLng(request.getUserLng())
                .paymentMethod(request.getPaymentMethod())
                .pincode(request.getPincode())
                .addressId(request.getAddressId())
                .isForFriend(request.getIsForFriend())
                .recipientName(request.getRecipientName())
                .recipientPhone(request.getRecipientPhone())
                .recipientAddress(request.getRecipientAddress())
                .requestedDurationMinutes(request.getRequestedDurationMinutes())
                .expectedPricingVersion(request.getExpectedPricingVersion())
                .quoteConfirmed(request.getQuoteConfirmed())
                .confirmedQuoteAmount(request.getConfirmedQuoteAmount())
                .confirmedQuoteReference(request.getConfirmedQuoteReference())
                .build();
    }
}
