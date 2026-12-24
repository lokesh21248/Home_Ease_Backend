package com.homeease.backend.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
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
    private final SandboxPaymentAdminController controller = new SandboxPaymentAdminController(
            gateway, new ObjectMapper(), "merchant_test", "pro_test");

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
        when(gateway.createUpi(fixture, BigDecimal.TEN, "pro_test"))
                .thenReturn(response(payment("requires_payment_method", "merchant_test", 0)));
        var result = controller.create(fixture);
        assertThat(result.capturedVerified()).isFalse();
        assertThat(result.checkoutUrl()).startsWith("https://sandbox.hyperswitch.io/");
        assertThat(new ObjectMapper().writeValueAsString(result)).doesNotContain("must-not-be-returned");
        verify(gateway).createUpi(fixture, BigDecimal.TEN, "pro_test");
    }

    @Test void pendingPaymentCannotRefund() throws Exception {
        when(gateway.retrieve(fixture)).thenReturn(response(payment("processing", "merchant_test", 0)));
        assertThatThrownBy(() -> controller.refund(fixture))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
        verify(gateway, never()).refund(any(), any());
    }

    @Test void wrongMerchantCannotRefund() throws Exception {
        when(gateway.retrieve(fixture)).thenReturn(response(payment("succeeded", "wrong_merchant", 1000)));
        assertThatThrownBy(() -> controller.refund(fixture))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verify(gateway, never()).refund(any(), any());
    }

    @Test void verifiedCaptureCanRequestSyntheticRefundButPendingIsNotRefunded() throws Exception {
        when(gateway.retrieve(fixture)).thenReturn(response(payment("succeeded", "merchant_test", 1000)));
        String result = """
            {"refund_id":"%s","payment_id":"%s","profile_id":"pro_test","currency":"INR","amount":1000,"status":"pending"}
            """.formatted(HyperswitchSandboxClient.refundId(fixture), HyperswitchSandboxClient.paymentId(fixture));
        when(gateway.refund(fixture, BigDecimal.TEN)).thenReturn(response(result));
        var refund = controller.refund(fixture);
        assertThat(refund.refundedVerified()).isFalse();
        assertThat(refund.providerStatus()).isEqualTo("pending");
        verify(gateway).refund(fixture, BigDecimal.TEN);
    }

    @Test void malformedResponseIsBadGateway() throws Exception {
        when(gateway.retrieve(fixture)).thenReturn(response("not-json"));
        assertThatThrownBy(() -> controller.retrieve(fixture))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
    }

    @Test void offlineEvidenceChecks() throws Exception { SandboxPaymentEvidenceCheck.main(new String[0]); }
}
