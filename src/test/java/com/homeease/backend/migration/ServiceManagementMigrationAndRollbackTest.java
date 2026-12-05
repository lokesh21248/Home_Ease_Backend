package com.homeease.backend.migration;

import static org.assertj.core.api.Assertions.assertThat;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Verifies real Flyway SQL migrations on Embedded PostgreSQL:
 * 1. V29 is free of DO $$ blocks and SELECT INTO statements (safe for both Flyway and Supabase SQL Editor).
 * 2. V1..V28 -> V29 preserves historical services, bookings, and worker_services assignments while adding V29 schema.
 * 3. rollback_V29 cleanly reverses all V29 tables/columns/constraints while preserving historical data, and V29 re-applies cleanly.
 * 4. V29 also succeeds directly on top of V1..V27 (without V28) for Supabase environments where V28 wasn't run yet.
 */
class ServiceManagementMigrationAndRollbackTest {

    private static EmbeddedPostgres pg;
    private static DataSource ds;

    @BeforeAll
    static void startPostgres() throws Exception {
        pg = EmbeddedPostgres.start();
        ds = pg.getPostgresDatabase();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (pg != null) {
            pg.close();
        }
    }

    @Test
    void v29Sql_hasNoDollarQuotedBlocksOrSelectInto_forSupabaseCompatibility() throws IOException {
        String v29Sql = Files.readString(
                Path.of("src/main/resources/db/migration/postgresql/V29__service_management_redesign.sql"),
                StandardCharsets.UTF_8);
        assertThat(v29Sql).doesNotContain("$$");
        assertThat(v29Sql.toUpperCase()).doesNotContain("SELECT INTO");
    }

    @Test
    void fullChainV28ThenV29_preservesHistoricalData_andRollbackReversesCleanly() throws Exception {
        try (Connection c = ds.getConnection()) {
            resetPublicSchema(c);
            applyMigrationsUpTo(c, 28);

            UUID svcId = UUID.randomUUID();
            UUID subId = UUID.randomUUID();
            UUID customerId = UUID.randomUUID();
            UUID workerUserId = UUID.randomUUID();
            UUID workerId = UUID.randomUUID();
            UUID bookingId = UUID.randomUUID();

            try (Statement st = c.createStatement()) {
                st.execute("""
                        INSERT INTO services (service_id, name, slug, image_url, base_price, estimated_minutes, pricing_type, is_active, booking_types)
                        VALUES ('%s', 'Legacy AC Check', 'legacy-ac-check', 'https://cdn.homeease.in/svc.png', 399.00, 45, 'FIXED', true, 'INSTANT,SCHEDULED')
                        """.formatted(svcId));
                st.execute("""
                        INSERT INTO sub_services (sub_service_id, service_id, name, pricing_type, base_price, estimated_mins, image_url, is_active, is_default)
                        VALUES ('%s', '%s', 'Legacy AC Check', 'FIXED', 399.00, 45, 'https://cdn.homeease.in/sub.png', true, true)
                        """.formatted(subId, svcId));
                st.execute("""
                        INSERT INTO users (user_id, full_name, phone_number, email, role)
                        VALUES ('%s', 'Hist Cust', '+919900000001', 'hc1@test.invalid', 'CUSTOMER'),
                               ('%s', 'Hist Worker', '+919900000002', 'hw1@test.invalid', 'WORKER')
                        """.formatted(customerId, workerUserId));
                st.execute("""
                        INSERT INTO workers (worker_id, user_id, kyc_status, is_verified, is_online)
                        VALUES ('%s', '%s', 'APPROVED', true, true)
                        """.formatted(workerId, workerUserId));
                st.execute("""
                        INSERT INTO worker_services (worker_id, sub_service_id)
                        VALUES ('%s', '%s')
                        """.formatted(workerId, subId));
                st.execute("""
                        INSERT INTO bookings (booking_id, user_id, worker_id, service_id, booking_type, status, pin_code, scheduled_at, user_lat, user_lng,
                                              base_amount, discount_amount, total_amount, payment_status, payment_method, service_pincode)
                        VALUES ('%s', '%s', '%s', '%s', 'INSTANT', 'COMPLETED', '1234', NOW(), 17.44, 78.39, 399.00, 0.00, 399.00, 'SUCCESS', 'COD', '500081')
                        """.formatted(bookingId, customerId, workerId, svcId));
            }

            // Apply V29
            runSqlFile(c, Path.of("src/main/resources/db/migration/postgresql/V29__service_management_redesign.sql"));

            assertThat(count(c, "SELECT count(*) FROM worker_service_eligibility WHERE worker_id = '%s' AND service_id = '%s' AND approval_status = 'APPROVED'".formatted(workerId, svcId)))
                    .isEqualTo(1);
            assertThat(querySingle(c, "SELECT service_code FROM services WHERE service_id = '%s'".formatted(svcId)))
                    .startsWith("SVC-");
            assertThat(querySingle(c, "SELECT service_name_snapshot FROM bookings WHERE booking_id = '%s'".formatted(bookingId)))
                    .isEqualTo("Legacy AC Check");
            assertThat(querySingle(c, "SELECT total_amount::text FROM bookings WHERE booking_id = '%s'".formatted(bookingId)))
                    .isEqualTo("399.00");

            // Rollback V29
            runSqlFile(c, Path.of("src/main/resources/db/rollback/rollback_V29__service_management_redesign.sql"));

            assertThat(tableExists(c, "worker_service_eligibility")).isFalse();
            assertThat(tableExists(c, "service_available_pincodes")).isFalse();
            assertThat(tableExists(c, "service_outbox_events")).isFalse();
            assertThat(columnExists(c, "services", "service_code")).isFalse();
            assertThat(columnExists(c, "bookings", "service_name_snapshot")).isFalse();
            // Historical booking & worker assignment preserved untouched!
            assertThat(count(c, "SELECT count(*) FROM bookings WHERE booking_id = '%s' AND total_amount = 399.00".formatted(bookingId))).isEqualTo(1);
            assertThat(count(c, "SELECT count(*) FROM worker_services WHERE worker_id = '%s' AND sub_service_id = '%s'".formatted(workerId, subId))).isEqualTo(1);

            // Re-apply V29 cleanly (idempotency & forward recoverability)
            runSqlFile(c, Path.of("src/main/resources/db/migration/postgresql/V29__service_management_redesign.sql"));
            assertThat(tableExists(c, "worker_service_eligibility")).isTrue();
            assertThat(count(c, "SELECT count(*) FROM worker_service_eligibility WHERE worker_id = '%s' AND service_id = '%s'".formatted(workerId, svcId)))
                    .isEqualTo(1);
        }
    }

    @Test
    void v29AloneOnTopOfV27_withoutV28_succeedsInSupabaseSqlEditorScenario() throws Exception {
        try (Connection c = ds.getConnection()) {
            resetPublicSchema(c);
            applyMigrationsUpTo(c, 27);

            UUID svcId = UUID.randomUUID();
            try (Statement st = c.createStatement()) {
                st.execute("""
                        INSERT INTO services (service_id, name, image_url, is_active)
                        VALUES ('%s', 'Pre-V28 Plumbing Visit', 'https://cdn.homeease.in/v27.png', true)
                        """.formatted(svcId));
            }

            // Execute V29 directly without V28
            runSqlFile(c, Path.of("src/main/resources/db/migration/postgresql/V29__service_management_redesign.sql"));

            assertThat(columnExists(c, "services", "slug")).isTrue();
            assertThat(columnExists(c, "services", "service_code")).isTrue();
            assertThat(querySingle(c, "SELECT slug FROM services WHERE service_id = '%s'".formatted(svcId)))
                    .startsWith("pre-v28-plumbing-visit-");
            assertThat(querySingle(c, "SELECT service_code FROM services WHERE service_id = '%s'".formatted(svcId)))
                    .startsWith("SVC-");
        }
    }

    @Test
    void realFlywayUpgrade_fromExistingPopulatedV27Database_appliesV28AndV29Cleanly_andExcludesGstFromCommission() throws Exception {
        Path v1ToV27Dir = Files.createTempDirectory("flyway-v1-v27");
        Path fullDir = Files.createTempDirectory("flyway-v1-v29");
        copySanitizedMigrations(v1ToV27Dir, 27);
        copySanitizedMigrations(fullDir, Integer.MAX_VALUE);

        try (Connection c = ds.getConnection()) {
            resetPublicSchema(c);
        }

        // 1. Migrate an existing database to V27 via real Flyway
        var initialResult = Flyway.configure()
                .dataSource(ds)
                .locations("filesystem:" + v1ToV27Dir.toAbsolutePath())
                .load()
                .migrate();
        assertThat(initialResult.migrationsExecuted).isEqualTo(27);

        UUID legacyCatId = UUID.randomUUID();
        UUID subPrimaryId = UUID.randomUUID();
        UUID subSecondaryId = UUID.randomUUID();
        UUID explorePromoId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID workerUserId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        UUID gstBookingId = UUID.randomUUID();

        // 2. Populate realistic pre-V28 production data (multi-sub-service category, explore_services row, GST booking)
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("""
                    INSERT INTO services (service_id, name, description, image_url, is_active, booking_types)
                    VALUES ('%s', 'Appliance Repair Legacy', 'Pre-V28 category', 'https://cdn.homeease.in/app.png', true, 'INSTANT,SCHEDULED')
                    """.formatted(legacyCatId));
            st.execute("""
                    INSERT INTO sub_services (sub_service_id, service_id, name, pricing_type, base_price, estimated_mins, image_url, is_active)
                    VALUES ('%s', '%s', 'Fridge Gas Check', 'FIXED', 500.00, 60, 'https://cdn.homeease.in/sub1.png', true),
                           ('%s', '%s', 'Washer Drum Check', 'HOURLY', 700.00, 90, 'https://cdn.homeease.in/sub2.png', true)
                    """.formatted(subPrimaryId, legacyCatId, subSecondaryId, legacyCatId));
            st.execute("""
                    INSERT INTO explore_services (id, name, slug, description, category_id, image_url, price, original_price, rating, review_count, display_order, is_active, is_featured)
                    VALUES ('%s', 'Chimney Deep Clean', 'chimney-deep-clean-v27', 'Promoted service', '%s', 'https://cdn.homeease.in/chimney.png', 899.00, 1199.00, 4.9, 12, 1, true, true)
                    """.formatted(explorePromoId, legacyCatId));
            st.execute("""
                    INSERT INTO users (user_id, full_name, phone_number, email, role)
                    VALUES ('%s', 'Existing Cust', '+919900001101', 'ec@test.invalid', 'CUSTOMER'),
                           ('%s', 'Existing Worker', '+919900001102', 'ew@test.invalid', 'WORKER')
                    """.formatted(customerId, workerUserId));
            st.execute("""
                    INSERT INTO workers (worker_id, user_id, kyc_status, is_verified, is_online)
                    VALUES ('%s', '%s', 'APPROVED', true, true)
                    """.formatted(workerId, workerUserId));
            st.execute("""
                    INSERT INTO worker_services (worker_id, sub_service_id)
                    VALUES ('%s', '%s')
                    """.formatted(workerId, subPrimaryId));
            // Historical booking: pre-tax 500.00 + 18% GST 90.00 = 590.00 total_amount
            st.execute("""
                    INSERT INTO bookings (booking_id, user_id, worker_id, service_id, booking_type, status, pin_code, scheduled_at, user_lat, user_lng,
                                          base_amount, discount_amount, total_amount, payment_status, payment_method, service_pincode)
                    VALUES ('%s', '%s', '%s', '%s', 'INSTANT', 'COMPLETED', '5678', NOW(), 17.44, 78.39, 500.00, 0.00, 590.00, 'SUCCESS', 'UPI', '500081')
                    """.formatted(gstBookingId, customerId, workerId, legacyCatId));
            st.execute("""
                    INSERT INTO booking_pricing_details (booking_id, base_service_price, additional_charges, tax_amount, discount_amount, final_payable_amount)
                    VALUES ('%s', 500.00, 0.00, 90.00, 0.00, 590.00)
                    """.formatted(gstBookingId));
        }

        // 3. Upgrade existing V27 database through V28 and V29 via real Flyway (including checksum validation of V1..V27)
        Flyway.configure()
                .dataSource(ds)
                .locations("filesystem:" + fullDir.toAbsolutePath())
                .ignoreMigrationPatterns("*:pending")
                .load()
                .validate();
        Flyway upgradeFlyway = Flyway.configure()
                .dataSource(ds)
                .locations("filesystem:" + fullDir.toAbsolutePath())
                .load();
        var upgradeResult = upgradeFlyway.migrate();
        assertThat(upgradeResult.migrationsExecuted).isGreaterThanOrEqualTo(2);
        upgradeFlyway.validate();

        try (Connection c = ds.getConnection()) {
            assertThat(count(c, "SELECT count(*) FROM flyway_schema_history WHERE success = false")).isZero();
            assertThat(count(c, "SELECT count(*) FROM services WHERE service_id = '%s' AND default_sub_service_id IS NOT NULL".formatted(explorePromoId)))
                    .as("explore_services item promoted to canonical service with 1-to-1 default_sub_service_id")
                    .isEqualTo(1);
            assertThat(count(c, "SELECT count(*) FROM catalog_migration_audit WHERE source_type = 'MULTI_SUB_SERVICE' AND source_id = '%s'".formatted(legacyCatId)))
                    .as("multi-sub-service category audited during V28")
                    .isEqualTo(1);
            assertThat(count(c, "SELECT count(*) FROM worker_service_eligibility WHERE worker_id = '%s' AND service_id = '%s' AND approval_status = 'APPROVED'".formatted(workerId, legacyCatId)))
                    .as("existing worker assignment preserved as APPROVED on V29")
                    .isEqualTo(1);
            // Historical amounts untouched, GST synced from booking_pricing_details, and commission/payout strictly pre-tax (500 * 0.80 = 400.00, commission = 100.00, GST = 90.00)
            assertThat(querySingle(c, "SELECT total_amount::text FROM bookings WHERE booking_id = '%s'".formatted(gstBookingId)))
                    .isEqualTo("590.00");
            assertThat(querySingle(c, "SELECT tax_amount::text FROM bookings WHERE booking_id = '%s'".formatted(gstBookingId)))
                    .isEqualTo("90.00");
            assertThat(querySingle(c, "SELECT worker_payout_snapshot::text FROM bookings WHERE booking_id = '%s'".formatted(gstBookingId)))
                    .isEqualTo("400.00");
            assertThat(querySingle(c, "SELECT platform_commission_snapshot::text FROM bookings WHERE booking_id = '%s'".formatted(gstBookingId)))
                    .isEqualTo("100.00");
            assertThat(querySingle(c, "SELECT platform_commission_amount::text FROM booking_pricing_details WHERE booking_id = '%s'".formatted(gstBookingId)))
                    .isEqualTo("100.00");
        }
    }

    private void copySanitizedMigrations(Path targetDir, int maxVersion) throws IOException {
        Path source = Path.of("src/main/resources/db/migration/postgresql");
        try (var stream = Files.list(source)) {
            for (Path p : stream.filter(f -> f.getFileName().toString().endsWith(".sql")).toList()) {
                String name = p.getFileName().toString();
                int ver = extractVersion(name);
                if (ver > maxVersion) {
                    continue;
                }
                String sql = Files.readString(p, StandardCharsets.UTF_8);
                if (name.startsWith("V24__")) {
                    sql = "-- PostGIS-only migration skipped in EmbeddedPostgres test\n";
                } else if (name.startsWith("V17__")) {
                    int from = sql.indexOf("CREATE EXTENSION IF NOT EXISTS postgis;");
                    String endMarker = "EXECUTE FUNCTION sync_worker_location();";
                    int to = sql.indexOf(endMarker);
                    if (from >= 0 && to > from) {
                        sql = sql.substring(0, from) + "\n" + sql.substring(to + endMarker.length());
                    }
                }
                Files.writeString(targetDir.resolve(name), sql, StandardCharsets.UTF_8);
            }
        }
    }

    private void resetPublicSchema(Connection c) throws Exception {
        try (Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;");
        }
    }

    private void applyMigrationsUpTo(Connection c, int maxVersion) throws Exception {
        Path dir = Path.of("src/main/resources/db/migration/postgresql");
        List<Path> sorted;
        try (var s = Files.list(dir)) {
            sorted = s.filter(p -> p.getFileName().toString().endsWith(".sql"))
                    .sorted(Comparator.comparingInt(p -> extractVersion(p.getFileName().toString())))
                    .collect(Collectors.toList());
        }
        for (Path p : sorted) {
            int ver = extractVersion(p.getFileName().toString());
            if (ver <= maxVersion) {
                runSqlFile(c, p);
            }
        }
    }

    private int extractVersion(String filename) {
        int u = filename.indexOf("__");
        return Integer.parseInt(filename.substring(1, u));
    }

    private void runSqlFile(Connection c, Path file) throws Exception {
        String sql = Files.readString(file, StandardCharsets.UTF_8);
        String name = file.getFileName().toString();
        if (name.startsWith("V24__")) {
            return; // PostGIS only
        }
        if (name.startsWith("V17__")) {
            int from = sql.indexOf("CREATE EXTENSION IF NOT EXISTS postgis;");
            String endMarker = "EXECUTE FUNCTION sync_worker_location();";
            int to = sql.indexOf(endMarker);
            if (from >= 0 && to > from) {
                sql = sql.substring(0, from) + "\n" + sql.substring(to + endMarker.length());
            }
        }
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private int count(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private String querySingle(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private boolean tableExists(Connection c, String table) throws Exception {
        return count(c, "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name = '%s'".formatted(table)) > 0;
    }

    private boolean columnExists(Connection c, String table, String col) throws Exception {
        return count(c, "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '%s' AND column_name = '%s'".formatted(table, col)) > 0;
    }
}
