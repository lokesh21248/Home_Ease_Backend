-- V29: Pronto-inspired Service Management Redesign, Pricing Synchronization,
-- Worker-Service Eligibility, Pincode Availability, and Immutable Booking Snapshots.
-- Safe, additive migration preserving all existing bookings, sub_services, and worker assignments.

-- 0. Idempotent V28 prerequisites (allows safe execution even if V29 is run manually before V28 in Supabase SQL Editor)
ALTER TABLE services
    ADD COLUMN IF NOT EXISTS slug VARCHAR(160),
    ADD COLUMN IF NOT EXISTS base_price NUMERIC(10, 2) NOT NULL DEFAULT 0.00,
    ADD COLUMN IF NOT EXISTS estimated_minutes INTEGER NOT NULL DEFAULT 60,
    ADD COLUMN IF NOT EXISTS pricing_type VARCHAR(30) NOT NULL DEFAULT 'FIXED',
    ADD COLUMN IF NOT EXISTS booking_types VARCHAR(60) DEFAULT 'INSTANT,SCHEDULED',
    ADD COLUMN IF NOT EXISTS is_featured BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS display_order INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS default_sub_service_id UUID,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

CREATE TABLE IF NOT EXISTS catalog_migration_audit (
    audit_id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    source_type            VARCHAR(40) NOT NULL,
    source_id              UUID NOT NULL,
    canonical_service_id   UUID REFERENCES services(service_id) ON DELETE SET NULL,
    default_sub_service_id UUID REFERENCES sub_services(sub_service_id) ON DELETE SET NULL,
    action_taken           VARCHAR(80) NOT NULL,
    details                TEXT,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_catalog_migration_audit_source UNIQUE (source_type, source_id)
);

-- 1. Extend canonical services table
ALTER TABLE services
    ADD COLUMN IF NOT EXISTS service_code VARCHAR(40),
    ADD COLUMN IF NOT EXISTS status VARCHAR(20) NOT NULL DEFAULT 'PUBLISHED',
    ADD COLUMN IF NOT EXISTS mrp NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS min_duration_minutes INTEGER NOT NULL DEFAULT 60,
    ADD COLUMN IF NOT EXISTS max_duration_minutes INTEGER NOT NULL DEFAULT 240,
    ADD COLUMN IF NOT EXISTS additional_interval_minutes INTEGER NOT NULL DEFAULT 30,
    ADD COLUMN IF NOT EXISTS additional_interval_price NUMERIC(10, 2) NOT NULL DEFAULT 0.00,
    ADD COLUMN IF NOT EXISTS gst_percentage NUMERIC(5, 2),
    ADD COLUMN IF NOT EXISTS worker_payout NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS platform_commission NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS require_confirmed_quote BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS instant_booking_enabled BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN IF NOT EXISTS scheduled_booking_enabled BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN IF NOT EXISTS advance_booking_days INTEGER NOT NULL DEFAULT 14,
    ADD COLUMN IF NOT EXISTS min_notice_minutes INTEGER NOT NULL DEFAULT 30,
    ADD COLUMN IF NOT EXISTS buffer_duration_minutes INTEGER NOT NULL DEFAULT 15,
    ADD COLUMN IF NOT EXISTS eligible_skills JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS gender_preference VARCHAR(20) NOT NULL DEFAULT 'ANY',
    ADD COLUMN IF NOT EXISTS equipment_requirements TEXT,
    ADD COLUMN IF NOT EXISTS require_completion_photo BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS require_start_pin BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN IF NOT EXISTS all_pincodes_enabled BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN IF NOT EXISTS included_tasks JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS excluded_tasks JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN IF NOT EXISTS pricing_version INTEGER NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS published_at TIMESTAMPTZ;

-- 2. Backfill new service columns deterministically for existing services (pure set-based SQL)
UPDATE services s
SET slug = COALESCE(
        NULLIF(TRIM(s.slug), ''),
        LOWER(TRIM(BOTH '-' FROM COALESCE(NULLIF(regexp_replace(COALESCE(s.name, 'service'), '[^A-Za-z0-9]+', '-', 'g'), ''), 'service')))
            || '-' || LOWER(LEFT(REPLACE(s.service_id::text, '-', ''), 6))
    ),
    service_code = CASE
        WHEN s.service_code IS NULL OR TRIM(s.service_code) = '' THEN
            'SVC-' || LEFT(
                COALESCE(
                    NULLIF(UPPER(regexp_replace(COALESCE(NULLIF(TRIM(s.slug), ''), s.name, 'SVC'), '[^A-Za-z0-9]+', '', 'g')), ''),
                    'SVC'
                ),
                8
            ) || '-' || UPPER(LEFT(REPLACE(s.service_id::text, '-', ''), 8))
        ELSE UPPER(TRIM(s.service_code))
    END,
    status = CASE
        WHEN COALESCE(s.is_active, true) = true THEN 'PUBLISHED'
        ELSE 'ARCHIVED'
    END,
    published_at = CASE
        WHEN COALESCE(s.is_active, true) = true THEN COALESCE(s.published_at, s.updated_at, s.created_at, NOW())
        ELSE s.published_at
    END,
    min_duration_minutes = GREATEST(1, COALESCE(NULLIF(s.estimated_minutes, 0), 60)),
    max_duration_minutes = GREATEST(
        GREATEST(1, COALESCE(NULLIF(s.estimated_minutes, 0), 60)),
        COALESCE(s.max_duration_minutes, 240)
    ),
    additional_interval_minutes = GREATEST(15, COALESCE(s.additional_interval_minutes, 30)),
    additional_interval_price = COALESCE(
        NULLIF(s.additional_interval_price, 0),
        CASE
            WHEN UPPER(COALESCE(s.pricing_type, 'FIXED')) = 'HOURLY'
                THEN ROUND(COALESCE(s.base_price, 0.00) / 2.0, 2)
            ELSE 0.00
        END
    ),
    worker_payout = COALESCE(s.worker_payout, ROUND(COALESCE(s.base_price, 0.00) * 0.80, 2)),
    platform_commission = COALESCE(
        s.platform_commission,
        GREATEST(0.00, ROUND(COALESCE(s.base_price, 0.00) - COALESCE(s.worker_payout, ROUND(COALESCE(s.base_price, 0.00) * 0.80, 2)), 2))
    ),
    require_confirmed_quote = CASE
        WHEN UPPER(COALESCE(s.pricing_type, 'FIXED')) = 'STARTING_FROM' THEN true
        ELSE COALESCE(s.require_confirmed_quote, false)
    END,
    instant_booking_enabled = CASE
        WHEN COALESCE(s.booking_types, 'INSTANT,SCHEDULED') ILIKE '%INSTANT%' THEN true
        ELSE false
    END,
    scheduled_booking_enabled = CASE
        WHEN COALESCE(s.booking_types, 'INSTANT,SCHEDULED') ILIKE '%SCHEDULED%' THEN true
        ELSE false
    END,
    included_tasks = CASE
        WHEN jsonb_array_length(COALESCE(s.included_tasks, '[]'::jsonb)) = 0 THEN COALESCE(
            (SELECT jsonb_agg(COALESCE(NULLIF(TRIM(f.title), ''), f.description) ORDER BY f.display_order ASC)
             FROM service_features f
             WHERE f.service_id = s.service_id AND f.is_included = true),
            '[]'::jsonb
        )
        ELSE s.included_tasks
    END,
    excluded_tasks = CASE
        WHEN jsonb_array_length(COALESCE(s.excluded_tasks, '[]'::jsonb)) = 0 THEN COALESCE(
            (SELECT jsonb_agg(COALESCE(NULLIF(TRIM(f.title), ''), f.description) ORDER BY f.display_order ASC)
             FROM service_features f
             WHERE f.service_id = s.service_id AND f.is_included = false),
            '[]'::jsonb
        )
        ELSE s.excluded_tasks
    END;

ALTER TABLE services DROP CONSTRAINT IF EXISTS chk_services_status;
ALTER TABLE services ADD CONSTRAINT chk_services_status CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED'));

ALTER TABLE services DROP CONSTRAINT IF EXISTS chk_services_gender_pref;
ALTER TABLE services ADD CONSTRAINT chk_services_gender_pref CHECK (gender_preference IN ('ANY', 'MALE', 'FEMALE'));

ALTER TABLE services DROP CONSTRAINT IF EXISTS chk_services_duration_bounds;
ALTER TABLE services ADD CONSTRAINT chk_services_duration_bounds CHECK (min_duration_minutes >= 1 AND max_duration_minutes >= min_duration_minutes);

ALTER TABLE services DROP CONSTRAINT IF EXISTS chk_services_gst;
ALTER TABLE services ADD CONSTRAINT chk_services_gst CHECK (gst_percentage IS NULL OR (gst_percentage >= 0 AND gst_percentage <= 100));

CREATE UNIQUE INDEX IF NOT EXISTS uq_services_service_code_upper
    ON services (UPPER(service_code))
    WHERE service_code IS NOT NULL AND TRIM(service_code) <> '';

CREATE INDEX IF NOT EXISTS idx_services_status_active_order
    ON services (status, is_active, display_order, created_at);

-- 3. Worker-Service Eligibility Table (supports worker request + admin approval + assignments)
CREATE TABLE IF NOT EXISTS worker_service_eligibility (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    worker_id       UUID NOT NULL REFERENCES workers(worker_id) ON DELETE CASCADE,
    service_id      UUID NOT NULL REFERENCES services(service_id) ON DELETE CASCADE,
    approval_status VARCHAR(20) NOT NULL DEFAULT 'PENDING'
        CHECK (approval_status IN ('PENDING', 'APPROVED', 'REJECTED')),
    requested_by    VARCHAR(20) NOT NULL DEFAULT 'WORKER'
        CHECK (requested_by IN ('WORKER', 'ADMIN', 'MIGRATION')),
    approved_by     UUID,
    approved_at     TIMESTAMPTZ,
    notes           TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_worker_service_eligibility UNIQUE (worker_id, service_id)
);

CREATE INDEX IF NOT EXISTS idx_wse_service_status ON worker_service_eligibility (service_id, approval_status);
CREATE INDEX IF NOT EXISTS idx_wse_worker_status ON worker_service_eligibility (worker_id, approval_status);

-- Preserve all existing worker_services assignments as APPROVED eligibility records
INSERT INTO worker_service_eligibility (worker_id, service_id, approval_status, requested_by, approved_at, notes)
SELECT DISTINCT
    ws.worker_id,
    ss.service_id,
    'APPROVED',
    'MIGRATION',
    NOW(),
    'Backfilled from legacy worker_services link on V29 migration'
FROM worker_services ws
JOIN sub_services ss ON ss.sub_service_id = ws.sub_service_id
ON CONFLICT (worker_id, service_id) DO NOTHING;

-- 4. Pincode-based Service Availability Mapping
CREATE TABLE IF NOT EXISTS service_available_pincodes (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    service_id  UUID NOT NULL REFERENCES services(service_id) ON DELETE CASCADE,
    pincode_id  UUID REFERENCES serviceable_pincodes(pincode_id) ON DELETE SET NULL,
    pincode     VARCHAR(6) NOT NULL CHECK (pincode ~ '^[0-9]{6}$'),
    city_id     UUID REFERENCES cities(city_id) ON DELETE SET NULL,
    state_id    UUID REFERENCES states(state_id) ON DELETE SET NULL,
    is_active   BOOLEAN NOT NULL DEFAULT true,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_service_available_pincode UNIQUE (service_id, pincode)
);

CREATE INDEX IF NOT EXISTS idx_sap_pincode_active ON service_available_pincodes (pincode, is_active, service_id);
CREATE INDEX IF NOT EXISTS idx_sap_service ON service_available_pincodes (service_id, is_active);

-- 5. Transactional Outbox for Durable Service & Pricing Synchronization
CREATE TABLE IF NOT EXISTS service_outbox_events (
    event_id        UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    service_id      UUID NOT NULL,
    event_type      VARCHAR(64) NOT NULL,
    pricing_version INTEGER NOT NULL DEFAULT 1,
    payload         JSONB NOT NULL,
    status          VARCHAR(20) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
    attempt_count   INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_error      TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    published_at    TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_service_outbox_poll
    ON service_outbox_events (status, next_attempt_at, created_at);
CREATE INDEX IF NOT EXISTS idx_service_outbox_service
    ON service_outbox_events (service_id, created_at DESC);

-- 6. Immutable Booking Snapshot Columns (bookings & booking_pricing_details)
ALTER TABLE bookings
    ADD COLUMN IF NOT EXISTS service_id UUID REFERENCES services(service_id),
    ADD COLUMN IF NOT EXISTS service_name_snapshot VARCHAR(150),
    ADD COLUMN IF NOT EXISTS pricing_version INTEGER NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS pricing_type_snapshot VARCHAR(30),
    ADD COLUMN IF NOT EXISTS duration_minutes INTEGER,
    ADD COLUMN IF NOT EXISTS tax_amount NUMERIC(10, 2) NOT NULL DEFAULT 0.00,
    ADD COLUMN IF NOT EXISTS worker_payout_snapshot NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS platform_commission_snapshot NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS confirmed_quote_amount NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS quote_confirmed_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS confirmed_quote_reference VARCHAR(120);

ALTER TABLE booking_pricing_details
    ADD COLUMN IF NOT EXISTS pricing_version INTEGER NOT NULL DEFAULT 1,
    ADD COLUMN IF NOT EXISTS gst_percentage NUMERIC(5, 2) NOT NULL DEFAULT 18.00,
    ADD COLUMN IF NOT EXISTS worker_payout_amount NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS platform_commission_amount NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS duration_minutes INTEGER;

-- Backfill historical booking snapshots WITHOUT changing historical prices/amounts
UPDATE bookings b
SET tax_amount = bpd.tax_amount
FROM booking_pricing_details bpd
WHERE bpd.booking_id = b.booking_id
  AND COALESCE(b.tax_amount, 0.00) = 0.00
  AND COALESCE(bpd.tax_amount, 0.00) > 0.00;

UPDATE bookings b
SET service_name_snapshot = COALESCE(b.service_name_snapshot, s.name),
    pricing_type_snapshot = COALESCE(b.pricing_type_snapshot, s.pricing_type, 'FIXED'),
    duration_minutes = COALESCE(
        b.duration_minutes,
        CASE
            WHEN b.scheduled_end_at IS NOT NULL AND b.scheduled_at IS NOT NULL
                THEN GREATEST(1, CAST(EXTRACT(EPOCH FROM (b.scheduled_end_at - b.scheduled_at)) / 60 AS INTEGER))
            ELSE COALESCE(s.estimated_minutes, 60)
        END
    ),
    worker_payout_snapshot = COALESCE(
        b.worker_payout_snapshot,
        ROUND(GREATEST(0.00, COALESCE(b.total_amount, 0.00) - COALESCE(b.tax_amount, 0.00)) * 0.80, 2)
    ),
    platform_commission_snapshot = COALESCE(
        b.platform_commission_snapshot,
        GREATEST(
            0.00,
            GREATEST(0.00, COALESCE(b.total_amount, 0.00) - COALESCE(b.tax_amount, 0.00))
                - COALESCE(
                    b.worker_payout_snapshot,
                    ROUND(GREATEST(0.00, COALESCE(b.total_amount, 0.00) - COALESCE(b.tax_amount, 0.00)) * 0.80, 2)
                )
        )
    )
FROM services s
WHERE b.service_id = s.service_id
  AND (
      b.service_name_snapshot IS NULL
      OR b.pricing_type_snapshot IS NULL
      OR b.duration_minutes IS NULL
      OR b.worker_payout_snapshot IS NULL
      OR b.platform_commission_snapshot IS NULL
  );

UPDATE booking_pricing_details bpd
SET worker_payout_amount = COALESCE(bpd.worker_payout_amount, b.worker_payout_snapshot),
    platform_commission_amount = COALESCE(bpd.platform_commission_amount, b.platform_commission_snapshot),
    duration_minutes = COALESCE(bpd.duration_minutes, b.duration_minutes)
FROM bookings b
WHERE bpd.booking_id = b.booking_id
  AND (
      bpd.worker_payout_amount IS NULL
      OR bpd.platform_commission_amount IS NULL
      OR bpd.duration_minutes IS NULL
  );

-- 7. Record legacy schema dependency audit entry before any future drop of sub_services / explore_services
INSERT INTO catalog_migration_audit (source_type, source_id, action_taken, details)
VALUES (
    'SCHEMA_DEPENDENCY_AUDIT',
    '00000000-0000-0000-0000-000000000029'::uuid,
    'V29_LEGACY_DEPENDENCIES_RETAINED',
    'Preserved historical FKs on booking_services(sub_service_id), worker_services(sub_service_id), service_addons(sub_service_id), explore_services(category_id) while introducing service_code, pricing_version, worker_service_eligibility, service_available_pincodes, service_outbox_events, and immutable booking snapshots.'
)
ON CONFLICT (source_type, source_id) DO NOTHING;
