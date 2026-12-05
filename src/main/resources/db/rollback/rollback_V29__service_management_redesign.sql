-- Explicit Rollback Script for V29__service_management_redesign.sql
-- Reverses all V29 tables, constraints, indexes, and columns safely without altering historical bookings data.

DROP INDEX IF EXISTS idx_service_outbox_service;
DROP INDEX IF EXISTS idx_service_outbox_poll;
DROP TABLE IF EXISTS service_outbox_events;

DROP INDEX IF EXISTS idx_sap_service;
DROP INDEX IF EXISTS idx_sap_pincode_active;
DROP TABLE IF EXISTS service_available_pincodes;

DROP INDEX IF EXISTS idx_wse_worker_status;
DROP INDEX IF EXISTS idx_wse_service_status;
DROP TABLE IF EXISTS worker_service_eligibility;

ALTER TABLE booking_pricing_details
    DROP COLUMN IF EXISTS duration_minutes,
    DROP COLUMN IF EXISTS platform_commission_amount,
    DROP COLUMN IF EXISTS worker_payout_amount,
    DROP COLUMN IF EXISTS gst_percentage,
    DROP COLUMN IF EXISTS pricing_version;

ALTER TABLE bookings
    DROP COLUMN IF EXISTS confirmed_quote_reference,
    DROP COLUMN IF EXISTS quote_confirmed_at,
    DROP COLUMN IF EXISTS confirmed_quote_amount,
    DROP COLUMN IF EXISTS platform_commission_snapshot,
    DROP COLUMN IF EXISTS worker_payout_snapshot,
    DROP COLUMN IF EXISTS tax_amount,
    DROP COLUMN IF EXISTS duration_minutes,
    DROP COLUMN IF EXISTS pricing_type_snapshot,
    DROP COLUMN IF EXISTS pricing_version,
    DROP COLUMN IF EXISTS service_name_snapshot;

DROP INDEX IF EXISTS idx_services_status_active_order;
DROP INDEX IF EXISTS uq_services_service_code_upper;

ALTER TABLE services
    DROP CONSTRAINT IF EXISTS chk_services_gst,
    DROP CONSTRAINT IF EXISTS chk_services_duration_bounds,
    DROP CONSTRAINT IF EXISTS chk_services_gender_pref,
    DROP CONSTRAINT IF EXISTS chk_services_status;

ALTER TABLE services
    DROP COLUMN IF EXISTS published_at,
    DROP COLUMN IF EXISTS version,
    DROP COLUMN IF EXISTS pricing_version,
    DROP COLUMN IF EXISTS excluded_tasks,
    DROP COLUMN IF EXISTS included_tasks,
    DROP COLUMN IF EXISTS all_pincodes_enabled,
    DROP COLUMN IF EXISTS require_start_pin,
    DROP COLUMN IF EXISTS require_completion_photo,
    DROP COLUMN IF EXISTS equipment_requirements,
    DROP COLUMN IF EXISTS gender_preference,
    DROP COLUMN IF EXISTS eligible_skills,
    DROP COLUMN IF EXISTS buffer_duration_minutes,
    DROP COLUMN IF EXISTS min_notice_minutes,
    DROP COLUMN IF EXISTS advance_booking_days,
    DROP COLUMN IF EXISTS scheduled_booking_enabled,
    DROP COLUMN IF EXISTS instant_booking_enabled,
    DROP COLUMN IF EXISTS require_confirmed_quote,
    DROP COLUMN IF EXISTS platform_commission,
    DROP COLUMN IF EXISTS worker_payout,
    DROP COLUMN IF EXISTS gst_percentage,
    DROP COLUMN IF EXISTS additional_interval_price,
    DROP COLUMN IF EXISTS additional_interval_minutes,
    DROP COLUMN IF EXISTS max_duration_minutes,
    DROP COLUMN IF EXISTS min_duration_minutes,
    DROP COLUMN IF EXISTS mrp,
    DROP COLUMN IF EXISTS status,
    DROP COLUMN IF EXISTS service_code;

DELETE FROM catalog_migration_audit
WHERE source_type = 'SCHEMA_DEPENDENCY_AUDIT'
  AND source_id = '00000000-0000-0000-0000-000000000029'::uuid;
