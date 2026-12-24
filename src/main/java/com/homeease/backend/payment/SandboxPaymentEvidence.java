package com.homeease.backend.payment;

import java.net.URI;
import java.util.Set;
import java.util.UUID;

/** Evidence validation for synthetic sandbox fixtures only: never authorizes real bookings. */
public final class SandboxPaymentEvidence {
    public static final long FIXTURE_PAISE = 1000;
    private static final Set<String> STATES = Set.of("requires_payment_method", "requires_confirmation",
            "requires_customer_action", "requires_merchant_action", "requires_capture", "processing",
            "succeeded", "failed", "cancelled", "cancelled_post_capture", "expired", "review",
            "partially_captured", "partially_captured_and_capturable", "partially_captured_and_processing",
            "partially_authorized_and_requires_capture", "conflicted");
    private static final Set<String> REFUND_STATES = Set.of("succeeded", "pending", "failed",
            "manual_review", "transaction_failure");

    private SandboxPaymentEvidence() {}

    public record Payment(String id, String merchant, String profile, String currency,
                          Long amount, Long captured, String status, String method, String link) {}
    public record Refund(String id, String paymentId, String profile, String currency, Long amount, String status) {}
    public record VerifiedPayment(String paymentId, String providerStatus, boolean capturedVerified, String checkoutUrl) {}
    public record VerifiedRefund(String refundId, String providerStatus, boolean refundedVerified) {}

    public static VerifiedPayment verify(UUID fixture, String expectedMerchant, String expectedProfile, Payment p) {
        if (p == null || !HyperswitchSandboxClient.paymentId(fixture).equals(p.id())
                || !validIdentity(expectedMerchant, p.merchant()) || !validIdentity(expectedProfile, p.profile())
                || !"INR".equals(p.currency()) || p.amount() == null || p.amount() != FIXTURE_PAISE
                || p.status() == null || !STATES.contains(p.status())) {
            throw new IllegalArgumentException("Unmatched sandbox payment");
        }
        boolean captured = "succeeded".equals(p.status());
        if (captured && (p.captured() == null || p.captured() != FIXTURE_PAISE
                || !"upi_intent".equals(p.method()))) {
            throw new IllegalArgumentException("Unverified UPI capture");
        }
        String link = p.link();
        if (link != null && !link.isBlank()) {
            if (!validLink(link)) throw new IllegalArgumentException("Untrusted sandbox checkout URL");
        } else link = null;
        if (captured || Set.of("failed", "cancelled", "cancelled_post_capture", "expired").contains(p.status())) {
            link = null;
        }
        return new VerifiedPayment(p.id(), p.status(), captured, link);
    }

    public static VerifiedRefund verifyRefund(UUID fixture, String expectedProfile, Refund r) {
        if (r == null || !HyperswitchSandboxClient.refundId(fixture).equals(r.id())
                || !HyperswitchSandboxClient.paymentId(fixture).equals(r.paymentId())
                || !validIdentity(expectedProfile, r.profile()) || !"INR".equals(r.currency())
                || r.amount() == null || r.amount() != FIXTURE_PAISE
                || r.status() == null || !REFUND_STATES.contains(r.status())) {
            throw new IllegalArgumentException("Unmatched sandbox refund");
        }
        return new VerifiedRefund(r.id(), r.status(), "succeeded".equals(r.status()));
    }

    static boolean validIdentity(String expected, String actual) {
        return expected != null && !expected.isBlank() && expected.equals(actual);
    }

    static boolean validLink(String link) {
        try {
            URI uri = URI.create(link);
            return "https".equals(uri.getScheme()) && "sandbox.hyperswitch.io".equals(uri.getHost())
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && uri.getUserInfo() == null && uri.getFragment() == null
                    && uri.getRawPath() != null && uri.getRawPath().startsWith("/payment_link/")
                    && !uri.getRawPath().contains("%") && uri.normalize().equals(uri);
        } catch (IllegalArgumentException e) { return false; }
    }
}
