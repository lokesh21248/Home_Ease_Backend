package com.homeease.backend.payment;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import static org.assertj.core.api.Assertions.assertThat;

class SandboxEvidenceStorePostgresTest {
    @Test void migrationAndConcurrentReceiptsDeduplicateInRealPostgres() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.start()) {
            var data = pg.getPostgresDatabase();
            try (Connection connection = data.getConnection()) {
                ScriptUtils.executeSqlScript(connection,
                        new ClassPathResource("db/migration/postgresql/V34__payment_sandbox_evidence.sql"));
            }
            JdbcTemplate jdbc = new JdbcTemplate(data);
            SandboxEvidenceStore store = new SandboxEvidenceStore(jdbc);
            UUID fixture = UUID.randomUUID();
            assertThat(store.register(fixture, "merchant_test", "pro_test")).isTrue();
            assertThat(store.register(fixture, "merchant_test", "pro_test")).isTrue();
            assertThat(store.register(fixture, "other_merchant", "pro_test")).isFalse();
            assertThat(store.registered(fixture, "merchant_test", "other_profile")).isFalse();

            var event = new SandboxWebhookEvent("evt_1", fixture, "payment_succeeded", "payment_details", "a".repeat(64));
            var pool = Executors.newFixedThreadPool(4);
            try {
                Callable<SandboxEvidenceStore.ReceiptResult> task = () -> store.record("merchant_test", "pro_test", event);
                var results = pool.invokeAll(List.of(task, task, task, task), 30, TimeUnit.SECONDS);
                int created = 0;
                for (var result : results) {
                    if (result.get() == SandboxEvidenceStore.ReceiptResult.NEW) created++;
                    else assertThat(result.get()).isEqualTo(SandboxEvidenceStore.ReceiptResult.DUPLICATE);
                }
                assertThat(created).isEqualTo(1);
            } finally {
                pool.shutdownNow();
            }
            assertThat(store.record("merchant_test", "pro_test",
                    new SandboxWebhookEvent("evt_1", fixture, "payment_failed", "payment_details", "b".repeat(64))))
                    .isEqualTo(SandboxEvidenceStore.ReceiptResult.CONFLICT);
            assertThat(store.history(fixture, "merchant_test", "pro_test").receipts()).hasSize(1);
            assertThat(store.history(fixture, "merchant_test", "pro_test").observations()).isEmpty();
            store.observe(fixture, "merchant_test", "pro_test", "payment_details", "succeeded", true);
            store.observe(fixture, "merchant_test", "pro_test", "payment_details", "processing", false);
            var history = store.history(fixture, "merchant_test", "pro_test");
            assertThat(history.observations()).hasSize(2);
            assertThat(history.observations().get(0).verifiedSuccess()).isFalse();
            assertThat(history.observations().get(1).verifiedSuccess()).isTrue();
            assertThat(store.history(fixture, "merchant_test", "other_profile").receipts()).isEmpty();
            assertThat(store.history(fixture, "merchant_test", "other_profile").observations()).isEmpty();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_sandbox_webhook_receipt", Long.class)).isEqualTo(1L);
        }
    }

    @Test void syntheticCheckoutWebhookAndRefundLifecyclePersistsOnlyVerifiedObservations() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.start()) {
            var data = pg.getPostgresDatabase();
            try (Connection c = data.getConnection()) {
                ScriptUtils.executeSqlScript(c,
                        new ClassPathResource("db/migration/postgresql/V34__payment_sandbox_evidence.sql"));
            }
            JdbcTemplate jdbc = new JdbcTemplate(data);
            SandboxEvidenceStore store = new SandboxEvidenceStore(jdbc);
            UUID fixture = UUID.randomUUID();
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var gateway = org.mockito.Mockito.mock(HyperswitchSandboxClient.class);
            var admin = new SandboxPaymentAdminController(store, gateway, mapper, "merchant_test", "pro_test");
            String secret = "synthetic-local-only-hash-key-32-bytes";
            var webhook = new SandboxWebhookController(store, mapper, "merchant_test", "pro_test", secret);

            var pending = payment(fixture, "processing", 0);
            var captured = payment(fixture, "succeeded", 1000);
            org.mockito.Mockito.doReturn(response(pending)).when(gateway)
                    .createUpi(fixture, java.math.BigDecimal.TEN, "pro_test");
            org.mockito.Mockito.doReturn(response(pending)).when(gateway).retrieve(fixture);
            assertThat(admin.create(fixture).capturedVerified()).isFalse();
            assertThat(admin.reconcile(fixture).capturedVerified()).isFalse();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> admin.refund(fixture))
                    .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT));
            org.mockito.Mockito.verify(gateway, org.mockito.Mockito.never())
                    .refund(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

            byte[] event = """
                    {"merchant_id":"merchant_test","event_id":"evt_capture","event_type":"payment_succeeded",
                     "content":{"type":"payment_details","object":{"payment_id":"%s","profile_id":"pro_test"}}}
                    """.formatted(HyperswitchSandboxClient.paymentId(fixture)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String signature = sign(event, secret);
            assertThat(webhook.receiveBody("0".repeat(128), event).getStatusCode().value()).isEqualTo(401);
            assertThat(webhook.receiveBody(signature, event).getStatusCode().value()).isEqualTo(204);
            assertThat(webhook.receiveBody(signature, event).getStatusCode().value()).isEqualTo(204);
            assertThat(admin.history(fixture).receipts()).hasSize(1);
            assertThat(admin.history(fixture).observations()).hasSize(1);
            // Even a valid signed success event cannot make a pending provider response successful.
            assertThat(admin.reconcile(fixture).capturedVerified()).isFalse();

            org.mockito.Mockito.doReturn(response(captured)).when(gateway).retrieve(fixture);
            assertThat(admin.reconcile(fixture).capturedVerified()).isTrue();
            org.mockito.Mockito.doReturn(response(refund(fixture, "pending"))).when(gateway)
                    .refund(fixture, java.math.BigDecimal.TEN);
            assertThat(admin.refund(fixture).refundedVerified()).isFalse();
            org.mockito.Mockito.doReturn(response(refund(fixture, "succeeded"))).when(gateway)
                    .retrieveRefund(fixture);
            assertThat(admin.reconcileRefund(fixture).refundedVerified()).isTrue();

            var history = admin.history(fixture);
            assertThat(history.receipts()).hasSize(1);
            assertThat(history.observations()).hasSize(4);
            assertThat(history.observations().stream().filter(SandboxEvidenceStore.Observation::verifiedSuccess).count())
                    .isEqualTo(2L);
            assertThat(jdbc.queryForList("SELECT tablename FROM pg_tables WHERE schemaname = 'public'", String.class))
                    .containsExactlyInAnyOrder("payment_sandbox_fixture", "payment_sandbox_webhook_receipt",
                            "payment_sandbox_observation");
        }
    }

    private static String payment(UUID fixture, String status, int captured) {
        return """
                {"payment_id":"%s","merchant_id":"merchant_test","profile_id":"pro_test","currency":"INR",
                 "amount":1000,"amount_received":%d,"status":"%s","payment_method_type":"upi_intent"}
                """.formatted(HyperswitchSandboxClient.paymentId(fixture), captured, status);
    }

    private static String refund(UUID fixture, String status) {
        return """
                {"refund_id":"%s","payment_id":"%s","profile_id":"pro_test","currency":"INR",
                 "amount":1000,"status":"%s"}
                """.formatted(HyperswitchSandboxClient.refundId(fixture), HyperswitchSandboxClient.paymentId(fixture), status);
    }

    @SuppressWarnings("unchecked")
    private static java.net.http.HttpResponse<String> response(String body) {
        java.net.http.HttpResponse<String> r = org.mockito.Mockito.mock(java.net.http.HttpResponse.class);
        org.mockito.Mockito.when(r.body()).thenReturn(body);
        return r;
    }

    private static String sign(byte[] body, String key) throws Exception {
        var mac = javax.crypto.Mac.getInstance("HmacSHA512");
        mac.init(new javax.crypto.spec.SecretKeySpec(key.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA512"));
        return java.util.HexFormat.of().formatHex(mac.doFinal(body));
    }
}
