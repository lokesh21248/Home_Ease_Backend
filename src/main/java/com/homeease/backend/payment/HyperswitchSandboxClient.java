package com.homeease.backend.payment;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Sandbox-only transport. Not a booking settlement service.
 * Only synthetic fixtures may be used. No production URL, redirects or automatic retry.
 */
public final class HyperswitchSandboxClient {
    private static final String BASE = "https://sandbox.hyperswitch.io";
    private final String apiKey;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public HyperswitchSandboxClient(String sandboxApiKey) {
        if (sandboxApiKey == null || sandboxApiKey.isBlank()
                || sandboxApiKey.chars().anyMatch(c -> c <= 32 || c >= 127)) {
            throw new IllegalArgumentException("A sandbox API key is required");
        }
        this.apiKey = sandboxApiKey;
    }

    static long paise(BigDecimal rupees) {
        long amount = Objects.requireNonNull(rupees).movePointRight(2).longValueExact();
        if (amount <= 0 || amount > 100000) {
            throw new IllegalArgumentException("Sandbox amount must be between 1 paisa and 1000 INR");
        }
        return amount;
    }

    static String paymentId(UUID fixture) {
        return "pay_hetest_" + Objects.requireNonNull(fixture).toString().replace("-", "");
    }

    static String refundId(UUID fixture) {
        return "ref_hetest_" + Objects.requireNonNull(fixture).toString().replace("-", "");
    }

    HttpRequest createRequest(UUID fixture, BigDecimal rupees) {
        String body = "{\"payment_id\":\"" + paymentId(fixture)
                + "\",\"currency\":\"INR\",\"amount\":" + paise(rupees)
                + ",\"confirm\":false,\"payment_link\":true}";
        return request("/payments", body);
    }

    HttpRequest createUpiRequest(UUID fixture, BigDecimal rupees, String profileId) {
        if (profileId == null || !profileId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Invalid sandbox business profile");
        }
        String body = "{\"payment_id\":\"" + paymentId(fixture)
                + "\",\"currency\":\"INR\",\"amount\":" + paise(rupees)
                + ",\"confirm\":false,\"capture_method\":\"automatic\",\"payment_link\":true"
                + ",\"allowed_payment_method_types\":[\"upi_intent\"],\"profile_id\":\"" + profileId + "\"}";
        return request("/payments", body);
    }

    HttpRequest retrieveRequest(UUID fixture) {
        return request("/payments/" + paymentId(fixture) + "?force_sync=true", null);
    }

    // One full refund per synthetic payment. Caller must first retrieve and verify success,
    // payment ID, INR, and captured amount. No ledger or booking mutation is performed here.
    HttpRequest refundRequest(UUID fixture, BigDecimal exactCapturedRupees) {
        String body = "{\"payment_id\":\"" + paymentId(fixture)
                + "\",\"refund_id\":\"" + refundId(fixture)
                + "\",\"amount\":" + paise(exactCapturedRupees) + "}";
        return request("/refunds", body);
    }

    private HttpRequest request(String path, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(BASE + path))
                .timeout(Duration.ofSeconds(15))
                .header("api-key", apiKey)
                .header("Accept", "application/json");
        return body == null ? builder.GET().build() : builder
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    public HttpResponse<String> create(UUID fixture, BigDecimal rupees)
            throws java.io.IOException, InterruptedException {
        return send(createRequest(fixture, rupees));
    }

    public HttpResponse<String> createUpi(UUID fixture, BigDecimal rupees, String profileId)
            throws java.io.IOException, InterruptedException {
        return send(createUpiRequest(fixture, rupees, profileId));
    }

    public HttpResponse<String> retrieve(UUID fixture)
            throws java.io.IOException, InterruptedException {
        return send(retrieveRequest(fixture));
    }

    // Package-private: only synthetic refund orchestration may invoke this after verified retrieval.
    HttpResponse<String> refund(UUID fixture, BigDecimal exactCapturedRupees)
            throws java.io.IOException, InterruptedException {
        return send(refundRequest(fixture, exactCapturedRupees));
    }

    HttpResponse<String> retrieveRefund(UUID fixture)
            throws java.io.IOException, InterruptedException {
        return send(request("/refunds/" + refundId(fixture), null));
    }

    private HttpResponse<String> send(HttpRequest request)
            throws java.io.IOException, InterruptedException {
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            // Do not log the response; it may contain sensitive information.
            throw new java.io.IOException("Sandbox gateway HTTP " + response.statusCode());
        }
        return response;
    }

    /** Validate the exact raw body against X-Webhook-Signature-512. No state change. */
    public static boolean verifyWebhook(byte[] rawBody, String hexSignature, String hashKey) {
        if (rawBody == null || hexSignature == null || hashKey == null || hashKey.isBlank()
                || hexSignature.length() != 128) return false;
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(hashKey.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            return MessageDigest.isEqual(mac.doFinal(rawBody), HexFormat.of().parseHex(hexSignature));
        } catch (Exception ex) {
            return false;
        }
    }
}
