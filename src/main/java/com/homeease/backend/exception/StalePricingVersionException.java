package com.homeease.backend.exception;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Thrown when a customer submits a booking with an outdated service pricingVersion
 * (e.g., admin updated service price/duration/tax during checkout). Returns HTTP 409 Conflict
 * with latest authoritative server pricing so the customer can review and reconfirm.
 */
public class StalePricingVersionException extends RuntimeException {
    private final UUID serviceId;
    private final String serviceName;
    private final Integer expectedPricingVersion;
    private final Integer currentPricingVersion;
    private final BigDecimal latestBasePrice;
    private final BigDecimal latestTotalPayable;

    public StalePricingVersionException(
            UUID serviceId,
            String serviceName,
            Integer expectedPricingVersion,
            Integer currentPricingVersion,
            BigDecimal latestBasePrice,
            BigDecimal latestTotalPayable) {
        super("Service pricing was updated from version v" + expectedPricingVersion
                + " to v" + currentPricingVersion + ". Please review the latest price and reconfirm your booking.");
        this.serviceId = serviceId;
        this.serviceName = serviceName;
        this.expectedPricingVersion = expectedPricingVersion;
        this.currentPricingVersion = currentPricingVersion;
        this.latestBasePrice = latestBasePrice;
        this.latestTotalPayable = latestTotalPayable;
    }

    public UUID getServiceId() { return serviceId; }
    public String getServiceName() { return serviceName; }
    public Integer getExpectedPricingVersion() { return expectedPricingVersion; }
    public Integer getCurrentPricingVersion() { return currentPricingVersion; }
    public BigDecimal getLatestBasePrice() { return latestBasePrice; }
    public BigDecimal getLatestTotalPayable() { return latestTotalPayable; }
}
