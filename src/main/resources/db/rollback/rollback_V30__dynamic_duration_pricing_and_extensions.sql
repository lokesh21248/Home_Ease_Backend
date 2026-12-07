-- Rollback script for V30__dynamic_duration_pricing_and_extensions.sql
DROP TABLE IF EXISTS booking_duration_extensions;

ALTER TABLE bookings
    DROP COLUMN IF EXISTS expected_completion_at,
    DROP COLUMN IF EXISTS extended_duration_minutes,
    DROP COLUMN IF EXISTS confirmed_duration_minutes,
    DROP COLUMN IF EXISTS worker_buffer_minutes_snapshot;

DROP VIEW IF EXISTS service_duration_options;
DROP INDEX IF EXISTS uq_service_durations_service_minutes;
DROP INDEX IF EXISTS idx_service_durations_default;

ALTER TABLE service_durations
    DROP COLUMN IF EXISTS pricing_mode,
    DROP COLUMN IF EXISTS worker_payout,
    DROP COLUMN IF EXISTS is_default;

ALTER TABLE services
    DROP CONSTRAINT IF EXISTS chk_services_duration_interval,
    DROP CONSTRAINT IF EXISTS chk_services_duration_unit;

ALTER TABLE services
    DROP COLUMN IF EXISTS max_extension_minutes,
    DROP COLUMN IF EXISTS allow_additional_time,
    DROP COLUMN IF EXISTS hourly_price,
    DROP COLUMN IF EXISTS default_duration_minutes,
    DROP COLUMN IF EXISTS duration_interval_minutes,
    DROP COLUMN IF EXISTS duration_unit;
