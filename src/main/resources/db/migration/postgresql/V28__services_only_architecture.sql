-- V28: Services-Only Architecture Migration
-- Backward-compatible migration introducing canonical bookable services metadata,
-- deterministic 1-to-1 internal default sub-service mapping, explore_services consolidation,
-- and catalog migration audit logging without deleting historical tables or modifying past prices.

ALTER TABLE services ALTER COLUMN name TYPE VARCHAR(150);
ALTER TABLE sub_services ALTER COLUMN name TYPE VARCHAR(150);

ALTER TABLE services
    ADD COLUMN IF NOT EXISTS slug VARCHAR(160),
    ADD COLUMN IF NOT EXISTS base_price NUMERIC(10, 2) NOT NULL DEFAULT 0.00,
    ADD COLUMN IF NOT EXISTS estimated_minutes INTEGER NOT NULL DEFAULT 60,
    ADD COLUMN IF NOT EXISTS pricing_type VARCHAR(30) NOT NULL DEFAULT 'FIXED',
    ADD COLUMN IF NOT EXISTS is_featured BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS display_order INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS default_sub_service_id UUID,
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

ALTER TABLE sub_services
    ADD COLUMN IF NOT EXISTS is_default BOOLEAN NOT NULL DEFAULT false;

ALTER TABLE service_addons
    ADD COLUMN IF NOT EXISTS service_id UUID REFERENCES services(service_id) ON DELETE CASCADE;

ALTER TABLE explore_services
    ADD COLUMN IF NOT EXISTS canonical_service_id UUID REFERENCES services(service_id) ON DELETE SET NULL;

ALTER TABLE booking_services
    ADD COLUMN IF NOT EXISTS service_id UUID REFERENCES services(service_id) ON DELETE SET NULL;

CREATE TABLE IF NOT EXISTS catalog_migration_audit (
    audit_id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    source_type VARCHAR(40) NOT NULL,
    source_id UUID NOT NULL,
    canonical_service_id UUID REFERENCES services(service_id) ON DELETE SET NULL,
    default_sub_service_id UUID REFERENCES sub_services(sub_service_id) ON DELETE SET NULL,
    action_taken VARCHAR(60) NOT NULL,
    details TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_catalog_migration_audit_source UNIQUE (source_type, source_id)
);

-- Update pricing_type check constraints to allow STARTING_FROM alongside FIXED, HOURLY, PER_UNIT
DO $$
DECLARE
    c RECORD;
BEGIN
    FOR c IN
        SELECT conname
        FROM pg_constraint
        WHERE conrelid = 'sub_services'::regclass
          AND contype = 'c'
          AND pg_get_constraintdef(oid) ILIKE '%pricing_type%'
    LOOP
        EXECUTE format('ALTER TABLE sub_services DROP CONSTRAINT %I', c.conname);
    END LOOP;

    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'sub_services'::regclass
          AND conname = 'chk_sub_services_pricing_type'
    ) THEN
        ALTER TABLE sub_services
            ADD CONSTRAINT chk_sub_services_pricing_type
            CHECK (pricing_type IN ('FIXED', 'HOURLY', 'PER_UNIT', 'STARTING_FROM'));
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'services'::regclass
          AND conname = 'chk_services_pricing_type'
    ) THEN
        ALTER TABLE services
            ADD CONSTRAINT chk_services_pricing_type
            CHECK (pricing_type IN ('FIXED', 'HOURLY', 'PER_UNIT', 'STARTING_FROM'));
    END IF;
END $$;

-- Backfill service_id on service_addons and historical booking_services
UPDATE service_addons sa
SET service_id = ss.service_id
FROM sub_services ss
WHERE sa.sub_service_id = ss.sub_service_id
  AND sa.service_id IS NULL;

UPDATE booking_services bs
SET service_id = ss.service_id
FROM sub_services ss
WHERE bs.sub_service_id = ss.sub_service_id
  AND bs.service_id IS NULL;

CREATE INDEX IF NOT EXISTS idx_service_addons_service_id ON service_addons(service_id);
CREATE INDEX IF NOT EXISTS idx_explore_services_canonical_service ON explore_services(canonical_service_id);
CREATE INDEX IF NOT EXISTS idx_booking_services_service_id ON booking_services(service_id);

-- Backfill canonical slugs, explore_services promotions/links, and deterministic 1-to-1 default sub-services
DO $$
DECLARE
    exp_rec RECORD;
    svc_rec RECORD;
    matched_svc_id UUID;
    promoted_svc_id UUID;
    chosen_sub RECORD;
    sub_total INTEGER;
    new_sub_id UUID;
    base_slug TEXT;
    candidate_slug TEXT;
    distinct_prices TEXT;
    matching_skill_sub_id UUID;
    category_sub_count INTEGER;
BEGIN
    -- 1. Ensure existing services rows have clean normalized slugs first
    FOR svc_rec IN
        SELECT service_id, name, slug
        FROM services
        ORDER BY created_at ASC, service_id ASC
    LOOP
        IF svc_rec.slug IS NULL OR TRIM(svc_rec.slug) = '' THEN
            base_slug := regexp_replace(LOWER(TRIM(COALESCE(svc_rec.name, ''))), '[^a-z0-9]+', '-', 'g');
            base_slug := regexp_replace(base_slug, '(^-+|-+$)', '', 'g');
            IF base_slug = '' THEN
                base_slug := 'service';
            END IF;
            candidate_slug := base_slug;
            IF EXISTS (
                SELECT 1 FROM services
                WHERE LOWER(slug) = LOWER(candidate_slug)
                  AND service_id <> svc_rec.service_id
            ) THEN
                candidate_slug := LEFT(base_slug, 150) || '-' || LEFT(svc_rec.service_id::text, 8);
            END IF;
            UPDATE services
            SET slug = candidate_slug,
                updated_at = COALESCE(updated_at, NOW())
            WHERE service_id = svc_rec.service_id;
        END IF;
    END LOOP;

    -- 2. Reconcile active/non-deleted explore_services rows onto canonical services
    FOR exp_rec IN
        SELECT *
        FROM explore_services
        WHERE deleted_at IS NULL
          AND canonical_service_id IS NULL
        ORDER BY display_order ASC, created_at ASC, id ASC
    LOOP
        matched_svc_id := NULL;

        -- Exact normalized name or slug match against existing canonical service
        SELECT service_id INTO matched_svc_id
        FROM services
        WHERE LOWER(TRIM(name)) = LOWER(TRIM(exp_rec.name))
           OR (slug IS NOT NULL AND LOWER(slug) = LOWER(exp_rec.slug))
        LIMIT 1;

        IF matched_svc_id IS NOT NULL THEN
            UPDATE explore_services
            SET canonical_service_id = matched_svc_id
            WHERE id = exp_rec.id;

            INSERT INTO catalog_migration_audit
                (source_type, source_id, canonical_service_id, action_taken, details)
            VALUES (
                'LINKED_EXPLORE',
                exp_rec.id,
                matched_svc_id,
                'LINKED_TO_EXISTING_SERVICE',
                'Matched explore_service "' || exp_rec.name || '" to existing service_id=' || matched_svc_id::text
            )
            ON CONFLICT (source_type, source_id) DO NOTHING;
        ELSE
            -- Promote explore item to its own canonical service row (preserving id when non-colliding)
            IF NOT EXISTS (SELECT 1 FROM services WHERE service_id = exp_rec.id) THEN
                promoted_svc_id := exp_rec.id;
            ELSE
                promoted_svc_id := gen_random_uuid();
            END IF;

            base_slug := COALESCE(NULLIF(TRIM(exp_rec.slug), ''), regexp_replace(LOWER(TRIM(exp_rec.name)), '[^a-z0-9]+', '-', 'g'));
            base_slug := regexp_replace(base_slug, '(^-+|-+$)', '', 'g');
            IF base_slug = '' THEN
                base_slug := 'service';
            END IF;
            candidate_slug := base_slug;
            IF EXISTS (SELECT 1 FROM services WHERE LOWER(slug) = LOWER(candidate_slug)) THEN
                candidate_slug := LEFT(base_slug, 150) || '-' || LEFT(promoted_svc_id::text, 8);
            END IF;

            INSERT INTO services (
                service_id, name, slug, subtitle, description, image_url,
                rating, total_reviews, base_price, starting_price,
                estimated_minutes, pricing_type, booking_types,
                is_active, is_featured, display_order, created_at, updated_at
            ) VALUES (
                promoted_svc_id,
                LEFT(exp_rec.name, 150),
                candidate_slug,
                LEFT(COALESCE(exp_rec.description, ''), 200),
                exp_rec.description,
                exp_rec.image_url,
                COALESCE(exp_rec.rating, 4.8),
                COALESCE(exp_rec.review_count, 0),
                COALESCE(exp_rec.price, 0.00),
                COALESCE(exp_rec.price, 0.00),
                60,
                'FIXED',
                'INSTANT,SCHEDULED',
                COALESCE(exp_rec.is_active, true),
                COALESCE(exp_rec.is_featured, false),
                COALESCE(exp_rec.display_order, 0),
                COALESCE(exp_rec.created_at, NOW()),
                NOW()
            );

            UPDATE explore_services
            SET canonical_service_id = promoted_svc_id
            WHERE id = exp_rec.id;

            INSERT INTO catalog_migration_audit
                (source_type, source_id, canonical_service_id, action_taken, details)
            VALUES (
                'PROMOTED_EXPLORE',
                exp_rec.id,
                promoted_svc_id,
                'PROMOTED_EXPLORE_TO_SERVICE',
                'Promoted explore_service "' || exp_rec.name || '" from legacy category_id=' || COALESCE(exp_rec.category_id::text, 'none')
            )
            ON CONFLICT (source_type, source_id) DO NOTHING;
        END IF;
    END LOOP;

    -- 3. Assign or create deterministic 1-to-1 default_sub_service_id for every service
    FOR svc_rec IN
        SELECT *
        FROM services
        ORDER BY created_at ASC, service_id ASC
    LOOP
        SELECT COUNT(*) INTO sub_total
        FROM sub_services
        WHERE service_id = svc_rec.service_id;

        IF sub_total = 0 THEN
            new_sub_id := gen_random_uuid();
            INSERT INTO sub_services (
                sub_service_id, service_id, name, pricing_type, base_price,
                estimated_mins, image_url, is_active, is_default, created_at
            ) VALUES (
                new_sub_id,
                svc_rec.service_id,
                LEFT(svc_rec.name, 150),
                COALESCE(NULLIF(svc_rec.pricing_type, ''), 'FIXED'),
                COALESCE(NULLIF(svc_rec.base_price, 0), svc_rec.starting_price, svc_rec.base_price, 0.00),
                COALESCE(NULLIF(svc_rec.estimated_minutes, 0), 60),
                COALESCE(NULLIF(svc_rec.image_url, ''), NULLIF(svc_rec.banner_image, ''), ''),
                COALESCE(svc_rec.is_active, true),
                true,
                NOW()
            );

            UPDATE services
            SET default_sub_service_id = new_sub_id,
                base_price = COALESCE(NULLIF(base_price, 0), starting_price, 0.00),
                starting_price = COALESCE(starting_price, NULLIF(base_price, 0), 0.00),
                estimated_minutes = COALESCE(NULLIF(estimated_minutes, 0), 60),
                updated_at = NOW()
            WHERE service_id = svc_rec.service_id;

            -- Preserve unambiguous worker skill compatibility if this row was promoted from an explore item
            -- whose legacy category had an exact sub-service name match or single child sub-service.
            SELECT e.category_id INTO matched_svc_id
            FROM explore_services e
            WHERE e.canonical_service_id = svc_rec.service_id
              AND e.category_id IS NOT NULL
            LIMIT 1;

            IF matched_svc_id IS NOT NULL THEN
                SELECT COUNT(*) INTO category_sub_count
                FROM sub_services
                WHERE service_id = matched_svc_id AND is_active = true;

                SELECT sub_service_id INTO matching_skill_sub_id
                FROM sub_services
                WHERE service_id = matched_svc_id
                  AND is_active = true
                  AND LOWER(TRIM(name)) = LOWER(TRIM(svc_rec.name))
                LIMIT 1;

                IF matching_skill_sub_id IS NULL AND category_sub_count = 1 THEN
                    SELECT sub_service_id INTO matching_skill_sub_id
                    FROM sub_services
                    WHERE service_id = matched_svc_id AND is_active = true
                    LIMIT 1;
                END IF;

                IF matching_skill_sub_id IS NOT NULL THEN
                    INSERT INTO worker_services (worker_id, sub_service_id)
                    SELECT ws.worker_id, new_sub_id
                    FROM worker_services ws
                    WHERE ws.sub_service_id = matching_skill_sub_id
                    ON CONFLICT DO NOTHING;
                END IF;
            END IF;

            INSERT INTO catalog_migration_audit
                (source_type, source_id, canonical_service_id, default_sub_service_id, action_taken, details)
            VALUES (
                'CREATED_DEFAULT_SUB_SERVICE',
                svc_rec.service_id,
                svc_rec.service_id,
                new_sub_id,
                'CREATED_INTERNAL_DEFAULT_SUB_SERVICE',
                'Created deterministic internal default sub-service for "' || svc_rec.name || '"'
            )
            ON CONFLICT (source_type, source_id) DO NOTHING;
        ELSE
            -- Prefer any existing is_default=true, else active & earliest created
            SELECT * INTO chosen_sub
            FROM sub_services
            WHERE service_id = svc_rec.service_id
            ORDER BY is_default DESC, is_active DESC, created_at ASC, sub_service_id ASC
            LIMIT 1;

            UPDATE sub_services
            SET is_default = (sub_service_id = chosen_sub.sub_service_id)
            WHERE service_id = svc_rec.service_id;

            UPDATE services
            SET default_sub_service_id = chosen_sub.sub_service_id,
                base_price = CASE
                    WHEN base_price IS NULL OR base_price = 0 THEN COALESCE(chosen_sub.base_price, starting_price, 0.00)
                    ELSE base_price
                END,
                starting_price = COALESCE(starting_price, chosen_sub.base_price, NULLIF(base_price, 0), 0.00),
                estimated_minutes = CASE
                    WHEN estimated_minutes IS NULL OR estimated_minutes <= 0 THEN COALESCE(chosen_sub.estimated_mins, 60)
                    ELSE estimated_minutes
                END,
                pricing_type = COALESCE(NULLIF(pricing_type, ''), NULLIF(chosen_sub.pricing_type, ''), 'FIXED'),
                updated_at = NOW()
            WHERE service_id = svc_rec.service_id;

            IF sub_total > 1 THEN
                SELECT string_agg(name || ' (Rs ' || base_price::text || ', ' || estimated_mins::text || 'm)', '; ' ORDER BY created_at)
                INTO distinct_prices
                FROM sub_services
                WHERE service_id = svc_rec.service_id;

                INSERT INTO catalog_migration_audit
                    (source_type, source_id, canonical_service_id, default_sub_service_id, action_taken, details)
                VALUES (
                    'MULTI_SUB_SERVICE',
                    svc_rec.service_id,
                    svc_rec.service_id,
                    chosen_sub.sub_service_id,
                    'NEEDS_SPLIT_REVIEW',
                    'Service "' || svc_rec.name || '" has ' || sub_total || ' legacy sub-services retained intact: ' || COALESCE(distinct_prices, '')
                )
                ON CONFLICT (source_type, source_id) DO NOTHING;
            END IF;
        END IF;
    END LOOP;
END $$;

-- Enforce canonical uniqueness & 1-to-1 default sub-service constraints
CREATE UNIQUE INDEX IF NOT EXISTS uq_services_slug_lower
    ON services (LOWER(slug))
    WHERE slug IS NOT NULL AND TRIM(slug) <> '';

CREATE UNIQUE INDEX IF NOT EXISTS uq_services_default_sub_service_id
    ON services (default_sub_service_id)
    WHERE default_sub_service_id IS NOT NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_sub_services_one_default_per_service
    ON sub_services (service_id)
    WHERE is_default = true;

CREATE INDEX IF NOT EXISTS idx_services_active_featured_order
    ON services (is_active, is_featured, display_order, created_at);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'services'::regclass
          AND conname = 'fk_services_default_sub_service'
    ) THEN
        ALTER TABLE services
            ADD CONSTRAINT fk_services_default_sub_service
            FOREIGN KEY (default_sub_service_id)
            REFERENCES sub_services(sub_service_id)
            ON DELETE RESTRICT
            DEFERRABLE INITIALLY DEFERRED;
    END IF;
END $$;
