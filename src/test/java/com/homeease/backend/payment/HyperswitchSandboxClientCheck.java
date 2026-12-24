package com.homeease.backend.payment;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
public class HyperswitchSandboxClientCheck {
    private static int checks;
    static void check(boolean value) { checks++; if (!value) throw new AssertionError("Check " + checks); }
    static void rejected(Runnable r) { try { r.run(); throw new AssertionError("Expected rejection"); } catch (IllegalArgumentException | ArithmeticException expected) { checks++; } }
    public static void main(String[] args) throws Exception {
        var client = new HyperswitchSandboxClient("test-only-placeholder");
        var id = UUID.fromString("12345678-1234-1234-1234-123456789abc");
        var create = client.createRequest(id, new BigDecimal("499.10"));
        check(create.uri().toString().equals("https://sandbox.hyperswitch.io/payments"));
        check(create.method().equals("POST"));
        check(create.headers().firstValue("api-key").orElseThrow().equals("test-only-placeholder"));
        check(client.retrieveRequest(id).uri().toString().equals("https://sandbox.hyperswitch.io/payments/pay_hetest_12345678123412341234123456789abc?force_sync=true"));
        check(client.refundRequest(id, new BigDecimal("499.10")).uri().toString().equals("https://sandbox.hyperswitch.io/refunds"));
        check(HyperswitchSandboxClient.paise(new BigDecimal("499.10")) == 49910);
        rejected(() -> HyperswitchSandboxClient.paise(new BigDecimal("0")));
        rejected(() -> HyperswitchSandboxClient.paise(new BigDecimal("1.001")));
        rejected(() -> HyperswitchSandboxClient.paise(new BigDecimal("1000.01")));
        rejected(() -> new HyperswitchSandboxClient(" "));
        rejected(() -> new HyperswitchSandboxClient("abc\r\nother: key"));
        byte[] body = "{\"event_id\":\"sandbox\"}".getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec("fixture-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        String signature = HexFormat.of().formatHex(mac.doFinal(body));
        check(HyperswitchSandboxClient.verifyWebhook(body, signature, "fixture-secret"));
        check(!HyperswitchSandboxClient.verifyWebhook(body, signature, ""));
        check(!HyperswitchSandboxClient.verifyWebhook(body, null, "fixture-secret"));
        check(!HyperswitchSandboxClient.verifyWebhook(body, "z".repeat(128), "fixture-secret"));
        check(!HyperswitchSandboxClient.verifyWebhook(body, signature, "wrong-key"));
        check(!HyperswitchSandboxClient.verifyWebhook("tampered".getBytes(StandardCharsets.UTF_8), signature, "fixture-secret"));
        System.out.println("PASS: " + checks + " sandbox transport and signature checks; no network requests");
    }
}
