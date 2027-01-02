-- HomeEase PostgreSQL Migration V37: Per-date worker slot availability (Morning / Afternoon / Evening)
-- Purely additive table; existing weekly worker_availability continues to work as fallback when no per-date rows exist.
CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE IF NOT EXISTS worker_date_availability_slots (
    slot_avail_id UUID PRIMARY KEY DEFAULT uuid_generate_v4(),
    worker_id UUID NOT NULL REFERENCES workers(worker_id) ON DELETE CASCADE,
    service_id UUID NULL REFERENCES services(service_id) ON DELETE CASCADE,
    slot_date DATE NOT NULL,
    start_time TIME NOT NULL,
    end_time TIME NOT NULL,
    start_minute INT NOT NULL CHECK (start_minute >= 0 AND start_minute < 1440),
    end_minute INT NOT NULL CHECK (end_minute > start_minute AND end_minute <= 1440),
    timezone VARCHAR(64) NOT NULL DEFAULT 'Asia/Kolkata',
    is_available BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT chk_worker_date_slot_order CHECK (end_time > start_time),
    CONSTRAINT uq_worker_date_slot UNIQUE (worker_id, slot_date, start_time, end_time)
);

CREATE INDEX IF NOT EXISTS idx_worker_date_avail_lookup
    ON worker_date_availability_slots (worker_id, slot_date, is_available);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'excl_worker_date_avail_no_overlap'
    ) THEN
        ALTER TABLE worker_date_availability_slots
            ADD CONSTRAINT excl_worker_date_avail_no_overlap
            EXCLUDE USING gist (
                worker_id WITH =,
                slot_date WITH =,
                int4range(start_minute, end_minute, '[)') WITH &&
            )
            WHERE (is_available = TRUE);
    END IF;
END $$;
