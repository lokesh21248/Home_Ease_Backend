package com.homeease.backend.payment;

import com.homeease.backend.model.enums.PaymentMode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Release lock: the isolated synthetic sandbox does not authorize real booking payments.
 * Only a reviewed code change after provider/device QA may remove this lock.
 */
public final class PaymentReleaseGuard {
    private PaymentReleaseGuard() {}

    public static void requireCod(PaymentMode mode) {
        if (mode == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Payment method is required");
        }
        if (mode != PaymentMode.COD) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Online payments are unavailable. Please select cash on delivery.");
        }
    }

    public static ResponseStatusException payoutsDisabled() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Withdrawals and bank payouts are disabled until provider verification is complete.");
    }
}
