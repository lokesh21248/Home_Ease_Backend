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
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class DynamicDurationPricingAndExtensionTest {

    static final String PINCODE = "500081";
    static final double CUSTOMER_LAT = 17.4486, CUSTOMER_LNG = 78.3908;
    static final AtomicLong PHONES = new AtomicLong(7_400_000_000L);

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
        Path target = Files.createTempDirectory("flyway-v30-dur");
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
    @Autowired WorkerRepository workerRepository;
    @Autowired WorkerAvailabilityRepository workerAvailabilityRepository;
    @Autowired ServiceablePincodeRepository pincodeRepository;
    @Autowired BookingRepository bookingRepository;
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
                .email("u." + n + "@v30.homeease.local")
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

    private Worker seedVerifiedWorker(User workerUser, UUID serviceId) throws Exception {
        Worker worker = workerRepository.save(Worker.builder()
                .user(workerUser)
                .kycStatus("APPROVED")
                .isOnline(true)
                .isVerified(true)
                .currentLat(CUSTOMER_LAT)
                .currentLng(CUSTOMER_LNG)
                .lastLocationUpdatedAt(Instant.now())
                .workingPincodes(PINCODE)
                .build());

        for (int dow = 1; dow <= 7; dow++) {
            workerAvailabilityRepository.save(WorkerAvailability.builder()
                    .worker(worker)
                    .dayOfWeek(dow)
                    .isAvailable(true)
                    .startTime(LocalTime.of(7, 0))
                    .endTime(LocalTime.of(22, 0))
                    .slotDurationMins(60)
                    .build());
        }

        mockMvc.perform(as(workerUser, post("/api/v1/workers/services"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceIds": ["%s"],
                                  "workingPincodes": "%s"
                                }
                                """.formatted(serviceId, PINCODE)))
                .andExpect(status().isOk());

        return worker;
    }

    // The application defaults to closed on Sunday. Duration/extension tests
    // need a normally open business day regardless of when CI is executed.
    private static LocalDate nextOpenTestDay() {
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(2);
        return date.getDayOfWeek() == java.time.DayOfWeek.SUNDAY ? date.plusDays(1) : date;
    }

    private JsonNode json(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        String body = result.andReturn().getResponse().getContentAsString();
        return body.isBlank() ? objectMapper.nullNode() : objectMapper.readTree(body);
    }

    @Test
    @DisplayName("V30 migration applies cleanly and creates service_duration_options & extension schema")
    void v30Migration_schemaAndViewPresent() {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '30' AND success = true",
                Integer.class
        );
        assertThat(count).isEqualTo(1);

        Integer viewExists = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.views WHERE table_name = 'service_duration_options'",
                Integer.class
        );
        assertThat(viewExists).isEqualTo(1);
    }

    @Test
    @DisplayName("Custom positive minutes expand stale bounds and preserve distinct default, pricing and short bookings")
    void customShortDurationsAreAccepted() throws Exception {
        ensurePincodeSeeded();
        User admin = newUser(UserRole.ADMIN, "Admin Custom Minutes");
        User customer = newUser(UserRole.CUSTOMER, "Customer Custom Minutes");
        User workerUser = newUser(UserRole.WORKER, "Worker Custom Minutes");
        JsonNode created = json(mockMvc.perform(as(admin, post("/api/v1/admin/services"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {
                          "name": "Custom Minute Cleaning",
                          "slug": "custom-minute-cleaning",
                          "imageUrl": "https://cdn.homeease.in/short.jpg",
                          "basePrice": 35,
                          "pricingType": "FIXED",
                          "minDurationMinutes": 60,
                          "maxDurationMinutes": 240,
                          "defaultDurationMinutes": 10,
                          "durationIntervalMinutes": 1,
                          "workerPayout": 25,
                          "bookingTypes": ["INSTANT", "SCHEDULED"],
                          "durationOptions": [
                            {"minutes": 5, "price": 35, "isDefault": false, "active": true},
                            {"minutes": 10, "price": 50, "isDefault": true, "active": true},
                            {"minutes": 17, "price": 70, "isDefault": false, "active": true}
                          ]
                        }
                        """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.minDurationMinutes").value(5))
                .andExpect(jsonPath("$.defaultDurationMinutes").value(10))
                .andExpect(jsonPath("$.durationIntervalMinutes").value(1))
                .andExpect(jsonPath("$.durationOptions.length()").value(3)));
        UUID serviceId = UUID.fromString(created.get("serviceId").asText());
        seedVerifiedWorker(workerUser, serviceId);
        mockMvc.perform(as(admin, post("/api/v1/admin/services/{id}/durations", serviceId))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"minutes\":3,\"price\":20,\"isActive\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minutes").value(3));
        mockMvc.perform(get("/api/v1/services/{id}", serviceId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.minDurationMinutes").value(3))
                .andExpect(jsonPath("$.defaultDurationMinutes").value(10));
        mockMvc.perform(as(admin, post("/api/v1/admin/services/{id}/durations", serviceId))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"minutes\":0,\"price\":20}"))
                .andExpect(status().isBadRequest());
        LocalDate day = nextOpenTestDay();
        mockMvc.perform(as(customer, post("/api/v1/bookings/validate"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {
                          "serviceId":"%s", "bookingType":"SCHEDULED",
                          "requestedDurationMinutes":5, "pincode":"%s",
                          "userLat":%s,"userLng":%s,"scheduledDate":"%s","timeSlot":"14:00"
                        }
                        """.formatted(serviceId, PINCODE, CUSTOMER_LAT, CUSTOMER_LNG, day)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.durationMinutes").value(5));
    }

    @Test
    @DisplayName("Admin duration rules validate bounds/duplicates/defaults, support reorder, preserve booking snapshots, and validate buffer conflicts + extensions")
    void fullDynamicDurationAndExtensionFlow() throws Exception {
        ensurePincodeSeeded();
        User admin = newUser(UserRole.ADMIN, "Admin Duration");
        User customer = newUser(UserRole.CUSTOMER, "Customer Duration");
        User workerUser = newUser(UserRole.WORKER, "Worker Duration");

        // 1. Admin creates a service
        JsonNode created = json(mockMvc.perform(as(admin, post("/api/v1/admin/services"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Deep Kitchen Cleaning",
                                  "slug": "deep-kitchen-cleaning-v30",
                                  "shortDescription": "Degreasing & sanitization",
                                  "description": "Full kitchen deep clean",
                                  "imageUrl": "https://cdn.homeease.in/kitchen.jpg",
                                  "basePrice": 499.00,
                                  "estimatedMinutes": 60,
                                  "pricingType": "BASE_PLUS_ADDITIONAL",
                                  "bookingTypes": ["INSTANT", "SCHEDULED"],
                                  "isActive": true
                                }
                                """))
                .andExpect(status().isCreated()));

        UUID serviceId = UUID.fromString(created.get("serviceId").asText());
        Worker worker = seedVerifiedWorker(workerUser, serviceId);

        // 2. Validation guard: duplicate minutes -> 400
        mockMvc.perform(as(admin, put("/api/v1/admin/services/{id}/durations/bulk", serviceId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "pricingType": "BASE_PLUS_ADDITIONAL",
                                  "durationUnit": "MINUTES",
                                  "minDurationMinutes": 60,
                                  "maxDurationMinutes": 180,
                                  "durationIntervalMinutes": 30,
                                  "defaultDurationMinutes": 60,
                                  "basePrice": 499.00,
                                  "options": [
                                    {"minutes": 60, "price": 499.00, "isDefault": true, "active": true, "displayOrder": 1},
                                    {"minutes": 60, "price": 599.00, "isDefault": false, "active": true, "displayOrder": 2}
                                  ]
                                }
                                """))
                .andExpect(status().isBadRequest());

        // 3. Admin configures valid BASE_PLUS_ADDITIONAL duration options + 30 min worker buffer + extension permission
        JsonNode bulkSaved = json(mockMvc.perform(as(admin, put("/api/v1/admin/services/{id}/durations/bulk", serviceId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "pricingType": "BASE_PLUS_ADDITIONAL",
                                  "durationUnit": "MINUTES",
                                  "minDurationMinutes": 60,
                                  "maxDurationMinutes": 180,
                                  "durationIntervalMinutes": 30,
                                  "defaultDurationMinutes": 90,
                                  "basePrice": 499.00,
                                  "hourlyPrice": 300.00,
                                  "additionalIntervalMinutes": 30,
                                  "additionalIntervalPrice": 150.00,
                                  "workerPayout": 400.00,
                                  "allowAdditionalTime": true,
                                  "maxExtensionMinutes": 90,
                                  "workerBufferMinutes": 30,
                                  "options": [
                                    {"minutes": 60, "label": "1 hour", "price": 499.00, "workerPayout": 400.00, "isDefault": false, "active": true, "displayOrder": 1, "pricingMode": "AUTO"},
                                    {"minutes": 90, "label": "1 hour 30 minutes", "price": 649.00, "workerPayout": 520.00, "isDefault": true, "isPopular": true, "active": true, "displayOrder": 2, "pricingMode": "AUTO"},
                                    {"minutes": 120, "label": "2 hours", "price": 799.00, "workerPayout": 650.00, "isDefault": false, "active": true, "displayOrder": 3, "pricingMode": "MANUAL"}
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[1].isDefault").value(true))
                .andExpect(jsonPath("$[1].workerPayout").value(520.0)));

        UUID dur60Id = UUID.fromString(bulkSaved.get(0).get("durationId").asText());
        UUID dur90Id = UUID.fromString(bulkSaved.get(1).get("durationId").asText());
        UUID dur120Id = UUID.fromString(bulkSaved.get(2).get("durationId").asText());

        // 4. Reorder duration options
        mockMvc.perform(as(admin, patch("/api/v1/admin/services/{id}/durations/reorder", serviceId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "durationIds": ["%s", "%s", "%s"]
                                }
                                """.formatted(dur90Id, dur60Id, dur120Id)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].durationId").value(dur90Id.toString()));

        // 5. Public service detail exposes durationOptions & new configuration
        JsonNode detail = json(mockMvc.perform(get("/api/v1/services/{id}", serviceId))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.pricingType").value("BASE_PLUS_ADDITIONAL"))
                        .andExpect(jsonPath("$.defaultDurationMinutes").value(90))
                        .andExpect(jsonPath("$.allowAdditionalTime").value(true))
                        .andExpect(jsonPath("$.maxExtensionMinutes").value(90))
                        .andExpect(jsonPath("$.durationOptions[0].minutes").value(90)));

        int pricingVersionBeforeUpdate = detail.get("pricingVersion").asInt();

        // 6. Validate booking at 14:00 for 90 mins (succeeds)
        LocalDate tomorrow = nextOpenTestDay();
        mockMvc.perform(as(customer, post("/api/v1/bookings/validate"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "bookingType": "SCHEDULED",
                                  "durationId": "%s",
                                  "requestedDurationMinutes": 90,
                                  "pincode": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "scheduledDate": "%s",
                                  "timeSlot": "14:00",
                                  "expectedPricingVersion": %d
                                }
                                """.formatted(serviceId, dur90Id, PINCODE, CUSTOMER_LAT, CUSTOMER_LNG, tomorrow, pricingVersionBeforeUpdate)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.workerAvailable").value(true))
                .andExpect(jsonPath("$.slotAvailable").value(true))
                .andExpect(jsonPath("$.durationMinutes").value(90))
                .andExpect(jsonPath("$.bufferDurationMinutes").value(30));

        // 7. Confirm first booking (14:00 - 15:30 + 30m buffer = worker busy until 16:00)
        JsonNode firstBooking = json(mockMvc.perform(as(customer, post("/api/v1/bookings/scheduled"))
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "durationId": "%s",
                                  "requestedDurationMinutes": 90,
                                  "scheduledDate": "%s",
                                  "timeSlot": "14:00",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD",
                                  "expectedPricingVersion": %d
                                }
                                """.formatted(serviceId, dur90Id, tomorrow, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE, pricingVersionBeforeUpdate)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.confirmedDurationMinutes").value(90))
                .andExpect(jsonPath("$.workerPayout").value(520.0)));

        UUID firstBookingId = UUID.fromString(firstBooking.get("bookingId").asText());
        BigDecimal snapshotTotalBeforePriceEdit = new BigDecimal(firstBooking.get("totalAmount").asText());

        // 8. Validate 15:30 slot on the SAME day -> buffer (30m after 15:30 = 16:00) makes worker unavailable!
        mockMvc.perform(as(customer, post("/api/v1/bookings/validate"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "bookingType": "SCHEDULED",
                                  "durationId": "%s",
                                  "requestedDurationMinutes": 60,
                                  "pincode": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "scheduledDate": "%s",
                                  "timeSlot": "15:30"
                                }
                                """.formatted(serviceId, dur60Id, PINCODE, CUSTOMER_LAT, CUSTOMER_LNG, tomorrow)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.workerAvailable").value(false));

        // 9. Admin increases 90-min price to 899 -> old confirmed booking snapshot remains untouched!
        mockMvc.perform(as(admin, put("/api/v1/admin/services/{id}/durations/bulk", serviceId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "pricingType": "BASE_PLUS_ADDITIONAL",
                                  "durationUnit": "MINUTES",
                                  "minDurationMinutes": 60,
                                  "maxDurationMinutes": 180,
                                  "durationIntervalMinutes": 30,
                                  "defaultDurationMinutes": 90,
                                  "basePrice": 599.00,
                                  "additionalIntervalMinutes": 30,
                                  "additionalIntervalPrice": 200.00,
                                  "workerPayout": 480.00,
                                  "allowAdditionalTime": true,
                                  "maxExtensionMinutes": 90,
                                  "workerBufferMinutes": 30,
                                  "options": [
                                    {"minutes": 90, "label": "1 hour 30 minutes", "price": 899.00, "workerPayout": 700.00, "isDefault": true, "active": true, "displayOrder": 1}
                                  ]
                                }
                                """))
                .andExpect(status().isOk());

        Booking persistedAfterEdit = bookingRepository.findById(firstBookingId).orElseThrow();
        assertThat(persistedAfterEdit.getTotalAmount()).isEqualByComparingTo(snapshotTotalBeforePriceEdit);
        assertThat(persistedAfterEdit.getWorkerPayoutSnapshot()).isEqualByComparingTo("520.00");

        // Old pricingVersion in validate flags priceChanged = true
        mockMvc.perform(as(customer, post("/api/v1/bookings/validate"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "bookingType": "INSTANT",
                                  "requestedDurationMinutes": 90,
                                  "pincode": "%s",
                                  "expectedPricingVersion": %d
                                }
                                """.formatted(serviceId, PINCODE, pricingVersionBeforeUpdate)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.priceChanged").value(true));

        // 10. Place a second confirmed booking later at 17:00 (clear 60m gap after 15:30+30m=16:00)
        JsonNode laterBooking = json(mockMvc.perform(as(customer, post("/api/v1/bookings/scheduled"))
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "requestedDurationMinutes": 90,
                                  "scheduledDate": "%s",
                                  "timeSlot": "17:00",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD"
                                }
                                """.formatted(serviceId, tomorrow, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED")));
        assertThat(laterBooking.get("bookingId").asText()).isNotBlank();

        // Move first booking to IN_PROGRESS for extension tests
        persistedAfterEdit.setStatus(BookingStage.IN_PROGRESS);
        persistedAfterEdit.setStartedAt(Instant.now());
        bookingRepository.save(persistedAfterEdit);

        // 11. Trying to extend first booking (14:00-15:30) by 90 mins (ends 17:00, +30m buffer overlaps 17:00 booking!) -> 409 SCHEDULE_CONFLICT
        mockMvc.perform(as(workerUser, post("/api/v1/workers/bookings/{id}/extensions", firstBookingId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "additionalMinutes": 90,
                                  "reason": "Too much extra work"
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCHEDULE_CONFLICT"));

        // 12. Valid 30-min extension (ends 16:00, +30m buffer = 16:30 < 17:00) succeeds & awaits customer approval
        JsonNode extCreated = json(mockMvc.perform(as(workerUser, post("/api/v1/workers/bookings/{id}/extensions", firstBookingId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "additionalMinutes": 30,
                                  "reason": "Deep oven degreasing requested"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.additionalMinutes").value(30)));

        UUID extensionId = UUID.fromString(extCreated.get("extensionId").asText());

        // Customer approves extension -> booking extendedDurationMinutes & expectedCompletionAt update cleanly
        mockMvc.perform(as(customer, post("/api/v1/bookings/{id}/extensions/{extId}/approve", firstBookingId, extensionId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        Booking updatedAfterApprove = bookingRepository.findById(firstBookingId).orElseThrow();
        assertThat(updatedAfterApprove.getExtendedDurationMinutes()).isEqualTo(30);
        assertThat(updatedAfterApprove.getExtraAmount()).isGreaterThan(BigDecimal.ZERO);
        assertThat(updatedAfterApprove.getTotalAmount()).isGreaterThan(snapshotTotalBeforePriceEdit);
        assertThat(updatedAfterApprove.getExpectedCompletionAt()).isAfter(persistedAfterEdit.getScheduledEndAt());
    }
}
