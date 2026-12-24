package com.homeease.backend.payment;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Sandbox evidence only. Every statement targets a dedicated sandbox table. */
@Repository
@Profile("payment-sandbox & !prod & !production")
@ConditionalOnProperty(name = "homeease.payment-sandbox.enabled", havingValue = "true")
public class SandboxEvidenceStore {
    private final JdbcTemplate jdbc;

    public SandboxEvidenceStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Receipt(String eventId, String eventType, String resourceType, Instant receivedAt) {}
    public record Observation(String resourceType, String providerStatus, boolean verifiedSuccess, Instant observedAt) {}
    public record History(List<Receipt> receipts, List<Observation> observations) {}
    enum ReceiptResult { NEW, DUPLICATE, CONFLICT }

    boolean register(UUID fixture, String merchant, String profile) {
        jdbc.update("""
            INSERT INTO payment_sandbox_fixture(fixture_id, merchant_id, profile_id)
            VALUES (?, ?, ?) ON CONFLICT (fixture_id) DO NOTHING
            """, fixture, merchant, profile);
        return registered(fixture, merchant, profile);
    }

    boolean registered(UUID fixture, String merchant, String profile) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM payment_sandbox_fixture
              WHERE fixture_id = ? AND merchant_id = ? AND profile_id = ?)
            """, Boolean.class, fixture, merchant, profile));
    }

    ReceiptResult record(String merchant, String profile, SandboxWebhookEvent event) {
        int inserted = jdbc.update("""
            INSERT INTO payment_sandbox_webhook_receipt
              (merchant_id, profile_id, event_id, fixture_id, event_type, resource_type, body_sha256)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (merchant_id, profile_id, event_id) DO NOTHING
            """, merchant, profile, event.eventId(), event.fixture(), event.eventType(), event.resourceType(), event.bodySha256());
        if (inserted == 1) return ReceiptResult.NEW;
        String existing = jdbc.queryForObject("""
            SELECT body_sha256 FROM payment_sandbox_webhook_receipt
              WHERE merchant_id = ? AND profile_id = ? AND event_id = ?
            """, String.class, merchant, profile, event.eventId());
        return event.bodySha256().equals(existing) ? ReceiptResult.DUPLICATE : ReceiptResult.CONFLICT;
    }

    void observe(UUID fixture, String merchant, String profile, String resourceType, String status, boolean verified) {
        jdbc.update("""
            INSERT INTO payment_sandbox_observation
              (fixture_id, merchant_id, profile_id, resource_type, provider_status, verified_success)
            VALUES (?, ?, ?, ?, ?, ?)
            """, fixture, merchant, profile, resourceType, status, verified);
    }

    History history(UUID fixture, String merchant, String profile) {
        List<Receipt> receipts = jdbc.query("""
            SELECT event_id, event_type, resource_type, received_at
              FROM payment_sandbox_webhook_receipt
              WHERE fixture_id = ? AND merchant_id = ? AND profile_id = ?
              ORDER BY received_at DESC, event_id DESC LIMIT 100
            """, (r, i) -> new Receipt(r.getString(1), r.getString(2), r.getString(3), r.getTimestamp(4).toInstant()),
            fixture, merchant, profile);
        List<Observation> observations = jdbc.query("""
            SELECT resource_type, provider_status, verified_success, observed_at
              FROM payment_sandbox_observation
              WHERE fixture_id = ? AND merchant_id = ? AND profile_id = ?
              ORDER BY observation_id DESC LIMIT 100
            """, (r, i) -> new Observation(r.getString(1), r.getString(2), r.getBoolean(3), r.getTimestamp(4).toInstant()),
            fixture, merchant, profile);
        return new History(receipts, observations);
    }
}
