-- Retire the original sample listings without deleting booking or assignment history.
-- Match exact identities and original labels, never every service in a category.
CREATE TEMP TABLE retired_catalog_samples (id uuid PRIMARY KEY, original_name text) ON COMMIT DROP;
INSERT INTO retired_catalog_samples VALUES
 ('11111111-1111-1111-1111-111111111111', 'Electrician'),
 ('22222222-2222-2222-2222-222222222222', 'Plumbing'),
 ('33333333-3333-3333-3333-333333333333', 'Cleaning'),
 ('a1b2c3d4-0001-4000-8000-000000000001', 'Full Home Deep Cleaning'),
 ('a1b2c3d4-0002-4000-8000-000000000002', 'Kitchen Intensive Degreasing & Sanitization'),
 ('a1b2c3d4-0003-4000-8000-000000000003', 'Switchboard Repair & Socket Replacement'),
 ('a1b2c3d4-0004-4000-8000-000000000004', 'Bathroom Deep Descale & Sanitization'),
 ('a1b2c3d4-0005-4000-8000-000000000005', 'AC Deep Jet-Pump Foam Wash');

UPDATE explore_services e
SET is_active = false, is_featured = false, updated_at = NOW()
FROM retired_catalog_samples r
WHERE e.id = r.id AND e.name = r.original_name AND (e.is_active OR e.is_featured);

UPDATE services s
SET is_active = false, is_featured = false, status = 'ARCHIVED', updated_at = NOW()
FROM retired_catalog_samples r
WHERE s.service_id = r.id AND s.name = r.original_name
  AND (s.is_active OR s.is_featured OR s.status <> 'ARCHIVED');

-- V16 wrote example review totals to these two existing listings. Preserve newer values.
UPDATE services SET rating = 0, total_reviews = 0, updated_at = NOW()
WHERE (service_id = 'be8bb640-cc11-4243-ab4a-5cbdf34a0937' AND total_reviews = 1420 AND rating = 4.9)
   OR (service_id = '6e2e370b-7d5e-46d2-944b-afe7c15db6d5' AND total_reviews = 890 AND rating = 4.8);
