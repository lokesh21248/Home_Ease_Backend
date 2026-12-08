-- V31: Worker Wallet Withdrawal Metadata, Notification/Language Preferences & Support Tickets
-- Pure idempotent SQL (zero DO $$ blocks) for Supabase SQL Editor and Flyway compatibility.

ALTER TABLE workers
    ADD COLUMN IF NOT EXISTS preferred_language VARCHAR(10) NOT NULL DEFAULT 'en',
    ADD COLUMN IF NOT EXISTS push_notifications_enabled BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN IF NOT EXISTS sound_alerts_enabled BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN IF NOT EXISTS sms_updates_enabled BOOLEAN NOT NULL DEFAULT true;

ALTER TABLE worker_payout_batches
    ADD COLUMN IF NOT EXISTS bank_account_no VARCHAR(30),
    ADD COLUMN IF NOT EXISTS bank_ifsc VARCHAR(20),
    ADD COLUMN IF NOT EXISTS payout_method VARCHAR(30) DEFAULT 'IMPS',
    ADD COLUMN IF NOT EXISTS requested_by_user_id UUID;

CREATE TABLE IF NOT EXISTS worker_support_tickets (
    ticket_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    worker_id UUID NOT NULL REFERENCES workers(worker_id) ON DELETE CASCADE,
    user_id UUID REFERENCES users(user_id) ON DELETE SET NULL,
    booking_id UUID REFERENCES bookings(booking_id) ON DELETE SET NULL,
    category VARCHAR(50) NOT NULL DEFAULT 'GENERAL',
    subject VARCHAR(160) NOT NULL,
    message TEXT NOT NULL,
    status VARCHAR(30) NOT NULL DEFAULT 'OPEN',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_worker_support_tickets_worker_created
    ON worker_support_tickets (worker_id, created_at DESC);
