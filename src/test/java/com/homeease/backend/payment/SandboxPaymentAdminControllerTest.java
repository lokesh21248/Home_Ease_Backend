package com.homeease.backend.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SandboxPaymentAdminControllerTest {
    private final UUID fixture = UUID.fromString("12345678-1234-1234-1234-123456789abc");
    private final HyperswitchSandboxClient gateway = mock(HyperswitchSandboxClient.class);
    private final SandboxEvidenceStore store = mock(SandboxEvidenceStore.class);
    private final SandboxPaymentAdminController controller = new SandboxPaymentAdminController(
            store, gateway, new ObjectMapper(), "merchant_test", "pro_test");

    @BeforeEach void registerFixture() {
        when(store.register(fixture, "merchant_test", "pro_test")).thenReturn(true);
        when(store.registered(fixture, "merchant_test", "pro_test")).thenReturn(true);
    }

    @SuppressWarnings("unchecked")
    private HttpResponse<String> response(String body) {
        HttpResponse<String> r = mock(HttpResponse.class);
        when(r.body()).thenReturn(body);
        return r;
    }

    private String payment(String status, String merchant, long received) {
        return """
            {"payment_id":"%s","merchant_id":"%s","profile_id":"pro_test","currency":"INR",
            "amount":1000,"amount_received":%d,"status":"%s","payment_method_type":"upi_intent",
            "client_secret":"must-not-be-returned",
            "payment_link":{"link":"https://sandbox.hyperswitch.io/payment_link/test"}}
            """.formatted(HyperswitchSandboxClient.paymentId(fixture), merchant, received, status);
    }

    @Test void createsOnlyFixedAmountAndDoesNotExposeClientSecret() throws Exception {
        doReturn(response(payment("requires_payment_method", "merchant_test", 0))).when(gateway).createUpi(fixture, BigDecimal.TEN, "pro_test");
        var result = controller.create(fixture);
        assertThat(result.capturedVerified()).isFalse();
        assertThat(result.checkoutUrl()).startsWith("https://sandbox.hyperswitch.io/");
        assertThat(new ObjectMapper().writeValueAsString(result)).doesNotContain("must-not-be-returned");
        verify(gateway).createUpi(fixture, BigDecimal.TEN, "pro_test");
    }

    @Test void pendingPaymentCannotRefund() throws Exception {
        doReturn(response(payment("processing", "merchant_test", 0))).when(gateway).retrieve(fixture);
        assertThatThrownBy(() -> controller.refund(fixture))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(gateway, never()).refund(any(), any());
    }

    @Test void wrongMerchantCannotRefund() throws Exception {
        doReturn(response(payment("succeeded", "wrong_merchant", 1000))).when(gateway).retrieve(fixture);
        assertThatThrownBy(() -> controller.refund(fixture))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verify(gateway, never()).refund(any(), any());
    }

    @Test void verifiedCaptureCanRequestSyntheticRefundButPendingIsNotRefunded() throws Exception {
        doReturn(response(payment("succeeded", "merchant_test", 1000))).when(gateway).retrieve(fixture);
        String result = """
            {"refund_id":"%s","payment_id":"%s","profile_id":"pro_test","currency":"INR","amount":1000,"status":"pending"}
            """.formatted(HyperswitchSandboxClient.refundId(fixture), HyperswitchSandboxClient.paymentId(fixture));
        doReturn(response(result)).when(gateway).refund(fixture, BigDecimal.TEN);
        var refund = controller.refund(fixture);
        assertThat(refund.refundedVerified()).isFalse();
        assertThat(refund.providerStatus()).isEqualTo("pending");
        verify(gateway).refund(fixture, BigDecimal.TEN);
    }

    @Test void malformedResponseIsBadGateway() throws Exception {
        doReturn(response("not-json")).when(gateway).retrieve(fixture);
        assertThatThrownBy(() -> controller.retrieve(fixture))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
    }

    @Test void unknownFixtureCannotCallProvider() {
        when(store.registered(fixture, "merchant_test", "pro_test")).thenReturn(false);
        assertThatThrownBy(() -> controller.retrieve(fixture))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        verifyNoInteractions(gateway);
    }

    @Test void reconciliationRecordsVerifiedProviderEvidenceOnly() throws Exception {
        doReturn(response(payment("succeeded", "merchant_test", 1000))).when(gateway).retrieve(fixture);
        var result = controller.reconcile(fixture);
        assertThat(result.capturedVerified()).isTrue();
        assertThat(result.checkoutUrl()).isNull();
        verify(store).observe(fixture, "merchant_test", "pro_test", "payment_details", "succeeded", true);
    }

    @Test void malformedReconciliationDoesNotPersistEvidence() throws Exception {
        doReturn(response(payment("succeeded", "other", 1000))).when(gateway).retrieve(fixture);
        assertThatThrownBy(() -> controller.reconcile(fixture)).isInstanceOf(ResponseStatusException.class);
        verify(store, never()).observe(any(), anyString(), anyString(), anyString(), anyString(), anyBoolean());
    }

    @Test void offlineEvidenceChecks() throws Exception { SandboxPaymentEvidenceCheck.main(new String[0]); }
}
