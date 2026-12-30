package com.homeease.backend.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.ServiceOutboxEvent;
import com.homeease.backend.model.entity.ServiceablePincode;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.OutboxStatus;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.ServiceOutboxEventRepository;
import com.homeease.backend.repository.ServiceRepository;
import com.homeease.backend.repository.ServiceablePincodeRepository;
import com.homeease.backend.repository.UserRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.repository.WorkerServiceEligibilityRepository;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.service.ServiceCatalogSyncService;
import com.homeease.backend.service.WorkerPresenceService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Full-stack integration suite covering the Pronto-inspired V29 Service Management Redesign
 * against real Embedded PostgreSQL (V1..V29), in-process JedisMock Redis, and full JWT security filter chain.
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class ServiceManagementRedesignIntegrationTest {

    private static final String PIN_ALLOWED = "500081";
    private static final String PIN_EXCLUDED = "500084";
    private static final double LAT = 17.4486;
    private static final double LNG = 78.3908;
    private static final AtomicLong PHONES = new AtomicLong(9_100_000_000L);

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
        registry.add("homeease.service-sync.poll-interval-ms", () -> "3600000");
    }

    private static Path migrationsWithoutPostgis() throws IOException {
        Path source = Path.of("src/main/resources/db/migration/postgresql");
        Path target = Files.createTempDirectory("flyway-v29-no-postgis");
        try (var files = Files.list(source)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".sql"))::iterator) {
                String sql = Files.readString(f, StandardCharsets.UTF_8);
                String name = f.getFileName().toString();
                if (name.startsWith("V24__")) {
                    sql = "-- V24 PostGIS skipped for EmbeddedPostgres\n";
                } else if (name.startsWith("V17__")) {
                    int from = sql.indexOf("CREATE EXTENSION IF NOT EXISTS postgis;");
                    String endMarker = "EXECUTE FUNCTION sync_worker_location();";
                    int to = sql.indexOf(endMarker);
                    if (from >= 0 && to > from) {
                        sql = sql.substring(0, from) + "-- PostGIS stripped\n" + sql.substring(to + endMarker.length());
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
    @Autowired UserRepository userRepository;
    @Autowired WorkerRepository workerRepository;
    @Autowired ServiceRepository serviceRepository;
    @Autowired ServiceablePincodeRepository pincodeRepository;
    @Autowired BookingRepository bookingRepository;
    @Autowired WorkerServiceEligibilityRepository eligibilityRepository;
    @Autowired ServiceOutboxEventRepository outboxEventRepository;
    @Autowired ServiceCatalogSyncService serviceCatalogSyncService;
    @Autowired WorkerPresenceService workerPresenceService;
    @Autowired RedisTemplate<String, String> redisTemplate;
    @SpyBean SimpMessagingTemplate stomp;

    private User newUser(UserRole role, String label) {
        long n = PHONES.incrementAndGet();
        return userRepository.save(User.builder()
                .fullName(label)
                .phoneNumber("+91" + n)
                .email(label.toLowerCase().replaceAll("[^a-z0-9]", "") + n + "@test.invalid")
                .role(role)
                .build());
    }

    private void ensurePincodes() {
        if (!pincodeRepository.existsByPincodeAndIsActiveTrue(PIN_ALLOWED)) {
            pincodeRepository.save(ServiceablePincode.builder().pincode(PIN_ALLOWED).areaName("Madhapur").isActive(true).build());
        }
        if (!pincodeRepository.existsByPincodeAndIsActiveTrue(PIN_EXCLUDED)) {
            pincodeRepository.save(ServiceablePincode.builder().pincode(PIN_EXCLUDED).areaName("Kokapet").isActive(true).build());
        }
    }

    private MockHttpServletRequestBuilder as(User u, MockHttpServletRequestBuilder req) {
        return req.header("Authorization", "Bearer " + jwtService.generateToken(u));
    }

    private JsonNode json(MvcResult res) throws Exception {
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    @Test
    @DisplayName("RBAC + 5-step Draft/Publish + Optimistic Lock + Hourly Intervals + Starting From Quote Gate")
    void serviceLifecycle_rbac_optimisticLock_hourlyIntervals_andStartingFromGate() throws Exception {
        ensurePincodes();
        User admin = newUser(UserRole.ADMIN, "AdminUser");
        User customer = newUser(UserRole.CUSTOMER, "CustUser");
        User workerUser = newUser(UserRole.WORKER, "WorkerUser");

        // 1. Authorization checks: unauthenticated & non-admin denied from Admin service write APIs
        mockMvc.perform(post("/api/v1/admin/services").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Unauthorized\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(as(customer, post("/api/v1/admin/services").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"CustTry\",\"basePrice\":100}")))
                .andExpect(status().isForbidden());
        mockMvc.perform(as(workerUser, post("/api/v1/admin/services").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"WorkTry\",\"basePrice\":100}")))
                .andExpect(status().isForbidden());

        // 2. Admin creates Hourly service as DRAFT
        JsonNode created = json(mockMvc.perform(as(admin, post("/api/v1/admin/services")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Deep Kitchen Cleaning",
                                  "slug": "deep-kitchen-cleaning-v29",
                                  "shortDescription": "Degreasing & sink sanitization",
                                  "description": "Full kitchen deep cleaning service",
                                  "imageUrl": "https://cdn.homeease.in/kitchen.jpg",
                                  "includedTasks": ["Chimney degreasing", "Tile scrubbing"],
                                  "excludedTasks": ["Structural repairs"],
                                  "pricingType": "HOURLY",
                                  "basePrice": 600.00,
                                  "mrp": 799.00,
                                  "minDurationMinutes": 60,
                                  "maxDurationMinutes": 180,
                                  "additionalIntervalMinutes": 30,
                                  "additionalIntervalPrice": 200.00,
                                  "gstPercentage": 18.00,
                                  "workerPayout": 480.00,
                                  "instantBookingEnabled": true,
                                  "scheduledBookingEnabled": true,
                                  "advanceBookingDays": 7,
                                  "minNoticeMinutes": 45,
                                  "bufferDurationMinutes": 15,
                                  "cancellationPolicy": "Free cancellation 2 hrs prior",
                                  "eligibleSkills": ["Kitchen Deep Care"],
                                  "genderPreference": "ANY",
                                  "equipmentRequirements": "Degreaser spray + microfiber kit",
                                  "requireCompletionPhoto": true,
                                  "requireStartPin": true,
                                  "status": "DRAFT",
                                  "isActive": false,
                                  "isFeatured": true,
                                  "displayOrder": 1
                                }
                                """)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.serviceCode").isNotEmpty())
                .andExpect(jsonPath("$.platformCommission").value(120.00))
                .andReturn());

        String serviceId = created.get("serviceId").asText();
        long v0 = created.get("version").asLong();

        // DRAFT must NOT be exposed in public customer catalog
        mockMvc.perform(get("/api/v1/services"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.serviceId == '" + serviceId + "')]").isEmpty());

        // Optimistic lock mismatch on stale expectedVersion must return 409
        mockMvc.perform(as(admin, put("/api/v1/admin/services/" + serviceId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Deep Kitchen Cleaning Pro",
                                  "basePrice": 600.00,
                                  "expectedVersion": %d
                                }
                                """.formatted(v0 + 99))))
                .andExpect(status().isConflict());

        // Valid update + Publish
        mockMvc.perform(as(admin, post("/api/v1/admin/services/" + serviceId + "/publish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"isFeatured\": true, \"displayOrder\": 1}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PUBLISHED"))
                .andExpect(jsonPath("$.isActive").value(true));

        // Paged admin filter queries must succeed cleanly on PostgreSQL with and without search parameter
        mockMvc.perform(as(admin, get("/api/v1/admin/services?status=PUBLISHED")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray());
        mockMvc.perform(as(admin, get("/api/v1/admin/services?status=PUBLISHED&search=kitchen")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].serviceId").value(serviceId.toString()));

        // 3. Hourly Quote test: 120 mins = 60 min base (600) + 2 x 30m intervals (400) = 1000 + 18% GST (180) = 1180
        mockMvc.perform(post("/api/v1/services/" + serviceId + "/quote")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestedDurationMinutes\": 120}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unitPrice").value(600.0))
                .andExpect(jsonPath("$.baseSubtotal").value(1000.0))
                .andExpect(jsonPath("$.additionalDurationMinutes").value(60))
                .andExpect(jsonPath("$.additionalDurationCharge").value(400.0))
                .andExpect(jsonPath("$.taxAmount").value(180.0))
                .andExpect(jsonPath("$.totalPayable").value(1180.0));

        // Out-of-bounds duration rejected (240 > max 180)
        mockMvc.perform(post("/api/v1/services/" + serviceId + "/quote")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestedDurationMinutes\": 240}"))
                .andExpect(status().isBadRequest());

        // 4. Starting From confirmed quote gate
        JsonNode sf = json(mockMvc.perform(as(admin, post("/api/v1/admin/services")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Full Home Waterproofing Inspection",
                                  "imageUrl": "https://cdn.homeease.in/waterproof.jpg",
                                  "pricingType": "STARTING_FROM",
                                  "basePrice": 299.00,
                                  "gstPercentage": 18.00,
                                  "status": "PUBLISHED",
                                  "isActive": true
                                }
                                """)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.requireConfirmedQuote").value(true))
                .andReturn());

        String sfId = sf.get("serviceId").asText();

        // Without quoteConfirmed=true -> 400 Bad Request
        mockMvc.perform(as(customer, post("/api/v1/bookings/instant")
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD"
                                }
                                """.formatted(sfId, LAT, LNG, PIN_ALLOWED))))
                .andExpect(status().isBadRequest());

        // With quoteConfirmed=true & custom confirmed pre-tax quote 400.00 -> 200 OK & 400 + 18% GST = 472.00
        JsonNode sfBooked = json(mockMvc.perform(as(customer, post("/api/v1/bookings/instant")
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD",
                                  "quoteConfirmed": true,
                                  "confirmedQuoteAmount": 400.00
                                }
                                """.formatted(sfId, LAT, LNG, PIN_ALLOWED))))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(new BigDecimal(sfBooked.get("totalAmount").asText())).isEqualByComparingTo("472.00");
    }

    @Test
    @DisplayName("Pricing Sync: Redis Cache Invalidation, Outbox Retry, Stale Version 409, Historical Booking Preservation")
    void pricingSync_stale409_historicalSnapshotImmutability_redisAndOutboxRetry() throws Exception {
        ensurePincodes();
        User admin = newUser(UserRole.ADMIN, "PriceAdmin");
        User customer = newUser(UserRole.CUSTOMER, "PriceCust");

        JsonNode created = json(mockMvc.perform(as(admin, post("/api/v1/admin/services")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Sofa Foam Steam Wash",
                                  "imageUrl": "https://cdn.homeease.in/sofa.jpg",
                                  "pricingType": "FIXED",
                                  "basePrice": 500.00,
                                  "gstPercentage": 18.00,
                                  "workerPayout": 380.00,
                                  "minDurationMinutes": 60,
                                  "status": "PUBLISHED",
                                  "isActive": true
                                }
                                """)))
                .andExpect(status().isCreated())
                .andReturn());

        UUID serviceUuid = UUID.fromString(created.get("serviceId").asText());
        String serviceId = serviceUuid.toString();

        // Populate Redis read-through cache via customer detail fetch
        mockMvc.perform(get("/api/v1/services/" + serviceId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pricingVersion").value(1));
        assertThat(redisTemplate.hasKey(ServiceCatalogSyncService.CACHE_DETAIL_PREFIX + serviceId)).isTrue();

        // Booking #1 placed at v1 (total = 500 + 90 GST = 590.00; workerPayout = 380.00; commission = 120.00)
        JsonNode booking1 = json(mockMvc.perform(as(customer, post("/api/v1/bookings/instant")
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD",
                                  "expectedPricingVersion": 1
                                }
                                """.formatted(serviceId, LAT, LNG, PIN_ALLOWED))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pricingVersion").value(1))
                .andReturn());

        UUID booking1Id = UUID.fromString(booking1.get("bookingId").asText());
        Booking persistedB1Before = bookingRepository.findById(booking1Id).orElseThrow();
        assertThat(persistedB1Before.getTotalAmount()).isEqualByComparingTo("590.00");
        assertThat(persistedB1Before.getWorkerPayoutSnapshot()).isEqualByComparingTo("380.00");
        assertThat(persistedB1Before.getPlatformCommissionSnapshot()).isEqualByComparingTo("120.00");

        // Admin atomically updates service price -> version bumps to 2, Redis invalidated post-commit, outbox published
        mockMvc.perform(as(admin, patch("/api/v1/admin/services/" + serviceId + "/pricing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "pricingType": "FIXED",
                                  "basePrice": 700.00,
                                  "gstPercentage": 18.00,
                                  "workerPayout": 520.00
                                }
                                """)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pricingVersion").value(2))
                .andExpect(jsonPath("$.platformCommission").value(180.00));

        // Verify Redis cache invalidated
        assertThat(redisTemplate.hasKey(ServiceCatalogSyncService.CACHE_DETAIL_PREFIX + serviceId)).isFalse();

        // Verify outbox recorded & published event + STOMP broadcast fired
        List<ServiceOutboxEvent> outboxEvents = outboxEventRepository.findAll().stream()
                .filter(e -> serviceUuid.equals(e.getServiceId()) && "SERVICE_PRICING_UPDATED".equals(e.getEventType()))
                .toList();
        assertThat(outboxEvents).isNotEmpty();
        assertThat(outboxEvents).allMatch(e -> e.getStatus() == OutboxStatus.PUBLISHED);
        verify(stomp, atLeastOnce()).convertAndSend(org.mockito.ArgumentMatchers.eq("/topic/services/updates"), org.mockito.ArgumentMatchers.any(Object.class));

        // CRITICAL: Verify Historical Booking #1 was NEVER altered by admin price update!
        Booking persistedB1After = bookingRepository.findById(booking1Id).orElseThrow();
        assertThat(persistedB1After.getTotalAmount()).isEqualByComparingTo("590.00");
        assertThat(persistedB1After.getTaxAmount()).isEqualByComparingTo("90.00");
        assertThat(persistedB1After.getWorkerPayoutSnapshot()).isEqualByComparingTo("380.00");
        assertThat(persistedB1After.getPlatformCommissionSnapshot()).isEqualByComparingTo("120.00");
        assertThat(persistedB1After.getPricingVersion()).isEqualTo(1);

        // Stale checkout (passing expectedPricingVersion=1 when DB is v2) -> HTTP 409 PRICING_VERSION_MISMATCH
        mockMvc.perform(as(customer, post("/api/v1/bookings/instant")
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD",
                                  "expectedPricingVersion": 1
                                }
                                """.formatted(serviceId, LAT, LNG, PIN_ALLOWED))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("PRICING_VERSION_MISMATCH"))
                .andExpect(jsonPath("$.currentPricingVersion").value(2));

        // Reconfirmed checkout at v2 -> 200 OK with backend price 700 + 18% GST = 826.00 (ignores any tampered frontend price)
        JsonNode booking2 = json(mockMvc.perform(as(customer, post("/api/v1/bookings/instant")
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD",
                                  "expectedPricingVersion": 2
                                }
                                """.formatted(serviceId, LAT, LNG, PIN_ALLOWED))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pricingVersion").value(2))
                .andReturn());
        assertThat(new BigDecimal(booking2.get("totalAmount").asText())).isEqualByComparingTo("826.00");

        // Outbox Retry simulation: persist a due PENDING event and verify pollAndRetryPendingEvents publishes it
        ServiceOutboxEvent retryEv = outboxEventRepository.save(ServiceOutboxEvent.builder()
                .serviceId(serviceUuid)
                .eventType("SERVICE_UPDATED")
                .pricingVersion(2)
                .payload("{\"eventType\":\"SERVICE_UPDATED\",\"serviceId\":\"" + serviceId + "\",\"pricingVersion\":2}")
                .status(OutboxStatus.PENDING)
                .attemptCount(1)
                .nextAttemptAt(Instant.now().minusSeconds(5))
                .build());

        serviceCatalogSyncService.pollAndRetryPendingEvents();
        ServiceOutboxEvent reloadedRetry = outboxEventRepository.findById(retryEv.getEventId()).orElseThrow();
        assertThat(reloadedRetry.getStatus()).isEqualTo(OutboxStatus.PUBLISHED);
    }

    @Test
    @DisplayName("Pincode Availability, Worker Request/Approval, Gender Preference Dispatch & Concurrent Slot Bookings")
    void pincode_workerApproval_genderPreference_dispatch_andConcurrency() throws Exception {
        ensurePincodes();
        User admin = newUser(UserRole.ADMIN, "OpsAdmin");
        User cust1 = newUser(UserRole.CUSTOMER, "SlotCust1");
        User cust2 = newUser(UserRole.CUSTOMER, "SlotCust2");

        User femaleWorkerUser = newUser(UserRole.WORKER, "FemaleTech");
        Worker femaleWorker = workerRepository.save(Worker.builder()
                .user(femaleWorkerUser)
                .kycStatus("APPROVED")
                .gender("FEMALE")
                .isOnline(true)
                .isVerified(true)
                .currentLat(LAT)
                .currentLng(LNG)
                .lastLocationUpdatedAt(Instant.now())
                .workingPincodes(PIN_ALLOWED)
                .build());
        workerPresenceService.refreshHeartbeat(femaleWorker.getWorkerId(), "ONLINE");

        User maleWorkerUser = newUser(UserRole.WORKER, "MaleTech");
        Worker maleWorker = workerRepository.save(Worker.builder()
                .user(maleWorkerUser)
                .kycStatus("APPROVED")
                .gender("MALE")
                .isOnline(true)
                .isVerified(true)
                .currentLat(LAT)
                .currentLng(LNG)
                .lastLocationUpdatedAt(Instant.now())
                .workingPincodes(PIN_ALLOWED)
                .build());
        workerPresenceService.refreshHeartbeat(maleWorker.getWorkerId(), "ONLINE");

        // Create service restricted to PIN_ALLOWED and FEMALE genderPreference
        JsonNode created = json(mockMvc.perform(as(admin, post("/api/v1/admin/services")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Home Salon Express",
                                  "imageUrl": "https://cdn.homeease.in/salon.jpg",
                                  "pricingType": "FIXED",
                                  "basePrice": 800.00,
                                  "gstPercentage": 18.00,
                                  "workerPayout": 620.00,
                                  "minDurationMinutes": 60,
                                  "genderPreference": "FEMALE",
                                  "includedTasks": ["Facial cleanup", "Hair spa"],
                                  "equipmentRequirements": "Steamer & sterile kit",
                                  "requireCompletionPhoto": true,
                                  "allPincodesEnabled": false,
                                  "availablePincodes": ["%s"],
                                  "status": "PUBLISHED",
                                  "isActive": true
                                }
                                """.formatted(PIN_ALLOWED))))
                .andExpect(status().isCreated())
                .andReturn());
        String serviceId = created.get("serviceId").asText();

        // Pincode filtering on customer listing
        mockMvc.perform(get("/api/v1/services").param("pincode", PIN_ALLOWED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.serviceId == '" + serviceId + "')]").isNotEmpty());
        mockMvc.perform(get("/api/v1/services").param("pincode", PIN_EXCLUDED))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.serviceId == '" + serviceId + "')]").isEmpty());

        // Booking in excluded pincode rejected (422)
        mockMvc.perform(as(cust1, post("/api/v1/bookings/instant")
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD"
                                }
                                """.formatted(serviceId, LAT, LNG, PIN_EXCLUDED))))
                .andExpect(status().isUnprocessableEntity());

        // Worker requests approval -> starts PENDING (must NOT receive bookings while PENDING)
        mockMvc.perform(as(femaleWorkerUser, post("/api/v1/workers/services/request-approval")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"serviceIds\":[\"" + serviceId + "\"], \"notes\":\"Certified aesthetician\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.services[?(@.serviceId == '" + serviceId + "')].approvalStatus").value("PENDING"));

        // Admin rejects Male worker -> cannot bypass via PUT /workers/services
        mockMvc.perform(as(admin, patch("/api/v1/admin/services/" + serviceId + "/workers/" + maleWorker.getWorkerId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalStatus\":\"REJECTED\",\"notes\":\"Gender preference test\"}")))
                .andExpect(status().isOk());

        // Even if maleWorker calls PUT /workers/services, he remains excluded
        mockMvc.perform(as(maleWorkerUser, put("/api/v1/workers/services")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"serviceIds\":[\"" + serviceId + "\"]}")))
                .andExpect(status().isOk());

        // Before female approval -> 0 workers eligible for scheduled booking -> 409 Conflict (never creates unassigned booking)
        LocalDate slotDate = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(3);
        if (slotDate.getDayOfWeek() == java.time.DayOfWeek.SUNDAY) {
            slotDate = slotDate.plusDays(1);
        }
        mockMvc.perform(as(cust1, post("/api/v1/bookings/scheduled")
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serviceId": "%s",
                                  "scheduledDate": "%s",
                                  "timeSlot": "14:00",
                                  "userLat": %s,
                                  "userLng": %s,
                                  "pincode": "%s",
                                  "paymentMethod": "COD"
                                }
                                """.formatted(serviceId, slotDate, LAT, LNG, PIN_ALLOWED))))
                .andExpect(status().isConflict());
        assertThat(bookingRepository.findAll().stream()
                .filter(b -> b.getService() != null && serviceId.equals(b.getService().getServiceId().toString()))
                .count()).isZero();

        // Admin approves Female worker!
        mockMvc.perform(as(admin, patch("/api/v1/admin/services/" + serviceId + "/workers/" + femaleWorker.getWorkerId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"approvalStatus\":\"APPROVED\",\"notes\":\"Verified\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approvalStatus").value("APPROVED"));

        // Female worker sees APPROVED service + workerPayout + tasks via GET /workers/services
        mockMvc.perform(as(femaleWorkerUser, get("/api/v1/workers/services")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.services[?(@.serviceId == '" + serviceId + "')].approvalStatus").value("APPROVED"))
                .andExpect(jsonPath("$.data.services[?(@.serviceId == '" + serviceId + "')].workerPayout").value(620.0));

        // Concurrent scheduled bookings for the EXACT same time slot -> only ONE can win femaleWorker; never double-booked!
        LocalDate rawConcurrentDate = LocalDate.now(ZoneId.of("Asia/Kolkata")).plusDays(4);
        LocalDate concurrentDate = rawConcurrentDate.getDayOfWeek() == java.time.DayOfWeek.SUNDAY
                ? rawConcurrentDate.plusDays(1) : rawConcurrentDate;
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<JsonNode> bookTask1 = () -> {
                ready.countDown();
                startGate.await(5, TimeUnit.SECONDS);
                MvcResult r = mockMvc.perform(as(cust1, post("/api/v1/bookings/scheduled")
                                .header("X-Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "serviceId": "%s",
                                          "scheduledDate": "%s",
                                          "timeSlot": "10:00",
                                          "userLat": %s,
                                          "userLng": %s,
                                          "pincode": "%s",
                                          "paymentMethod": "COD"
                                        }
                                        """.formatted(serviceId, concurrentDate, LAT, LNG, PIN_ALLOWED))))
                        .andReturn();
                return r.getResponse().getStatus() == 200 ? json(r) : null;
            };
            Callable<JsonNode> bookTask2 = () -> {
                ready.countDown();
                startGate.await(5, TimeUnit.SECONDS);
                MvcResult r = mockMvc.perform(as(cust2, post("/api/v1/bookings/scheduled")
                                .header("X-Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "serviceId": "%s",
                                          "scheduledDate": "%s",
                                          "timeSlot": "10:00",
                                          "userLat": %s,
                                          "userLng": %s,
                                          "pincode": "%s",
                                          "paymentMethod": "COD"
                                        }
                                        """.formatted(serviceId, concurrentDate, LAT, LNG, PIN_ALLOWED))))
                        .andReturn();
                return r.getResponse().getStatus() == 200 ? json(r) : null;
            };

            Future<JsonNode> f1 = pool.submit(bookTask1);
            Future<JsonNode> f2 = pool.submit(bookTask2);
            ready.await(5, TimeUnit.SECONDS);
            startGate.countDown();
            JsonNode r1 = f1.get(15, TimeUnit.SECONDS);
            JsonNode r2 = f2.get(15, TimeUnit.SECONDS);

            long assignedToFemale = java.util.Arrays.asList(r1, r2).stream()
                    .filter(r -> r != null && r.hasNonNull("workerId") && femaleWorker.getWorkerId().toString().equals(r.get("workerId").asText()))
                    .count();
            assertThat(assignedToFemale).as("Only 1 of 2 concurrent bookings for same slot can claim the sole eligible worker").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
