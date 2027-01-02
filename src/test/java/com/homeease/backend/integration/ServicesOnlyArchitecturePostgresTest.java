package com.homeease.backend.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import com.homeease.backend.security.JwtService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end Services-Only Architecture verification on real PostgreSQL + Flyway V1..V28 + Redis + MockMvc.
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class ServicesOnlyArchitecturePostgresTest {

    static final String PINCODE = "500081";
    static final double CUSTOMER_LAT = 17.4486, CUSTOMER_LNG = 78.3908;
    static final double WORKER_LAT = 17.4435, WORKER_LNG = 78.3772;
    static final AtomicLong PHONES = new AtomicLong(7_100_000_000L);

    private static EmbeddedPostgres postgres;
    private static com.github.fppt.jedismock.RedisServer redis;
    private static Path migrations;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) throws Exception {
        postgres = EmbeddedPostgres.start();
        redis = com.github.fppt.jedismock.RedisServer.newRedisServer().start();
        migrations = migrationsWithoutPostgis();

        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres") + "&stringtype=unspecified");
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.locations", () -> "filesystem:" + migrations.toAbsolutePath());
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.data.redis.url", () -> "redis://" + redis.getHost() + ":" + redis.getBindPort());
        registry.add("spring.kafka.bootstrap-servers", () -> "");
        registry.add("homeease.kafka.outbox.enabled", () -> "false");
        registry.add("homeease.auth.guest-booking-enabled", () -> "true");
        registry.add("homeease.dispatch.recovery.initial-delay-ms", () -> "3600000");
    }

    private static Path migrationsWithoutPostgis() throws IOException {
        Path source = Path.of("src/main/resources/db/migration/postgresql");
        Path target = Files.createTempDirectory("flyway-so-arch");
        try (var files = Files.list(source)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".sql"))::iterator) {
                String sql = Files.readString(f, StandardCharsets.UTF_8);
                String name = f.getFileName().toString();
                if (name.startsWith("V24__")) {
                    sql = "-- V24 skipped in PostGIS-less EmbeddedPostgres\n";
                } else if (name.startsWith("V17__")) {
                    int from = sql.indexOf("CREATE EXTENSION IF NOT EXISTS postgis;");
                    String endMarker = "EXECUTE FUNCTION sync_worker_location();";
                    int to = sql.indexOf(endMarker);
                    if (from >= 0 && to > from) {
                        sql = sql.substring(0, from) + "-- PostGIS block skipped\n"
                                + sql.substring(to + endMarker.length());
                    }
                }
                Files.writeString(target.resolve(name), sql, StandardCharsets.UTF_8);
            }
        }
        return target;
    }

    @AfterAll
    static void stopInfrastructure() throws Exception {
        if (redis != null) redis.stop();
        if (postgres != null) postgres.close();
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtService jwtService;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository userRepository;
    @Autowired ServiceRepository serviceRepository;
    @Autowired SubServiceRepository subServiceRepository;
    @Autowired WorkerRepository workerRepository;
    @Autowired WorkerServiceLinkRepository workerServiceLinkRepository;
    @Autowired WorkerAvailabilityRepository workerAvailabilityRepository;
    @Autowired ServiceablePincodeRepository pincodeRepository;
    @Autowired CouponRepository couponRepository;
    @SpyBean SimpMessagingTemplate stomp;

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(user);
    }

    private MockHttpServletRequestBuilder as(User user, MockHttpServletRequestBuilder req) {
        return req.header("Authorization", bearer(user));
    }

    private User newUser(UserRole role, String label) {
        long n = PHONES.incrementAndGet();
        return userRepository.save(User.builder()
                .fullName(label)
                .phoneNumber("+91" + n)
                .email("u." + n + "@test.homeease.local")
                .role(role)
                .build());
    }

    private void ensurePincodeSeeded() {
        if (!pincodeRepository.existsByPincodeAndIsActiveTrue(PINCODE)) {
            pincodeRepository.save(ServiceablePincode.builder()
                    .pincode(PINCODE)
                    .areaName("Madhapur")
                    .isActive(true)
                    .build());
        }
    }

    private int count(String sql, Object... args) {
        Integer c = jdbc.queryForObject(sql, Integer.class, args);
        return c == null ? 0 : c;
    }

    private JsonNode json(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        String body = result.andReturn().getResponse().getContentAsString();
        return body.isBlank() ? objectMapper.nullNode() : objectMapper.readTree(body);
    }

    @Test
    @DisplayName("V28 backfilled deterministic default sub-services, explore canonical links, and migration audit cleanly")
    void v28Migration_backfillsCanonicalDefaultsAndAudit() {
        assertThat(count("SELECT count(*) FROM flyway_schema_history WHERE version = '28' AND success = true"))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM services WHERE default_sub_service_id IS NULL"))
                .as("Every service must have a deterministic default_sub_service_id")
                .isZero();
        assertThat(count("SELECT count(*) FROM explore_services WHERE deleted_at IS NULL AND canonical_service_id IS NULL"))
                .as("Every explore service must link/promote to a canonical service_id")
                .isZero();
        assertThat(count("SELECT count(*) FROM catalog_migration_audit"))
                .as("Migration audit records populated")
                .isGreaterThan(0);
    }

    @Test
    @DisplayName("Admin Service CRUD atomically syncs internal default sub-service, rejects duplicate slug 409, and preserves historical booking price")
    void adminServiceLifecycle_andPriceImmutabilityOnHistoricalBookings() throws Exception {
        ensurePincodeSeeded();
        User admin = newUser(UserRole.ADMIN, "Admin Reviewer");
        User customer = newUser(UserRole.CUSTOMER, "Customer Fan");

        // 1. Admin creates Fan Installation directly
        String createPayload = """
                {
                  "name": "Ceiling Fan Installation",
                  "slug": "ceiling-fan-installation",
                  "shortDescription": "Standard ceiling fan mounting and wiring check",
                  "description": "Complete safe mounting, capacitor check, and regulator wiring.",
                  "imageUrl": "https://cdn.homeease.in/fan-install.jpg",
                  "bannerImageUrl": "https://cdn.homeease.in/fan-install-banner.jpg",
                  "basePrice": 249.00,
                  "estimatedMinutes": 45,
                  "pricingType": "FIXED",
                  "bookingTypes": ["INSTANT", "SCHEDULED"],
                  "isActive": true,
                  "isFeatured": true,
                  "displayOrder": 5
                }
                """;

        JsonNode created = json(mockMvc.perform(as(admin, post("/api/v1/admin/services"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("Ceiling Fan Installation"))
                .andExpect(jsonPath("$.slug").value("ceiling-fan-installation"))
                .andExpect(jsonPath("$.basePrice").value(249.0))
                .andExpect(jsonPath("$.estimatedMinutes").value(45))
                .andExpect(jsonPath("$.isFeatured").value(true))
                .andExpect(jsonPath("$.defaultSubServiceId").isNotEmpty()));

        UUID serviceId = UUID.fromString(created.get("serviceId").asText());
        UUID defaultSubId = UUID.fromString(created.get("defaultSubServiceId").asText());

        SubService defaultSub = subServiceRepository.findById(defaultSubId).orElseThrow();
        assertThat(defaultSub.getService().getServiceId()).isEqualTo(serviceId);
        assertThat(defaultSub.getIsDefault()).isTrue();
        assertThat(defaultSub.getBasePrice()).isEqualByComparingTo("249.00");
        assertThat(defaultSub.getEstimatedMins()).isEqualTo(45);

        // 2. Duplicate slug rejected with 409 Conflict
        mockMvc.perform(as(admin, post("/api/v1/admin/services"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createPayload.replace("Ceiling Fan Installation", "Another Fan Service")))
                .andExpect(status().isConflict());

        // 3. Customer places an Instant booking using ONLY serviceId (no subServices array!)
        String bookingBody = """
                {
                  "serviceId": "%s",
                  "quantity": 1,
                  "userLat": %s,
                  "userLng": %s,
                  "pincode": "%s",
                  "paymentMethod": "COD",
                  "recipientName": "Customer Fan",
                  "recipientPhone": "9876543210",
                  "recipientAddress": "Flat 301 Madhapur"
                }
                """.formatted(serviceId, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE);

        JsonNode bookingResp = json(mockMvc.perform(as(customer, post("/api/v1/bookings/instant"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookingBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceId").value(serviceId.toString()))
                .andExpect(jsonPath("$.totalAmount").value(249.0)));
        UUID bookingId = UUID.fromString(bookingResp.get("bookingId").asText());

        // 4. Admin updates price to 349.00 & duration to 60 mins -> default sub-service syncs, OLD booking stays 249.00!
        String updatePayload = """
                {
                  "name": "Ceiling Fan Installation",
                  "slug": "ceiling-fan-installation",
                  "shortDescription": "Updated fan install",
                  "description": "Includes canopy alignment and noise test.",
                  "imageUrl": "https://cdn.homeease.in/fan-install-v2.jpg",
                  "basePrice": 349.00,
                  "estimatedMinutes": 60,
                  "pricingType": "FIXED",
                  "bookingTypes": ["INSTANT", "SCHEDULED"],
                  "isActive": true,
                  "isFeatured": true,
                  "displayOrder": 5
                }
                """;

        mockMvc.perform(as(admin, put("/api/v1/admin/services/" + serviceId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updatePayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.basePrice").value(349.0))
                .andExpect(jsonPath("$.estimatedMinutes").value(60));

        SubService syncedSub = subServiceRepository.findById(defaultSubId).orElseThrow();
        assertThat(syncedSub.getBasePrice()).isEqualByComparingTo("349.00");
        assertThat(syncedSub.getEstimatedMins()).isEqualTo(60);

        BigDecimal savedBookingTotal = jdbc.queryForObject(
                "SELECT total_amount FROM bookings WHERE booking_id = ?", BigDecimal.class, bookingId);
        BigDecimal savedLineItemPrice = jdbc.queryForObject(
                "SELECT unit_price FROM booking_services WHERE booking_id = ?", BigDecimal.class, bookingId);
        assertThat(savedBookingTotal).isEqualByComparingTo("249.00");
        assertThat(savedLineItemPrice).isEqualByComparingTo("249.00");

        // 5. Admin DELETE /status preserves historical booking and deactivates service
        mockMvc.perform(as(admin, delete("/api/v1/admin/services/" + serviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("deactivated")));

        mockMvc.perform(as(admin, get("/api/v1/admin/services/" + serviceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isActive").value(false));

        // 6. Customer booking an inactive service must be rejected cleanly with 4xx
        mockMvc.perform(as(customer, post("/api/v1/bookings/instant"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bookingBody))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Full E2E: Admin creates service -> Worker selects serviceIds -> Customer Instant + Scheduled + Guest bookings & Dispatch matching")
    void servicesOnlyEndToEnd_workerMatching_quote_andRejectionScenarios() throws Exception {
        ensurePincodeSeeded();
        User admin = newUser(UserRole.ADMIN, "Admin E2E");
        User customer = newUser(UserRole.CUSTOMER, "Ramesh Customer");
        User qualifiedWorkerUser = newUser(UserRole.WORKER, "Raju Electrician");
        User unrelatedWorkerUser = newUser(UserRole.WORKER, "Suresh Plumber");

        // Create two independent services via Admin API
        JsonNode fanJson = json(mockMvc.perform(as(admin, post("/api/v1/admin/services"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Regulator Switch Fix",
                                  "slug": "regulator-switch-fix",
                                  "shortDescription": "Replace damaged fan regulator",
                                  "description": "Test and replace fan regulator module.",
                                  "imageUrl": "https://cdn.homeease.in/switch.jpg",
                                  "basePrice": 199.00,
                                  "estimatedMinutes": 40,
                                  "pricingType": "FIXED",
                                  "bookingTypes": ["INSTANT", "SCHEDULED"],
                                  "isActive": true,
                                  "isFeatured": true,
                                  "displayOrder": 1
                                }
                                """))
                .andExpect(status().isCreated()));
        UUID fanServiceId = UUID.fromString(fanJson.get("serviceId").asText());

        JsonNode pipeJson = json(mockMvc.perform(as(admin, post("/api/v1/admin/services"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Tap Washers Replacement",
                                  "slug": "tap-washers-replacement",
                                  "description": "Stop dripping bathroom taps.",
                                  "imageUrl": "https://cdn.homeease.in/tap.jpg",
                                  "basePrice": 149.00,
                                  "estimatedMinutes": 30,
                                  "pricingType": "STARTING_FROM",
                                  "bookingTypes": ["SCHEDULED"],
                                  "isActive": true,
                                  "isFeatured": false,
                                  "displayOrder": 2
                                }
                                """))
                .andExpect(status().isCreated()));
        UUID tapServiceId = UUID.fromString(pipeJson.get("serviceId").asText());

        // Set up both workers online & verified in Madhapur pincode
        Worker qualifiedWorker = workerRepository.save(Worker.builder()
                .user(qualifiedWorkerUser)
                .kycStatus("APPROVED")
                .isOnline(true)
                .isVerified(true)
                .currentLat(WORKER_LAT)
                .currentLng(WORKER_LNG)
                .lastLocationUpdatedAt(Instant.now())
                .workingPincodes(PINCODE)
                .build());
        Worker unrelatedWorker = workerRepository.save(Worker.builder()
                .user(unrelatedWorkerUser)
                .kycStatus("APPROVED")
                .isOnline(true)
                .isVerified(true)
                .currentLat(WORKER_LAT)
                .currentLng(WORKER_LNG)
                .lastLocationUpdatedAt(Instant.now())
                .workingPincodes(PINCODE)
                .build());

        // Seed all 7 days working schedule for scheduled-booking matching
        for (int day = 1; day <= 7; day++) {
            workerAvailabilityRepository.save(WorkerAvailability.builder()
                    .worker(qualifiedWorker).dayOfWeek(day).isAvailable(true)
                    .startTime(LocalTime.of(8, 0)).endTime(LocalTime.of(22, 0)).slotDurationMins(60).build());
            workerAvailabilityRepository.save(WorkerAvailability.builder()
                    .worker(unrelatedWorker).dayOfWeek(day).isAvailable(true)
                    .startTime(LocalTime.of(8, 0)).endTime(LocalTime.of(22, 0)).slotDurationMins(60).build());
        }

        // Worker 1 selects canonical fanServiceId via Worker API
        mockMvc.perform(as(qualifiedWorkerUser, post("/api/v1/workers/services"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceIds": ["%s"],
                                  "workingPincodes": "%s"
                                }
                                """.formatted(fanServiceId, PINCODE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serviceIds[0]").value(fanServiceId.toString()));

        // Worker 2 selects only tapServiceId (unqualified for fan)
        mockMvc.perform(as(unrelatedWorkerUser, post("/api/v1/workers/services"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceIds": ["%s"],
                                  "workingPincodes": "%s"
                                }
                                """.formatted(tapServiceId, PINCODE)))
                .andExpect(status().isOk());

        // Verify GET /workers/services returns canonical serviceIds & serviceNames
        mockMvc.perform(as(qualifiedWorkerUser, get("/api/v1/workers/services")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serviceIds[0]").value(fanServiceId.toString()))
                .andExpect(jsonPath("$.data.serviceNames[0]").value("Regulator Switch Fix"));

        // Verify public catalog, slug lookup, resolve, and server-side quote with coupon
        mockMvc.perform(get("/api/v1/services/by-slug/regulator-switch-fix"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceId").value(fanServiceId.toString()));

        mockMvc.perform(get("/api/v1/services/" + fanServiceId + "/resolve"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.defaultSubServiceId").isNotEmpty());

        couponRepository.save(Coupon.builder()
                .code("FAN50")
                .discountType(DiscountModel.FIXED_AMOUNT)
                .discountVal(new BigDecimal("50.00"))
                .minOrderValue(new BigDecimal("150.00"))
                .validFrom(Instant.now().minus(1, ChronoUnit.DAYS))
                .validUntil(Instant.now().plus(7, ChronoUnit.DAYS))
                .usageLimit(10)
                .timesUsed(0)
                .isActive(true)
                .build());

        mockMvc.perform(post("/api/v1/services/" + fanServiceId + "/quote")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\":2,\"couponCode\":\"FAN50\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unitPrice").value(199.0))
                .andExpect(jsonPath("$.baseSubtotal").value(398.0))
                .andExpect(jsonPath("$.discountAmount").value(50.0))
                .andExpect(jsonPath("$.couponApplied").value(true));

        // Unsupported booking type (INSTANT on SCHEDULED-only tapServiceId) must reject
        mockMvc.perform(as(customer, post("/api/v1/bookings/instant"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD"
                                }
                                """.formatted(tapServiceId, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE)))
                .andExpect(status().isBadRequest());

        // Cross-service subServiceId mismatch must reject
        UUID tapSubId = UUID.fromString(pipeJson.get("defaultSubServiceId").asText());
        mockMvc.perform(as(customer, post("/api/v1/bookings/instant"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "subServices": [{"subServiceId": "%s", "quantity": 1}],
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD"
                                }
                                """.formatted(fanServiceId, tapSubId, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE)))
                .andExpect(status().isBadRequest());

        // Instant booking using canonical serviceId only -> dispatches ONLY to qualifiedWorker, NOT unrelatedWorker!
        JsonNode instantCreated = json(mockMvc.perform(as(customer, post("/api/v1/bookings/instant"))
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "quantity": 1,
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD"
                                }
                                """.formatted(fanServiceId, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SEARCHING")));

        UUID instantBookingId = UUID.fromString(instantCreated.get("bookingId").asText());
        assertThat(count("SELECT count(*) FROM booking_assignment WHERE booking_id = ? AND worker_id = ?",
                instantBookingId, qualifiedWorker.getWorkerId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM booking_assignment WHERE booking_id = ? AND worker_id = ?",
                instantBookingId, unrelatedWorker.getWorkerId())).as("Unqualified worker must never receive offer").isZero();

        // Scheduled booking for STARTING_FROM tapServiceId WITHOUT quoteConfirmed must reject with 400
        LocalDate rawTomorrow = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(2);
        LocalDate tomorrow = rawTomorrow.getDayOfWeek() == java.time.DayOfWeek.SUNDAY ? rawTomorrow.plusDays(1) : rawTomorrow;
        mockMvc.perform(as(customer, post("/api/v1/bookings/scheduled"))
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "quantity": 1,
                                  "scheduledDate": "%s",
                                  "timeSlot": "11:00",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD"
                                }
                                """.formatted(tapServiceId, tomorrow, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE)))
                .andExpect(status().isBadRequest());

        // Scheduled booking for STARTING_FROM tapServiceId WITH confirmed quote -> assigns ONLY unrelatedWorker (tap specialist)!
        JsonNode schedCreated = json(mockMvc.perform(as(customer, post("/api/v1/bookings/scheduled"))
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "quantity": 1,
                                  "scheduledDate": "%s",
                                  "timeSlot": "11:00",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD",
                                  "quoteConfirmed": true,
                                  "confirmedQuoteAmount": 149.00
                                }
                                """.formatted(tapServiceId, tomorrow, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.workerId").value(unrelatedWorker.getWorkerId().toString())));
        assertThat(UUID.fromString(schedCreated.get("workerId").asText())).isEqualTo(unrelatedWorker.getWorkerId());

        // Guest booking using canonical serviceId only -> succeeds and issues scoped booking token
        mockMvc.perform(post("/api/v1/guest/bookings")
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD",
                                  "recipientName": "Guest User",
                                  "recipientPhone": "9876501234",
                                  "recipientAddress": "100 Feet Road, Madhapur"
                                }
                                """.formatted(fanServiceId, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.booking.serviceId").value(fanServiceId.toString()));

        // Cart add + checkout using canonical serviceId only (no subServiceId!)
        mockMvc.perform(as(customer, post("/api/v1/cart/items"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"serviceId\":\"" + fanServiceId + "\",\"quantity\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].serviceId").value(fanServiceId.toString()));

        mockMvc.perform(as(customer, post("/api/v1/cart/checkout"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "bookingType": "INSTANT",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "address": "100 Feet Road, Madhapur",
                                  "pincode": "%s",
                                  "paymentMethod": "COD",
                                  "idempotencyKey": "%s"
                                }
                                """.formatted(CUSTOMER_LAT, CUSTOMER_LNG, PINCODE, UUID.randomUUID().toString())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.serviceId").value(fanServiceId.toString()));
    }
}
