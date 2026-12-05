package com.homeease.backend.service;

import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.TransactionState;
import com.homeease.backend.repository.PaymentRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;

@Service
public class BillingEngine {

    private final PaymentRepository paymentRepository;

    @Value("${homeease.billing.platform-commission-percent:2.00}")
    private BigDecimal platformCommissionPercent;

    public BillingEngine(PaymentRepository paymentRepository) {
        this.paymentRepository = paymentRepository;
    }

    @Transactional
    public Payment calculateAndPersistSettlement(Booking booking) {
        BigDecimal total = booking.getTotalAmount() != null ? booking.getTotalAmount() : BigDecimal.ZERO;
        BigDecimal base = booking.getBaseAmount() != null ? booking.getBaseAmount() : BigDecimal.ZERO;
        BigDecimal extra = booking.getExtraAmount() != null ? booking.getExtraAmount() : BigDecimal.ZERO;
        BigDecimal tax = booking.getTaxAmount() != null ? booking.getTaxAmount() : BigDecimal.ZERO;

        // Authoritative pre-tax service revenue: GST (taxAmount) is government tax and is NEVER treated as platform revenue or worker payout.
        BigDecimal preTaxRevenue = base.add(extra);
        if (preTaxRevenue.compareTo(BigDecimal.ZERO) <= 0) {
            preTaxRevenue = total.subtract(tax).max(BigDecimal.ZERO);
        }

        BigDecimal workerPayout;
        BigDecimal commissionAmount;
        BigDecimal effectiveCommissionPct;

        if (booking.getWorkerPayoutSnapshot() != null || booking.getPlatformCommissionSnapshot() != null) {
            BigDecimal snapPayout = booking.getWorkerPayoutSnapshot() != null
                    ? booking.getWorkerPayoutSnapshot().setScale(2, RoundingMode.HALF_UP)
                    : preTaxRevenue.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP);
            BigDecimal snapCommission = booking.getPlatformCommissionSnapshot() != null
                    ? booking.getPlatformCommissionSnapshot().setScale(2, RoundingMode.HALF_UP)
                    : base.subtract(snapPayout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);

            if (extra.compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal payoutRatio = base.compareTo(BigDecimal.ZERO) > 0
                        ? snapPayout.divide(base, 6, RoundingMode.HALF_UP).min(BigDecimal.ONE).max(BigDecimal.ZERO)
                        : new BigDecimal("0.80");
                BigDecimal extraPayout = extra.multiply(payoutRatio).setScale(2, RoundingMode.HALF_UP);
                BigDecimal extraCommission = extra.subtract(extraPayout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
                workerPayout = snapPayout.add(extraPayout);
                commissionAmount = snapCommission.add(extraCommission);
            } else {
                workerPayout = snapPayout;
                commissionAmount = snapCommission;
            }

            if (preTaxRevenue.compareTo(BigDecimal.ZERO) > 0 && workerPayout.compareTo(preTaxRevenue) > 0) {
                workerPayout = preTaxRevenue;
                commissionAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            }
            effectiveCommissionPct = preTaxRevenue.compareTo(BigDecimal.ZERO) > 0
                    ? commissionAmount.multiply(new BigDecimal("100")).divide(preTaxRevenue, 2, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        } else {
            BigDecimal pct = platformCommissionPercent != null ? platformCommissionPercent : new BigDecimal("20.00");
            commissionAmount = preTaxRevenue
                    .multiply(pct)
                    .divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
            workerPayout = preTaxRevenue.subtract(commissionAmount).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
            effectiveCommissionPct = pct.setScale(2, RoundingMode.HALF_UP);
        }

        Payment payment = paymentRepository.findByBooking_BookingId(booking.getBookingId())
                .orElseGet(() -> Payment.builder()
                        .booking(booking)
                        .build());

        payment.setGrossAmount(total.setScale(2, RoundingMode.HALF_UP));
        payment.setPlatformCommissionPercent(effectiveCommissionPct);
        payment.setPlatformCommissionAmount(commissionAmount.setScale(2, RoundingMode.HALF_UP));
        payment.setWorkerPayoutAmount(workerPayout.setScale(2, RoundingMode.HALF_UP));
        payment.setStatus(TransactionState.SUCCESS);

        return paymentRepository.save(payment);
    }
}
