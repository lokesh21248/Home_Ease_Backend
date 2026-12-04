-- Add optimistic locking to the canonical catalog without modifying historical bookings.
ALTER TABLE services ADD COLUMN IF NOT EXISTS catalog_version BIGINT NOT NULL DEFAULT 0;
