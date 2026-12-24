package com.homeease.backend.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Parses only a signed, scope-checked signal; the event never proves capture. */
record SandboxWebhookEvent(String eventId, UUID fixture, String eventType, String resourceType, String bodySha256) {
    private static final Pattern FIXTURE_ID = Pattern.compile("pay_hetest_([a-f0-9]{32})");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Set<String> PAYMENT_EVENTS = Set.of("payment_succeeded", "payment_failed",
            "payment_processing", "payment_cancelled", "payment_cancelled_post_capture", "payment_authorized",
            "payment_partially_authorized", "payment_captured", "payment_expired", "action_required");
    private static final Set<String> REFUND_EVENTS = Set.of("refund_succeeded", "refund_failed", "refund_review");

    static SandboxWebhookEvent parse(ObjectMapper mapper, byte[] body, String merchant, String profile) throws IOException {
        // Reject duplicate JSON keys/trailing documents rather than relying on parser ambiguity.
        JsonNode root = mapper.reader()
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(new java.io.ByteArrayInputStream(body));
        if (root == null || !root.isObject()) throw new IllegalArgumentException("Invalid event");
        if (!merchant.equals(str(root, "merchant_id"))) throw new SecurityException("Wrong merchant");
        String id = str(root, "event_id");
        String type = str(root, "event_type");
        if (id == null || !TOKEN.matcher(id).matches() || type == null || !TOKEN.matcher(type).matches())
            throw new IllegalArgumentException("Invalid event identity");
        JsonNode content = root.path("content");
        JsonNode object = content.path("object");
        String resource = str(content, "type");
        boolean payment = PAYMENT_EVENTS.contains(type);
        boolean refund = REFUND_EVENTS.contains(type);
        if (!payment && !refund) return null; // ignore other authenticated event categories
        if (!(payment ? "payment_details" : "refund_details").equals(resource) || !object.isObject())
            throw new IllegalArgumentException("Resource shape mismatch");
        String providerPayment = str(object, "payment_id");
        if (providerPayment == null) throw new IllegalArgumentException("Missing payment identity");
        var match = FIXTURE_ID.matcher(providerPayment);
        if (!match.matches()) {
            if (providerPayment.startsWith("pay_hetest_")) throw new IllegalArgumentException("Malformed fixture identity");
            return null; // unrelated non-HomeEase sandbox event
        }
        String digits = match.group(1);
        UUID fixture = UUID.fromString(digits.substring(0, 8) + "-" + digits.substring(8, 12) + "-"
                + digits.substring(12, 16) + "-" + digits.substring(16, 20) + "-" + digits.substring(20));
        if (!profile.equals(str(object, "profile_id"))) throw new SecurityException("Wrong business profile");
        String resourceMerchant = str(object, "merchant_id");
        if (resourceMerchant != null && !merchant.equals(resourceMerchant)) throw new SecurityException("Wrong resource merchant");
        if (refund && !HyperswitchSandboxClient.refundId(fixture).equals(str(object, "refund_id")))
            throw new IllegalArgumentException("Refund identity mismatch");
        try {
            return new SandboxWebhookEvent(id, fixture, type, resource,
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String str(JsonNode root, String field) {
        JsonNode n = root.path(field);
        return n.isTextual() ? n.textValue() : null;
    }
}
