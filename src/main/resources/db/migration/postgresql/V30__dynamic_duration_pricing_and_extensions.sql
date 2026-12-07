-- V30: Dynamic Service Duration & Pricing Management + Worker Time Extension Requests
-- Safe, additive, idempotent migration (pure SQL — zero DO $$ blocks for Supabase SQL Editor compatibility).

-- 1. Extend services table with dynamic duration & extension configuration
ALTER TABLE services
    ADD COLUMN IF NOT EXISTS duration_unit VARCHAR(16) NOT NULL DEFAULT 'MINUTES',
    ADD COLUMN IF NOT EXISTS duration_interval_minutes INTEGER NOT NULL DEFAULT 30,
    ADD COLUMN IF NOT EXISTS default_duration_minutes INTEGER NOT NULL DEFAULT 60,
    ADD COLUMN IF NOT EXISTS hourly_price NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS allow_additional_time BOOLEAN NOT NULL DEFAULT true,
    ADD COLUMN IF NOT EXISTS max_extension_minutes INTEGER NOT NULL DEFAULT 120;

ALTER TABLE services DROP CONSTRAINT IF EXISTS chk_services_pricing_type;
ALTER TABLE services ADD CONSTRAINT chk_services_pricing_type
    CHECK (pricing_type IN ('FIXED', 'HOURLY', 'BASE_PLUS_ADDITIONAL', 'PER_UNIT', 'STARTING_FROM'));

ALTER TABLE sub_services DROP CONSTRAINT IF EXISTS chk_sub_services_pricing_type;
ALTER TABLE sub_services ADD CONSTRAINT chk_sub_services_pricing_type
    CHECK (pricing_type IN ('FIXED', 'HOURLY', 'BASE_PLUS_ADDITIONAL', 'PER_UNIT', 'STARTING_FROM'));

ALTER TABLE services DROP CONSTRAINT IF EXISTS chk_services_duration_unit;
ALTER TABLE services ADD CONSTRAINT chk_services_duration_unit
    CHECK (duration_unit IN ('MINUTES', 'HOURS'));

ALTER TABLE services DROP CONSTRAINT IF EXISTS chk_services_duration_interval;
ALTER TABLE services ADD CONSTRAINT chk_services_duration_interval
    CHECK (duration_interval_minutes >= 5 AND max_extension_minutes >= 0);

UPDATE services
SET duration_interval_minutes = GREATEST(5, COALESCE(NULLIF(duration_interval_minutes, 0), NULLIF(additional_interval_minutes, 0), 30)),
    default_duration_minutes = GREATEST(1, COALESCE(NULLIF(default_duration_minutes, 0), NULLIF(min_duration_minutes, 0), NULLIF(estimated_minutes, 0), 60)),
    hourly_price = CASE
        WHEN UPPER(COALESCE(pricing_type, 'FIXED')) = 'HOURLY' AND hourly_price IS NULL
            THEN COALESCE(base_price, 0.00)
        ELSE hourly_price
    END;

-- 2. Extend service_durations (preserving all foreign keys from booking_cart_items)
ALTER TABLE service_durations
    ADD COLUMN IF NOT EXISTS is_default BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS worker_payout NUMERIC(10, 2),
    ADD COLUMN IF NOT EXISTS pricing_mode VARCHAR(30) NOT NULL DEFAULT 'AUTO';

-- Deduplicate any repeated (service_id, minutes) rows before adding unique index
DELETE FROM service_durations sd
USING (
    SELECT duration_id,
           ROW_NUMBER() OVER (PARTITION BY service_id, minutes ORDER BY is_active DESC, display_order ASC, created_at ASC) AS rn
    FROM service_durations
) dup
WHERE sd.duration_id = dup.duration_id
  AND dup.rn > 1;

CREATE UNIQUE INDEX IF NOT EXISTS uq_service_durations_service_minutes
    ON service_durations (service_id, minutes);

CREATE INDEX IF NOT EXISTS idx_service_durations_default
    ON service_durations (service_id, is_default, is_active);

-- Ensure each service that has active duration options has at least one marked default
UPDATE service_durations sd
SET is_default = true
FROM (
    SELECT DISTINCT ON (service_id) duration_id
    FROM service_durations
    WHERE is_active = true
    ORDER BY service_id, is_default DESC, display_order ASC, minutes ASC
) chosen
WHERE sd.duration_id = chosen.duration_id
  AND NOT EXISTS (
      SELECT 1 FROM service_durations d2
      WHERE d2.service_id = sd.service_id AND d2.is_default = true
  );

-- Backfill nullable worker_payout on existing service_durations using parent service ratio
UPDATE service_durations sd
SET worker_payout = COALESCE(
        sd.worker_payout,
        ROUND(
            sd.price * CASE
                WHEN s.base_price IS NOT NULL AND s.base_price > 0 AND s.worker_payout IS NOT NULL
                    THEN LEAST(1.0, GREATEST(0.0, s.worker_payout / s.base_price))
                ELSE 0.80
            END,
            2
        )
    )
FROM services s
WHERE sd.service_id = s.service_id
  AND sd.worker_payout IS NULL;

-- Provide canonical read view alias service_duration_options alongside service_durations
CREATE OR REPLACE VIEW service_duration_options AS
SELECT
    duration_id,
    service_id,
    minutes,
    label,
    price,
    original_price,
    worker_payout,
    is_default,
    is_popular,
    is_active,
    display_order,
    pricing_mode,
    created_at,
    updated_at
FROM service_durations;

-- 3. Extend bookings table with immutable duration/buffer snapshots and extension tracking
ALTER TABLE bookings
    ADD COLUMN IF NOT EXISTS worker_buffer_minutes_snapshot INTEGER NOT NULL DEFAULT 15,
    ADD COLUMN IF NOT EXISTS confirmed_duration_minutes INTEGER,
    ADD COLUMN IF NOT EXISTS extended_duration_minutes INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS expected_completion_at TIMESTAMPTZ;

UPDATE bookings b
SET worker_buffer_minutes_snapshot = COALESCE(
        b.worker_buffer_minutes_snapshot,
        (SELECT COALESCE(s.buffer_duration_minutes, 15) FROM services s WHERE s.service_id = b.service_id),
        15
    ),
    confirmed_duration_minutes = COALESCE(
        b.confirmed_duration_minutes,
        b.duration_minutes,
        CASE
            WHEN b.scheduled_end_at IS NOT NULL AND b.scheduled_at IS NOT NULL
                THEN GREATEST(1, CAST(EXTRACT(EPOCH FROM (b.scheduled_end_at - b.scheduled_at)) / 60 AS INTEGER))
            ELSE 60
        END
    ),
    extended_duration_minutes = COALESCE(b.extended_duration_minutes, 0),
    expected_completion_at = COALESCE(
        b.expected_completion_at,
        b.scheduled_end_at,
        CASE
            WHEN b.scheduled_at IS NOT NULL
                THEN b.scheduled_at + (COALESCE(b.duration_minutes, 60) * INTERVAL '1 minute')
            ELSE NULL
        END
    );

-- 4. Worker Additional Service Duration (Time Extension) Requests
CREATE TABLE IF NOT EXISTS booking_duration_extensions (
    extension_id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    booking_id                 UUID NOT NULL REFERENCES bookings(booking_id) ON DELETE CASCADE,
    worker_id                  UUID NOT NULL REFERENCES workers(worker_id) ON DELETE CASCADE,
    customer_id                UUID NOT NULL REFERENCES users(user_id) ON DELETE CASCADE,
    additional_minutes         INTEGER NOT NULL CHECK (additional_minutes > 0),
    base_additional_amount     NUMERIC(10, 2) NOT NULL CHECK (base_additional_amount >= 0),
    tax_amount                 NUMERIC(10, 2) NOT NULL DEFAULT 0.00 CHECK (tax_amount >= 0),
    total_additional_amount    NUMERIC(10, 2) NOT NULL CHECK (total_additional_amount >= 0),
    worker_payout_delta        NUMERIC(10, 2) NOT NULL DEFAULT 0.00 CHECK (worker_payout_delta >= 0),
    platform_commission_delta  NUMERIC(10, 2) NOT NULL DEFAULT 0.00 CHECK (platform_commission_delta >= 0),
    status                     VARCHAR(20) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    reason                     TEXT,
    rejection_reason           TEXT,
    previous_duration_minutes  INTEGER,
    proposed_duration_minutes  INTEGER,
    previous_scheduled_end_at  TIMESTAMPTZ,
    proposed_scheduled_end_at  TIMESTAMPTZ,
    requested_at               TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    responded_at               TIMESTAMPTZ,
    responded_by               UUID
);

CREATE INDEX IF NOT EXISTS idx_bde_booking_status
    ON booking_duration_extensions (booking_id, status, requested_at DESC);

CREATE INDEX IF NOT EXISTS idx_bde_worker_status
    ON booking_duration_extensions (worker_id, status, requested_at DESC);
