-- Duration intervals are positive whole minutes, not limited to five-minute increments.
-- Keep existing duration and extension records unchanged.
ALTER TABLE services DROP CONSTRAINT IF EXISTS chk_services_duration_interval;
ALTER TABLE services ADD CONSTRAINT chk_services_duration_interval
    CHECK (duration_interval_minutes >= 1 AND max_extension_minutes >= 0);
