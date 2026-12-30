-- HomeEase PostgreSQL Migration V35: Hold ownership and service tracking on booking_slots
-- Purely additive (nullable columns + indexes) for zero-downtime deployment.
-- Enables worker-slot-aware temporary holds owned by the reserving customer without
-- partitioning capacity by customer pincode.

ALTER TABLE booking_slots
    ADD COLUMN IF NOT EXISTS holder_user_id UUID;

ALTER TABLE booking_slots
    ADD COLUMN IF NOT EXISTS service_id UUID;

CREATE INDEX IF NOT EXISTS idx_booking_slots_worker_active_hold
    ON booking_slots (worker_id, status, locked_until);

CREATE INDEX IF NOT EXISTS idx_booking_slots_service_date_status
    ON booking_slots (service_id, slot_date, status, locked_until);
