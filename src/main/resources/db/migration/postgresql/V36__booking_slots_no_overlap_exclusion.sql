-- Prevent overlapping active (RESERVED / CONFIRMED) booking_slots for the same worker at the DB level.
-- btree_gist is already enabled in V11; re-ensure safely in case of partial schema setups.
CREATE EXTENSION IF NOT EXISTS btree_gist;

-- Mark any already-expired temporary holds as EXPIRED before enforcing the exclusion constraint.
UPDATE booking_slots
SET status = 'EXPIRED'
WHERE status = 'RESERVED'
  AND locked_until IS NOT NULL
  AND locked_until <= CURRENT_TIMESTAMP;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'excl_booking_slots_worker_active_overlap'
    ) THEN
        ALTER TABLE booking_slots
            ADD CONSTRAINT excl_booking_slots_worker_active_overlap
            EXCLUDE USING gist (
                worker_id WITH =,
                tsrange(start_timestamp, end_timestamp, '[)') WITH &&
            )
            WHERE (worker_id IS NOT NULL AND status IN ('RESERVED', 'CONFIRMED'));
    END IF;
END $$;
