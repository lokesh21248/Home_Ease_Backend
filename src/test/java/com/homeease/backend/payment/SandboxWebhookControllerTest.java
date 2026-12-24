package com.homeease.backend.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SandboxWebhookControllerTest {
    private static final String SECRET = "synthetic-only-test-key-32-bytes-long";
    private static final UUID FIXTURE = UUID.fromString("12345678-1234-1234-1234-123456789abc");
    private final SandboxEvidenceStore store = mock(SandboxEvidenceStore.class);
    private final SandboxWebhookController controller = new SandboxWebhookController(store, new ObjectMapper(),
            "merchant_test", "pro_test", SECRET);

    @BeforeEach void registered() {
        when(store.registered(FIXTURE, "merchant_test", "pro_test")).thenReturn(true);
        when(store.record(eq("merchant_test"), eq("pro_test"), any())).thenReturn(SandboxEvidenceStore.ReceiptResult.NEW);
    }

    private byte[] body(String type, String resource, String profile) {
        return """
            {"merchant_id":"merchant_test","event_id":"evt_test_1","event_type":"%s",
             "content":{"type":"%s","object":{"payment_id":"%s","refund_id":"%s","profile_id":"%s",
               "status":"succeeded","customer_email":"not-stored@example.invalid"}}}
            """.formatted(type, resource, HyperswitchSandboxClient.paymentId(FIXTURE),
                HyperswitchSandboxClient.refundId(FIXTURE), profile).getBytes(StandardCharsets.UTF_8);
    }

    private String sign(byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        return HexFormat.of().formatHex(mac.doFinal(data));
    }

    @Test void signedPaymentIsOnlyAReceipt() throws Exception {
        byte[] data = body("payment_succeeded", "payment_details", "pro_test");
        assertThat(controller.receiveBody(sign(data), data).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(store).record(eq("merchant_test"), eq("pro_test"), argThat(e ->
                e.fixture().equals(FIXTURE) && e.eventId().equals("evt_test_1") && e.bodySha256().length() == 64));
        verify(store, never()).observe(any(), anyString(), anyString(), anyString(), anyString(), anyBoolean());
    }

    @Test void alteredBytesAndMissingHeaderRejected() throws Exception {
        byte[] data = body("payment_succeeded", "payment_details", "pro_test");
        String signature = sign(data);
        data[data.length - 1] = ' ';
        assertThat(controller.receiveBody(signature, data).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(controller.receiveBody(null, data).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        verifyNoInteractions(store);
    }

    @Test void crossProfileRejected() throws Exception {
        byte[] data = body("payment_succeeded", "payment_details", "other");
        assertThat(controller.receiveBody(sign(data), data).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(store);
    }

    @Test void crossMerchantRejected() throws Exception {
        byte[] data = new String(body("payment_succeeded", "payment_details", "pro_test"), StandardCharsets.UTF_8)
                .replace("merchant_test", "other").getBytes(StandardCharsets.UTF_8);
        assertThat(controller.receiveBody(sign(data), data).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(store);
    }

    @Test void refundIdentityMustMatch() throws Exception {
        byte[] data = new String(body("refund_succeeded", "refund_details", "pro_test"), StandardCharsets.UTF_8)
                .replace(HyperswitchSandboxClient.refundId(FIXTURE), "ref_wrong").getBytes(StandardCharsets.UTF_8);
        assertThat(controller.receiveBody(sign(data), data).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verifyNoInteractions(store);
    }

    @Test void unregisteredFixtureRejected() throws Exception {
        when(store.registered(FIXTURE, "merchant_test", "pro_test")).thenReturn(false);
        byte[] data = body("payment_succeeded", "payment_details", "pro_test");
        assertThat(controller.receiveBody(sign(data), data).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        verify(store, never()).record(anyString(), anyString(), any());
    }

    @Test void duplicateAcknowledgedButChangedEventIdConflictRejected() throws Exception {
        byte[] data = body("refund_succeeded", "refund_details", "pro_test");
        when(store.record(anyString(), anyString(), any())).thenReturn(SandboxEvidenceStore.ReceiptResult.DUPLICATE,
                SandboxEvidenceStore.ReceiptResult.CONFLICT);
        assertThat(controller.receiveBody(sign(data), data).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(controller.receiveBody(sign(data), data).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test void databaseUnavailableIsRetryable() throws Exception {
        byte[] data = body("payment_succeeded", "payment_details", "pro_test");
        when(store.record(anyString(), anyString(), any())).thenThrow(new DataAccessResourceFailureException("db unavailable"));
        assertThat(controller.receiveBody(sign(data), data).getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test void malformedAndDuplicateJsonKeysRejected() throws Exception {
        byte[] malformed = "{\"merchant_id\":\"merchant_test\",\"merchant_id\":\"merchant_test\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(controller.receiveBody(sign(malformed), malformed).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verifyNoInteractions(store);
    }

    @Test void oversizedBodyRejectedBeforeStorage() throws Exception {
        var request = new MockHttpServletRequest();
        request.setContent(new byte[SandboxWebhookController.MAX_BODY + 1]);
        assertThat(controller.receive("a".repeat(128), request).getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        verifyNoInteractions(store);
    }
}
