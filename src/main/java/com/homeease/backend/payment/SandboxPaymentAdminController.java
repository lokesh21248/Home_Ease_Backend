package com.homeease.backend.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.util.UUID;

/**
 * Synthetic admin-only smoke-test API. Only dedicated sandbox evidence storage; no booking, wallet or ledger access.
 * Requires an explicit sandbox profile AND enable flag; never points at the live API.
 */
@RestController
@RequestMapping("/api/v1/admin/payment-sandbox")
@Profile("payment-sandbox & !prod & !production")
@ConditionalOnProperty(name = "homeease.payment-sandbox.enabled", havingValue = "true")
@PreAuthorize("hasRole('ADMIN')")
public class SandboxPaymentAdminController {
    private final SandboxEvidenceStore store;
    private final HyperswitchSandboxClient gateway;
    private final ObjectMapper mapper;
    private final String merchant;
    private final String profile;

    @Autowired
    public SandboxPaymentAdminController(SandboxEvidenceStore store, ObjectMapper mapper,
            @Value("${homeease.payment-sandbox.api-key:}") String apiKey,
            @Value("${homeease.payment-sandbox.merchant-id:}") String merchant,
            @Value("${homeease.payment-sandbox.profile-id:}") String profile) {
        this(store, new HyperswitchSandboxClient(apiKey), mapper, merchant, profile);
    }

    SandboxPaymentAdminController(SandboxEvidenceStore store, HyperswitchSandboxClient gateway, ObjectMapper mapper, String merchant, String profile) {
        if (merchant == null || !merchant.matches("[A-Za-z0-9_-]{1,128}") || profile == null || !profile.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("Sandbox merchant and profile required");
        }
        this.store = store;
        this.gateway = gateway;
        this.mapper = mapper;
        this.merchant = merchant;
        this.profile = profile;
    }

    @PostMapping("/fixtures/{fixtureId}")
    public SandboxPaymentEvidence.VerifiedPayment create(@PathVariable("fixtureId") UUID fixture) {
        if (!store.register(fixture, merchant, profile)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Fixture belongs to another sandbox scope");
        }
        return execute(() -> verify(fixture, gateway.createUpi(fixture, BigDecimal.TEN, profile)));
    }

    @GetMapping("/fixtures/{fixtureId}")
    public SandboxPaymentEvidence.VerifiedPayment retrieve(@PathVariable("fixtureId") UUID fixture) {
        requireFixture(fixture);
        return execute(() -> verify(fixture, gateway.retrieve(fixture)));
    }

    @PostMapping("/fixtures/{fixtureId}/refund")
    public SandboxPaymentEvidence.VerifiedRefund refund(@PathVariable("fixtureId") UUID fixture) {
        requireFixture(fixture);
        return execute(() -> {
            var verified = verify(fixture, gateway.retrieve(fixture));
            if (!verified.capturedVerified()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Synthetic UPI capture has not been verified");
            }
            // One full synthetic INR 10 refund, deterministic refund ID for provider idempotency.
            return verifyRefund(fixture, gateway.refund(fixture, BigDecimal.TEN));
        });
    }

    @GetMapping("/fixtures/{fixtureId}/refund")
    public SandboxPaymentEvidence.VerifiedRefund retrieveRefund(@PathVariable("fixtureId") UUID fixture) {
        requireFixture(fixture);
        return execute(() -> {
            // Always verify payment identity even when reading the refund.
            verify(fixture, gateway.retrieve(fixture));
            return verifyRefund(fixture, gateway.retrieveRefund(fixture));
        });
    }

    @GetMapping("/fixtures/{fixtureId}/history")
    public SandboxEvidenceStore.History history(@PathVariable("fixtureId") UUID fixture) {
        requireFixture(fixture);
        return store.history(fixture, merchant, profile);
    }

    // Fetch current authoritative provider evidence, not the event body. Append an observation
    // instead of mutating a status that could regress under concurrent or delayed callbacks.
    @PostMapping("/fixtures/{fixtureId}/reconcile")
    public SandboxPaymentEvidence.VerifiedPayment reconcile(@PathVariable("fixtureId") UUID fixture) {
        var result = retrieve(fixture);
        store.observe(fixture, merchant, profile, "payment_details", result.providerStatus(), result.capturedVerified());
        // Reconciliation is status-only: do not propagate checkout links here.
        return new SandboxPaymentEvidence.VerifiedPayment(result.paymentId(), result.providerStatus(),
                result.capturedVerified(), null);
    }

    @PostMapping("/fixtures/{fixtureId}/refund/reconcile")
    public SandboxPaymentEvidence.VerifiedRefund reconcileRefund(@PathVariable("fixtureId") UUID fixture) {
        var result = retrieveRefund(fixture);
        store.observe(fixture, merchant, profile, "refund_details", result.providerStatus(), result.refundedVerified());
        return result;
    }

    private void requireFixture(UUID fixture) {
        if (!store.registered(fixture, merchant, profile)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown sandbox fixture");
        }
    }

    private SandboxPaymentEvidence.VerifiedPayment verify(UUID fixture, HttpResponse<String> response) throws IOException {
        JsonNode n = mapper.readTree(response.body());
        if (n == null || !n.isObject()) throw new IllegalArgumentException("Invalid response");
        return SandboxPaymentEvidence.verify(fixture, merchant, profile, new SandboxPaymentEvidence.Payment(
                string(n, "payment_id"), string(n, "merchant_id"), string(n, "profile_id"),
                string(n, "currency"), integer(n, "amount"), integer(n, "amount_received"),
                string(n, "status"), string(n, "payment_method_type"), string(n.path("payment_link"), "link")));
    }

    private SandboxPaymentEvidence.VerifiedRefund verifyRefund(UUID fixture, HttpResponse<String> response) throws IOException {
        JsonNode n = mapper.readTree(response.body());
        if (n == null || !n.isObject()) throw new IllegalArgumentException("Invalid response");
        return SandboxPaymentEvidence.verifyRefund(fixture, profile, new SandboxPaymentEvidence.Refund(
                string(n, "refund_id"), string(n, "payment_id"), string(n, "profile_id"),
                string(n, "currency"), integer(n, "amount"), string(n, "status")));
    }

    private static String string(JsonNode n, String key) {
        JsonNode v = n.path(key);
        return v.isTextual() ? v.textValue() : null;
    }

    private static Long integer(JsonNode n, String key) {
        JsonNode v = n.path(key);
        return v.isIntegralNumber() && v.canConvertToLong() ? v.longValue() : null;
    }

    @FunctionalInterface
    private interface GatewayCall<T> { T call() throws IOException, InterruptedException; }

    private static <T> T execute(GatewayCall<T> call) {
        try {
            return call.call();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Sandbox request interrupted");
        } catch (IOException | IllegalArgumentException e) {
            // No provider response body, secrets, or checkout token in failure responses.
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Sandbox evidence unavailable or invalid");
        }
    }
}
