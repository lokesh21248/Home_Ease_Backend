-- HomeEase PostgreSQL Migration V36: Per-date worker slot availability overrides
-- Purely additive table + indexes for zero-downtime deployment.
-- Allows workers to persist exact per-date Morning/Afternoon/Evening slot windows
-- (or explicitly clear a single date) without mutating their recurring weekly schedule.

CREATE TABLE IF NOT EXISTS worker_date_availability (
    date_availability_id UUID PRIMARY KEY,
    worker_id UUID NOT NULL REFERENCES workers(worker_id) ON DELETE CASCADE,
    availability_date DATE NOT NULL,
    service_id UUID NULL,
    timezone VARCHAR(64) NOT NULL DEFAULT 'Asia/Kolkata',
    is_explicitly_cleared BOOLEAN NOT NULL DEFAULT FALSE,
    slots_json TEXT NOT NULL DEFAULT '[]',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_worker_date_availability_worker_date UNIQUE (worker_id, availability_date)
);

CREATE INDEX IF NOT EXISTS idx_worker_date_availability_date
    ON worker_date_availability (availability_date, is_explicitly_cleared);

CREATE INDEX IF NOT EXISTS idx_worker_date_availability_worker
    ON worker_date_availability (worker_id, availability_date);
