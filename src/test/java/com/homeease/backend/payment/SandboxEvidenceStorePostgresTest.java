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
}
