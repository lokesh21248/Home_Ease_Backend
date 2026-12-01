package com.homeease.backend.service;

import com.homeease.backend.model.entity.Booking;

import java.util.UUID;

/** A repeated create request returns the first booking, but only to the customer who made it. */
final class IdempotentReplay {

    private IdempotentReplay() {
    }

    static void requireSameCustomer(Booking existing, UUID customerId) {
        if (existing.getUser() == null || !existing.getUser().getUserId().equals(customerId)) {
            throw new SecurityException("This request key belongs to another booking.");
        }
    }
}
