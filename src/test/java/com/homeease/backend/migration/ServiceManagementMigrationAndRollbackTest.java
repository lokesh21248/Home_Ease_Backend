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
