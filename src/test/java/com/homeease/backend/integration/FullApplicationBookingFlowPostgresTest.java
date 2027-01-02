package com.homeease.backend.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingDto.InstantBookingRequest;
import com.homeease.backend.dto.BookingDto.SubServiceRequestItem;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.ServiceablePincode;
import com.homeease.backend.model.entity.SubService;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.entity.WorkerServiceId;
import com.homeease.backend.model.entity.WorkerServiceLink;
import com.homeease.backend.model.enums.PaymentMode;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.ServiceRepository;
import com.homeease.backend.repository.ServiceablePincodeRepository;
import com.homeease.backend.repository.SubServiceRepository;
import com.homeease.backend.repository.UserRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.repository.WorkerServiceLinkRepository;
import com.homeease.backend.security.JwtService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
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

/**
 * The WHOLE application (every bean, controller, security filter, repository query and scheduled job of
 * {@code HomeEaseBackendApplication}) started against a real PostgreSQL, then one real customer and one real worker
 * driven through HTTP, end to end:
 *
 * <pre>
 * POST /bookings/instant -> committed booking -> dispatch -> worker matched -> offer committed -> alerts after commit
 *   -> GET /workers/me/requests -> accept -> customer sees ACCEPTED -> on-the-way -> live location -> arrive
 *   -> customer PIN -> verify PIN (service starts) -> complete
 * </pre>
 *
 * <p>Infrastructure, all throw-away and local (no credential of any kind is involved):
 * <ul>
 *   <li>PostgreSQL 14 from zonky embedded-postgres, schema built by the project's REAL Flyway migrations, with the
 *       production setting {@code ddl-auto=none} (every Spring Data query is still parsed at startup);</li>
 *   <li>Redis: an in-process server (jedis-mock);</li>
 *   <li>Kafka: {@code KAFKA_BOOTSTRAP_SERVERS} left BLANK, i.e. the "no broker provisioned" production situation.</li>
 * </ul>
 *
 * <p>The one thing it cannot be: PostGIS. Embedded PostgreSQL has no PostGIS, and only two migrations need it (V17 and
 * V24: the {@code workers.location} column, its GiST indexes and a sync trigger). Those PostGIS statements are removed
 * from a TEMPORARY COPY of the migrations; every other statement of every migration runs unchanged, and the repository
 * files are never touched. CI's {@code integration-postgis} job is what covers those statements.
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext
class FullApplicationBookingFlowPostgresTest {

    static final String PINCODE = "500081";
    static final double CUSTOMER_LAT = 17.4486, CUSTOMER_LNG = 78.3908;   // Madhapur
    static final double WORKER_LAT = 17.4435, WORKER_LNG = 78.3772;       // Hitec City, ~1.5 km away
    static final AtomicLong PHONES = new AtomicLong(8_000_000_000L);

    private static EmbeddedPostgres postgres;
    private static com.github.fppt.jedismock.RedisServer redis;
    private static Path migrations;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) throws Exception {
        postgres = EmbeddedPostgres.start();
        redis = com.github.fppt.jedismock.RedisServer.newRedisServer().start();
        migrations = migrationsWithoutPostgis();

        // Same driver parameters as production (application.yml: ...?sslmode=require&stringtype=unspecified&prepareThreshold=0).
        // stringtype=unspecified is REQUIRED by the real schema: entities such as Notification map their uuid columns as
        // varchar and several JSONB columns are String fields, which PostgreSQL only accepts when the driver sends strings
        // untyped. Without it every such insert fails here, which production never sees (see the guard test below).
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres") + "&stringtype=unspecified");
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.locations", () -> "filesystem:" + migrations.toAbsolutePath());
        // production setting (application.yml: ddl-auto none). Hibernate's strict "validate" mode is NOT usable on this
        // schema: it stops at the existing banners.banner_id mismatch (uuid column, mapping expects varchar(36)).
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.data.redis.url", () -> "redis://" + redis.getHost() + ":" + redis.getBindPort());
        registry.add("spring.kafka.bootstrap-servers", () -> "");            // blank: no Kafka broker provisioned
        registry.add("homeease.kafka.outbox.enabled", () -> "false");
        registry.add("homeease.auth.guest-booking-enabled", () -> "true");
        registry.add("homeease.dispatch.recovery.initial-delay-ms", () -> "3600000");
    }

    /** Copies the project's migrations to a temp directory, removing ONLY the PostGIS statements of V17 and V24. */
    private static Path migrationsWithoutPostgis() throws IOException {
        Path source = Path.of("src/main/resources/db/migration/postgresql");
        Path target = Files.createTempDirectory("flyway-no-postgis");
        try (var files = Files.list(source)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".sql"))::iterator) {
                String sql = Files.readString(f, StandardCharsets.UTF_8);
                String name = f.getFileName().toString();
                if (name.startsWith("V24__")) {
                    assertThat(sql).contains("CREATE EXTENSION IF NOT EXISTS postgis");
                    sql = "-- V24 is PostGIS-only (workers.location + GiST indexes): not applicable to the PostGIS-less test database\n";
                } else if (name.startsWith("V17__")) {
                    int from = sql.indexOf("CREATE EXTENSION IF NOT EXISTS postgis;");
                    String endMarker = "EXECUTE FUNCTION sync_worker_location();";
                    int to = sql.indexOf(endMarker);
                    assertThat(from).as("V17 PostGIS section start").isGreaterThanOrEqualTo(0);
                    assertThat(to).as("V17 PostGIS section end").isGreaterThan(from);
                    sql = sql.substring(0, from) + "-- (PostGIS section removed for the PostGIS-less test database)\n"
                            + sql.substring(to + endMarker.length());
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
    @Autowired ServiceablePincodeRepository pincodeRepository;
    @SpyBean SimpMessagingTemplate stomp;

    /** One customer, one worker who can do exactly this fixture's service, and the catalog entries they share. */
    record Fixture(User customer, User workerUser, Worker worker, ServiceEntity service, SubService subService) { }

    private Fixture fixture(String label) {
        if (!pincodeRepository.existsByPincodeAndIsActiveTrue(PINCODE)) {
            pincodeRepository.save(ServiceablePincode.builder().pincode(PINCODE).areaName("Madhapur").isActive(true).build());
        }
        ServiceEntity service = serviceRepository.save(ServiceEntity.builder()
                .name("Electrician " + label).imageUrl("https://example.invalid/e.png").isActive(true).build());
        SubService sub = subServiceRepository.save(SubService.builder().service(service).name("Fan repair " + label)
                .basePrice(new BigDecimal("199.00")).estimatedMins(30).imageUrl("https://example.invalid/f.png").isActive(true)
                .isDefault(true).build());
        service.setDefaultSubServiceId(sub.getSubServiceId());
        service = serviceRepository.save(service);
        User customer = userRepository.save(User.builder().fullName("Customer " + label)
                .phoneNumber("+91" + PHONES.incrementAndGet()).email("c." + PHONES.get() + "@it.invalid").role(UserRole.CUSTOMER).build());
        User workerUser = userRepository.save(User.builder().fullName("Worker " + label)
                .phoneNumber("+91" + PHONES.incrementAndGet()).email("w." + PHONES.get() + "@it.invalid").role(UserRole.WORKER).build());
        Worker worker = workerRepository.save(Worker.builder().user(workerUser).kycStatus("APPROVED").isOnline(true).isVerified(true)
                .currentLat(WORKER_LAT).currentLng(WORKER_LNG).lastLocationUpdatedAt(Instant.now()).workingPincodes(PINCODE).build());
        workerServiceLinkRepository.save(WorkerServiceLink.builder()
                .id(new WorkerServiceId(worker.getWorkerId(), sub.getSubServiceId())).worker(worker).subService(sub).build());
        return new Fixture(customer, workerUser, worker, service, sub);
    }

    // ---- HTTP helpers -----------------------------------------------------------------------------------------------

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(user);
    }

    private MockHttpServletRequestBuilder as(User user, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", bearer(user));
    }

    private JsonNode json(org.springframework.test.web.servlet.ResultActions result) throws Exception {
        String body = result.andReturn().getResponse().getContentAsString();
        return body.isBlank() ? objectMapper.nullNode() : objectMapper.readTree(body);
    }

    private JsonNode createInstantBooking(Fixture f, String idempotencyKey) throws Exception {
        InstantBookingRequest body = InstantBookingRequest.builder()
                .serviceId(f.service().getServiceId())
                .subServices(List.of(SubServiceRequestItem.builder().subServiceId(f.subService().getSubServiceId()).quantity(1).build()))
                .userLat(CUSTOMER_LAT).userLng(CUSTOMER_LNG).paymentMethod(PaymentMode.COD).pincode(PINCODE).build();
        MockHttpServletRequestBuilder request = as(f.customer(), post("/api/v1/bookings/instant"))
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        if (idempotencyKey != null) {
            request.header("X-Idempotency-Key", idempotencyKey);
        }
        return json(mockMvc.perform(request).andExpect(status().isOk()));
    }

    private List<UUID> requestsOf(User workerUser) throws Exception {
        JsonNode list = json(mockMvc.perform(as(workerUser, get("/api/v1/workers/me/requests"))).andExpect(status().isOk()));
        List<UUID> ids = new ArrayList<>();
        list.forEach(n -> ids.add(UUID.fromString(n.get("bookingId").asText())));
        return ids;
    }

    private String bookingStatus(UUID bookingId) {
        return jdbc.queryForObject("SELECT status FROM bookings WHERE booking_id = ?", String.class, bookingId);
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private List<String> stompDestinations() {
        return org.mockito.Mockito.mockingDetails(stomp).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("convertAndSend") && i.getArguments().length > 0
                        && i.getArguments()[0] instanceof String)
                .map(i -> (String) i.getArguments()[0])
                .toList();
    }

    // ---- the tests --------------------------------------------------------------------------------------------------

    @Test
    void livePaymentCreationAndLegacyCallbacksRemainUnavailable() throws Exception {
        Fixture f = fixture("payment-lock");
        String key = UUID.randomUUID().toString();
        InstantBookingRequest body = InstantBookingRequest.builder()
                .serviceId(f.service().getServiceId())
                .subServices(List.of(SubServiceRequestItem.builder()
                        .subServiceId(f.subService().getSubServiceId()).quantity(1).build()))
                .userLat(CUSTOMER_LAT).userLng(CUSTOMER_LNG)
                .paymentMethod(PaymentMode.UPI).pincode(PINCODE).build();
        mockMvc.perform(as(f.customer(), post("/api/v1/bookings/instant"))
                .header("X-Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))).andExpect(status().isServiceUnavailable());
        assertThat(count("SELECT count(*) FROM bookings WHERE idempotency_key = ?", key)).isZero();

        for (String path : List.of("/api/v1/payments/webhooks", "/api/payments/webhooks",
                "/api/v1/payments/webhook", "/api/payments/webhook")) {
            mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().is4xxClientError());
        }
        mockMvc.perform(as(f.workerUser(), post("/api/v1/workers/wallet/withdraw"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":250,\"idempotencyKey\":\"payment-lock-test\"}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    @DisplayName("The whole application starts on the schema built by the real Flyway migrations, and every migration succeeded")
    void applicationStarted_onTheRealMigrationChain() throws IOException {
        Path migrationDir = Path.of("src/main/resources/db/migration/postgresql");
        List<Integer> expectedVersions;
        try (var files = Files.list(migrationDir)) {
            expectedVersions = files
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.matches("^V[0-9]+__.*\\.sql$"))
                    .map(name -> Integer.parseInt(name.substring(1, name.indexOf("__"))))
                    .sorted()
                    .toList();
        }

        assertThat(expectedVersions)
                .as("discovered versioned PostgreSQL Flyway migrations")
                .isNotEmpty();
        int maxExpectedVersion = expectedVersions.get(expectedVersions.size() - 1);
        assertThat(maxExpectedVersion).as("latest migration version includes V28 and V29").isGreaterThanOrEqualTo(29);
        for (int i = 0; i < expectedVersions.size(); i++) {
            assertThat(expectedVersions.get(i))
                    .as("contiguous Flyway migration version sequence at index " + i)
                    .isEqualTo(i + 1);
        }

        assertThat(count("SELECT count(*) FROM flyway_schema_history WHERE success = false"))
                .as("failed migrations in flyway_schema_history")
                .isZero();
        assertThat(count("SELECT count(*) FROM flyway_schema_history WHERE version IS NOT NULL AND checksum IS NULL"))
                .as("versioned migrations missing Flyway checksum")
                .isZero();

        List<Integer> appliedVersions = jdbc.queryForList(
                "SELECT version::int FROM flyway_schema_history WHERE version ~ '^[0-9]+$' ORDER BY installed_rank ASC",
                Integer.class);
        assertThat(appliedVersions)
                .as("applied Flyway versions in installed_rank order match classpath migrations exactly")
                .containsExactlyElementsOf(expectedVersions);

        List<Integer> installedRanks = jdbc.queryForList(
                "SELECT installed_rank FROM flyway_schema_history WHERE version ~ '^[0-9]+$' ORDER BY installed_rank ASC",
                Integer.class);
        assertThat(installedRanks).isSorted().doesNotHaveDuplicates();

        assertThat(count("SELECT count(*) FROM information_schema.tables WHERE table_name = 'booking_location_history'"))
                .as("V27 created the durable tracking-history table").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM information_schema.tables WHERE table_name = 'catalog_migration_audit'"))
                .as("V28 created the catalog migration audit table").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM information_schema.tables WHERE table_name = 'worker_service_eligibility'"))
                .as("V29 created worker_service_eligibility").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM information_schema.tables WHERE table_name = 'service_available_pincodes'"))
                .as("V29 created service_available_pincodes").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM information_schema.tables WHERE table_name = 'service_outbox_events'"))
                .as("V29 created the service outbox events table").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM information_schema.columns WHERE table_name = 'services' AND column_name = 'default_sub_service_id'"))
                .as("V28 added services.default_sub_service_id").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM information_schema.columns WHERE table_name = 'bookings' AND column_name = 'worker_payout_snapshot'"))
                .as("V29 added bookings.worker_payout_snapshot").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM information_schema.columns WHERE table_name = 'bookings' AND column_name = 'platform_commission_snapshot'"))
                .as("V29 added bookings.platform_commission_snapshot").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM services WHERE default_sub_service_id IS NULL"))
                .as("every seeded service has a deterministic 1-to-1 default_sub_service_id after V28+V29")
                .isZero();
    }

    @Test
    @DisplayName("Production's datasource URL still carries stringtype=unspecified, which this test URL mirrors and the real schema depends on")
    void productionDatasourceUrl_keepsStringtypeUnspecified() throws IOException {
        String yaml = Files.readString(Path.of("src/main/resources/application.yml"), StandardCharsets.UTF_8);
        String urlLine = yaml.lines().filter(l -> l.trim().startsWith("url: jdbc:postgresql://")).findFirst().orElse("");
        assertThat(urlLine).as("spring.datasource.url line of application.yml").contains("stringtype=unspecified");
    }

    @Test
    @DisplayName("End to end over HTTP: booking -> dispatch -> worker request -> accept -> on the way -> live location -> arrive -> PIN -> start -> complete")
    void customerBooksAndTheWorkerCompletesTheJob() throws Exception {
        Fixture f = fixture("e2e");

        // 1. customer books: the response is the committed outcome of dispatch
        JsonNode created = createInstantBooking(f, null);
        UUID bookingId = UUID.fromString(created.get("bookingId").asText());
        assertThat(created.get("status").asText()).isEqualTo("SEARCHING");

        // 2. the offer is a committed row that joins to the committed booking and the real worker
        assertThat(bookingStatus(bookingId)).isEqualTo("SEARCHING");
        assertThat(count("SELECT count(*) FROM booking_assignment a JOIN bookings b ON b.booking_id = a.booking_id "
                + "JOIN workers w ON w.worker_id = a.worker_id WHERE a.booking_id = ? AND a.worker_id = ? AND a.status = 'PENDING'",
                bookingId, f.worker().getWorkerId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM dispatch_audit_logs WHERE booking_id = ?", bookingId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM booking_event_outbox WHERE aggregate_id = ? AND event_type = 'BOOKING_CREATED' AND status = 'PENDING'",
                bookingId)).as("outbox row written with the booking, relay disabled").isEqualTo(1);

        // 3. the worker was alerted (after the commit above) and GET /workers/me/requests returns the booking
        assertThat(stompDestinations()).contains("/topic/worker/" + f.worker().getWorkerId() + "/requests");
        assertThat(requestsOf(f.workerUser())).containsExactly(bookingId);
        assertThat(count("SELECT count(*) FROM notification_delivery WHERE booking_id = ? AND worker_id = ?", bookingId, f.worker().getWorkerId()))
                .as("delivery bookkeeping persisted").isEqualTo(2);

        // 4. worker accepts: the customer sees it, the worker's request list is empty again, the PIN is NOT shown to the worker
        JsonNode accepted = json(mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/accept"))).andExpect(status().isOk()));
        assertThat(accepted.get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(accepted.path("pinCode").isNull() || accepted.path("pinCode").isMissingNode()).isTrue();
        JsonNode seenByCustomer = json(mockMvc.perform(as(f.customer(), get("/api/v1/bookings/" + bookingId + "/status"))).andExpect(status().isOk()));
        assertThat(seenByCustomer.get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(seenByCustomer.get("workerAssigned").asBoolean()).isTrue();
        assertThat(requestsOf(f.workerUser())).isEmpty();
        assertThat(stompDestinations()).contains("/topic/booking/" + bookingId);

        // 5. on the way, then live location reaches the customer
        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/on-the-way"))).andExpect(status().isOk());
        assertThat(bookingStatus(bookingId)).isEqualTo("ON_THE_WAY");
        long enRouteTs = System.currentTimeMillis() - 90_000;
        mockMvc.perform(as(f.workerUser(), post("/api/v1/tracking/partner/location")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"bookingId\":\"" + bookingId + "\",\"lat\":17.4460,\"lng\":78.3840,\"speed\":12.0,\"bearing\":90.0,"
                        + "\"accuracy\":6.0,\"timestamp\":" + enRouteTs + "}"))
                .andExpect(status().isOk());
        // a fix without a device timestamp cannot be ordered or checked for replay: rejected, not stamped "now"
        mockMvc.perform(as(f.workerUser(), post("/api/v1/tracking/partner/location")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"bookingId\":\"" + bookingId + "\",\"lat\":17.4461,\"lng\":78.3841}"))
                .andExpect(status().isUnprocessableEntity());
        JsonNode latest = json(mockMvc.perform(as(f.customer(), get("/api/v1/tracking/latest/" + bookingId))).andExpect(status().isOk()));
        assertThat(latest.toString()).as("customer sees the worker's last reported position").contains("17.446").contains("78.384");

        // 6. arrival: refused while the partner is ~750 m away (no PIN is issued), accepted at the door
        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/arrive")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NOT_AT_DESTINATION"));
        assertThat(bookingStatus(bookingId)).isEqualTo("ON_THE_WAY");
        assertThat(count("SELECT count(*) FROM booking_otp WHERE booking_id = ?", bookingId)).as("no PIN issued from afar").isZero();
        mockMvc.perform(as(f.workerUser(), post("/api/v1/tracking/partner/location")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"bookingId\":\"" + bookingId + "\",\"lat\":17.4487,\"lng\":78.3907,\"speed\":0.0,"
                        + "\"accuracy\":5.0,\"timestamp\":" + (System.currentTimeMillis() - 2_000) + "}"))
                .andExpect(status().isOk());
        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/arrive"))).andExpect(status().isOk());
        assertThat(bookingStatus(bookingId)).isEqualTo("ARRIVED");
        String pin = json(mockMvc.perform(as(f.customer(), get("/api/v1/bookings/" + bookingId + "/service-pin"))).andExpect(status().isOk()))
                .get("pinCode").asText();
        assertThat(pin).matches("\\d{4}");
        JsonNode started = json(mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/verify-pin"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"pin\":\"" + pin + "\"}")).andExpect(status().isOk()));
        assertThat(started.get("bookingStatus").asText()).isEqualTo("IN_PROGRESS");
        assertThat(bookingStatus(bookingId)).isEqualTo("IN_PROGRESS");

        // 7. completion
        JsonNode completed = json(mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/complete"))).andExpect(status().isOk()));
        assertThat(completed.get("bookingStatus").asText()).isEqualTo("COMPLETED");
        assertThat(bookingStatus(bookingId)).isEqualTo("COMPLETED");
        assertThat(count("SELECT count(*) FROM booking_assignment WHERE booking_id = ? AND status = 'ACCEPTED'", bookingId)).isEqualTo(1);

        // the domain events of the whole journey are in the outbox (relay stays off until a broker exists)
        assertThat(count("SELECT count(*) FROM booking_event_outbox WHERE aggregate_id = ?", bookingId)).isGreaterThanOrEqualTo(4);
        assertThat(count("SELECT count(*) FROM booking_event_outbox WHERE aggregate_id = ? AND status <> 'PENDING'", bookingId)).isZero();

        // 8. worker earnings, wallet, withdrawal, preferences & support ticket over real HTTP on PostgreSQL
        JsonNode earnings = json(mockMvc.perform(as(f.workerUser(), get("/api/v1/workers/earnings"))).andExpect(status().isOk())).path("data");
        assertThat(earnings.get("completedBookingsCount").asInt()).isEqualTo(1);
        assertThat(earnings.get("netPayout").asDouble()).isGreaterThan(0.0);
        assertThat(earnings.get("todayNetPayout").asDouble()).isGreaterThan(0.0);
        assertThat(earnings.get("dailyBreakdown").size()).isEqualTo(7);

        JsonNode walletBefore = json(mockMvc.perform(as(f.workerUser(), get("/api/v1/workers/wallet"))).andExpect(status().isOk())).path("data");
        double avail = walletBefore.get("availableBalance").asDouble();
        assertThat(avail).isGreaterThan(0.0);

        mockMvc.perform(as(f.workerUser(), org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/workers/bank-details"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"bankAccountNo\":\"998877665544\",\"bankIfsc\":\"HDFC0001234\"}"))
                .andExpect(status().isOk());

        String withdrawalKey = "e2e-withdraw-" + bookingId;
        mockMvc.perform(as(f.workerUser(), post("/api/v1/workers/wallet/withdraw"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":100,\"idempotencyKey\":\"" + withdrawalKey + "\"}"))
                .andExpect(status().isServiceUnavailable());
        assertThat(count("SELECT count(*) FROM worker_payout_batches WHERE idempotency_key = ?", withdrawalKey)).isZero();

        JsonNode walletAfter = json(mockMvc.perform(as(f.workerUser(), get("/api/v1/workers/wallet"))).andExpect(status().isOk())).path("data");
        assertThat(walletAfter.get("availableBalance").asDouble()).isEqualTo(avail);
        assertThat(walletAfter.get("payoutsEnabled").asBoolean()).isFalse();

        JsonNode txs = json(mockMvc.perform(as(f.workerUser(), get("/api/v1/workers/wallet/transactions"))).andExpect(status().isOk())).path("data");
        assertThat(txs.size()).isGreaterThanOrEqualTo(1);

        mockMvc.perform(as(f.workerUser(), org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/workers/preferences"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"preferredLanguage\":\"te\",\"soundAlertsEnabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.preferredLanguage").value("te"));

        mockMvc.perform(as(f.workerUser(), post("/api/v1/workers/support/tickets"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"category\":\"PAYOUT\",\"subject\":\"Payout query\",\"message\":\"Checking E2E batch\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("OPEN"));
    }


    // ---- guest booking: no sign-in, no SMS ---------------------------------------------------------------------------

    private record Guest(String token, UUID userId) { }

    private Guest newGuest() throws Exception {
        JsonNode body = json(mockMvc.perform(post("/api/v1/auth/guest-session")).andExpect(status().isOk()));
        assertThat(body.get("phoneNumber").asText()).startsWith("g:");
        return new Guest(body.get("token").asText(), UUID.fromString(body.get("userId").asText()));
    }

    private static MockHttpServletRequestBuilder as(Guest guest, MockHttpServletRequestBuilder request) {
        return request.header("Authorization", "Bearer " + guest.token());
    }

    /** The body the customer app sends from the checkout screen for a guest. */
    private String guestBookingBody(Fixture f, String contactPhone) throws Exception {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("serviceId", f.service().getServiceId());
        body.put("userLat", CUSTOMER_LAT);
        body.put("userLng", CUSTOMER_LNG);
        body.put("paymentMethod", "COD");
        body.put("scheduledAt", Instant.now().toString());
        body.put("pincode", PINCODE);
        body.put("subServices", List.of(java.util.Map.of("subServiceId", f.subService().getSubServiceId(), "quantity", 1)));
        body.put("bookingType", "INSTANT");
        body.put("isForFriend", false);
        body.put("recipientName", "Asha Guest");
        body.put("recipientPhone", contactPhone);
        body.put("recipientAddress", "Flat 4, Madhapur");
        return objectMapper.writeValueAsString(body);
    }

    private org.springframework.test.web.servlet.ResultActions guestBooks(Guest guest, String body, String key)
            throws Exception {
        return mockMvc.perform(as(guest, post("/api/v1/bookings")).header("X-Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private org.springframework.test.web.servlet.ResultActions bookAnonymously(String body, String key)
            throws Exception {
        return mockMvc.perform(post("/api/v1/guest/bookings").header("X-Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    @DisplayName("Anonymous booking: required details, cash only, a random request key, and a limit per mobile number")
    void anonymousBookingIsValidatedAndRateLimited() throws Exception {
        Fixture f = fixture("anon-limit");
        String good = guestBookingBody(f, "9876533333");
        String key = UUID.randomUUID().toString();
        bookAnonymously(good, "not-random").andExpect(status().isBadRequest());
        bookAnonymously(good.replace("9876533333", "12345"), key).andExpect(status().isBadRequest());
        bookAnonymously(good.replace("Asha Guest", " "), key).andExpect(status().isBadRequest());
        bookAnonymously(good.replace("Flat 4, Madhapur", " "), key).andExpect(status().isBadRequest());
        bookAnonymously(good.replace("\"COD\"", "\"UPI\""), key).andExpect(status().isBadRequest());
        for (int i = 0; i < 5; i++) {
            bookAnonymously(good, UUID.randomUUID().toString()).andExpect(status().isOk());
        }
        bookAnonymously(good, UUID.randomUUID().toString()).andExpect(status().isTooManyRequests());
        assertThat(count("SELECT count(*) FROM bookings WHERE recipient_phone = ?", "9876533333")).isEqualTo(5);
    }

    @Test
    @DisplayName("Guest: browse, book, partner accepts and travels, live location, PIN, complete - with no sign-in")
    void guestBooksAndTheJobReachesCompleted() throws Exception {
        Fixture f = fixture("guest-e2e");

        // browsing and slot selection need no sign-in at all
        mockMvc.perform(get("/api/v1/services")).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/serviceability/check").param("pincode", PINCODE)).andExpect(status().isOk());
        java.time.LocalDate nextWorkday = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).plusDays(1);
        if (nextWorkday.getDayOfWeek() == java.time.DayOfWeek.SUNDAY) {
            nextWorkday = nextWorkday.plusDays(1);
        }
        String tomorrow = nextWorkday.toString();
        mockMvc.perform(get("/api/v1/slots").param("serviceId", f.service().getServiceId().toString())
                .param("pincode", PINCODE).param("date", tomorrow)).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/slot-holds").contentType(MediaType.APPLICATION_JSON)
                .content("{\"serviceId\":\"" + f.service().getServiceId() + "\",\"date\":\"" + tomorrow
                        + "\",\"slotTime\":\"10:00 - 11:00\",\"pincode\":\"" + PINCODE + "\"}"))
                .andExpect(status().isCreated());

        // booking is anonymous and answers with a credential for that booking
        String key = UUID.randomUUID().toString();
        JsonNode answer = json(bookAnonymously(guestBookingBody(f, "9876501234"), key).andExpect(status().isOk()));
        JsonNode created = answer.get("booking");
        UUID bookingId = UUID.fromString(created.get("bookingId").asText());
        UUID guestUserId = UUID.fromString(created.get("userId").asText());
        Guest guest = new Guest(answer.get("accessToken").asText(), guestUserId);
        assertThat(jwtService.validateAndExtractClaims(guest.token()).get("bookingScope")).isEqualTo(bookingId.toString());
        assertThat(created.get("status").asText()).isEqualTo("SEARCHING");
        assertThat(created.get("userName").asText()).isEqualTo("Asha Guest");
        assertThat(created.get("userPhone").asText()).isEqualTo("9876501234");

        // double tap or lost response: same key and number give the same booking; the key alone gives nothing
        assertThat(json(bookAnonymously(guestBookingBody(f, "9876501234"), key).andExpect(status().isOk()))
                .path("booking").path("bookingId").asText()).isEqualTo(bookingId.toString());
        bookAnonymously(guestBookingBody(f, "9876509876"), key).andExpect(status().isForbidden());
        assertThat(count("SELECT count(*) FROM bookings WHERE idempotency_key = ?", key)).isEqualTo(1);

        // the credential opens this booking only
        Fixture elsewhere = fixture("guest-other");
        UUID otherBooking = UUID.fromString(json(bookAnonymously(guestBookingBody(elsewhere, "9876502222"),
                UUID.randomUUID().toString()).andExpect(status().isOk())).path("booking").path("bookingId").asText());
        for (String path : List.of("/api/v1/bookings/" + otherBooking, "/api/v1/bookings/" + otherBooking + "/status",
                "/api/v1/tracking/" + otherBooking, "/api/v1/tracking/latest/" + otherBooking,
                "/api/v1/bookings/my-bookings", "/api/v1/user/addresses", "/api/v1/workers/me/requests")) {
            mockMvc.perform(as(guest, get(path))).andExpect(status().isForbidden());
        }
        mockMvc.perform(as(guest, post("/api/v1/bookings/" + otherBooking + "/cancel"))
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        guestBooks(guest, guestBookingBody(f, "9876501234"), UUID.randomUUID().toString()).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/bookings/" + bookingId)).andExpect(status().is4xxClientError());

        // the partner is offered the job with the guest's real contact, may read it before answering, and accepts
        JsonNode offers = json(mockMvc.perform(as(f.workerUser(), get("/api/v1/workers/me/requests"))).andExpect(status().isOk()));
        assertThat(offers.toString()).contains(bookingId.toString()).contains("Asha Guest").contains("9876501234");
        mockMvc.perform(as(f.workerUser(), get("/api/v1/bookings/" + bookingId))).andExpect(status().isOk());
        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/accept"))).andExpect(status().isOk());
        assertThat(json(mockMvc.perform(as(guest, get("/api/v1/bookings/" + bookingId + "/status")))
                .andExpect(status().isOk())).get("status").asText()).isEqualTo("ACCEPTED");

        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/on-the-way"))).andExpect(status().isOk());
        mockMvc.perform(as(f.workerUser(), post("/api/v1/tracking/partner/location")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"bookingId\":\"" + bookingId + "\",\"lat\":17.4487,\"lng\":78.3907,\"speed\":0.0,"
                        + "\"accuracy\":5.0,\"timestamp\":" + (System.currentTimeMillis() - 2_000) + "}"))
                .andExpect(status().isOk());
        assertThat(json(mockMvc.perform(as(guest, get("/api/v1/tracking/latest/" + bookingId)))
                .andExpect(status().isOk())).toString()).contains("17.448");
        mockMvc.perform(as(guest, get("/api/v1/tracking/" + bookingId))).andExpect(status().isOk());

        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/arrive"))).andExpect(status().isOk());
        String pin = json(mockMvc.perform(as(guest, get("/api/v1/bookings/" + bookingId + "/service-pin")))
                .andExpect(status().isOk())).get("pinCode").asText();
        assertThat(pin).matches("\\d{4}");
        // the PIN stays mandatory: no completion before it, and a wrong one is refused
        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/complete")))
                .andExpect(status().is4xxClientError());
        String wrong = pin.equals("0000") ? "1111" : "0000";
        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/verify-pin"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"pin\":\"" + wrong + "\"}"))
                .andExpect(status().is4xxClientError());
        assertThat(bookingStatus(bookingId)).isEqualTo("ARRIVED");
        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/verify-pin"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"pin\":\"" + pin + "\"}")).andExpect(status().isOk());
        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/complete"))).andExpect(status().isOk());
        assertThat(json(mockMvc.perform(as(guest, get("/api/v1/bookings/" + bookingId + "/status")))
                .andExpect(status().isOk())).get("status").asText()).isEqualTo("COMPLETED");
        mockMvc.perform(as(guest, post("/api/v1/bookings/" + bookingId + "/rating"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":5}")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("Guest: no access to another booking, no partner or admin operations, no replay of another key")
    void guestIsConfinedToTheirOwnBookings() throws Exception {
        Fixture f = fixture("guest-iso");
        Guest owner = newGuest();
        Guest other = newGuest();
        String key = UUID.randomUUID().toString();
        UUID bookingId = UUID.fromString(json(guestBooks(owner, guestBookingBody(f, "9876505678"), key)
                .andExpect(status().isOk())).get("bookingId").asText());

        for (String path : List.of("", "/status", "/events", "/session", "/service-pin", "/pin")) {
            int code = mockMvc.perform(as(other, get("/api/v1/bookings/" + bookingId + path))).andReturn().getResponse().getStatus();
            assertThat(code).as("other guest GET " + path).isEqualTo(403);
        }
        for (String path : List.of("/api/v1/tracking/" + bookingId, "/api/v1/tracking/latest/" + bookingId,
                "/api/v1/tracking/session/" + bookingId, "/api/tracking/" + bookingId + "/location",
                "/api/v1/tracking/" + bookingId + "/history", "/api/v1/tracking/" + bookingId + "/route")) {
            int code = mockMvc.perform(as(other, get(path))).andReturn().getResponse().getStatus();
            assertThat(code).as("other guest GET " + path).isEqualTo(403);
        }
        mockMvc.perform(as(other, post("/api/v1/bookings/" + bookingId + "/cancel"))
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        mockMvc.perform(as(other, post("/api/v1/bookings/" + bookingId + "/retry-matching"))).andExpect(status().isForbidden());
        mockMvc.perform(as(other, post("/api/v1/bookings/" + bookingId + "/rating"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":1}")).andExpect(status().isForbidden());
        // another guest replaying the key must not receive the booking
        guestBooks(other, guestBookingBody(f, "9876509999"), key).andExpect(status().isForbidden());

        // partner and admin operations stay closed to guests and to anonymous callers
        mockMvc.perform(as(owner, post("/api/v1/bookings/" + bookingId + "/accept"))).andExpect(status().isForbidden());
        mockMvc.perform(as(owner, post("/api/v1/bookings/" + bookingId + "/arrive"))).andExpect(status().isForbidden());
        mockMvc.perform(as(owner, post("/api/v1/bookings/" + bookingId + "/complete"))).andExpect(status().isForbidden());
        mockMvc.perform(as(owner, get("/api/v1/workers/me/requests"))).andExpect(status().isForbidden());
        mockMvc.perform(as(owner, get("/api/v1/admin/bookings"))).andExpect(status().isForbidden());
        mockMvc.perform(as(owner, post("/api/v1/tracking/partner/location")).contentType(MediaType.APPLICATION_JSON)
                .content("{}")).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/bookings/" + bookingId)).andExpect(status().is4xxClientError());

        // a signed-in customer is not let in either, and cannot claim admin through a header
        mockMvc.perform(as(f.customer(), get("/api/v1/bookings/" + bookingId + "/events"))).andExpect(status().isForbidden());
        int history = mockMvc.perform(as(f.customer(), get("/api/v1/bookings/" + bookingId + "/history"))
                .header("X-User-Role", "ADMIN")).andReturn().getResponse().getStatus();
        assertThat(history).isEqualTo(403);

        // the owner can cancel their own booking
        mockMvc.perform(as(owner, post("/api/v1/bookings/" + bookingId + "/cancel"))
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isOk());
        assertThat(bookingStatus(bookingId)).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("Guest: contact details and cash payment are required, and bookings are rate limited")
    void guestBookingIsValidatedAndRateLimited() throws Exception {
        Fixture f = fixture("guest-limit");
        Guest guest = newGuest();
        String good = guestBookingBody(f, "9876511111");
        guestBooks(guest, good.replace("9876511111", "12345"), UUID.randomUUID().toString()).andExpect(status().isBadRequest());
        guestBooks(guest, good.replace("Asha Guest", " "), UUID.randomUUID().toString()).andExpect(status().isBadRequest());
        guestBooks(guest, good.replace("\"COD\"", "\"UPI\""), UUID.randomUUID().toString()).andExpect(status().isBadRequest());
        assertThat(count("SELECT count(*) FROM bookings WHERE user_id = ?", guest.userId())).isZero();

        for (int i = 0; i < 5; i++) {
            guestBooks(guest, good, UUID.randomUUID().toString()).andExpect(status().isOk());
        }
        guestBooks(guest, good, UUID.randomUUID().toString()).andExpect(status().isTooManyRequests());
        // a fresh session does not reset the limit for the same contact number
        guestBooks(newGuest(), good, UUID.randomUUID().toString()).andExpect(status().isTooManyRequests());
    }

    @Test
    @DisplayName("Scheduled: two guests asking for the same slot at once never share a partner")
    void concurrentScheduledBookingsDoNotDoubleBookThePartner() throws Exception {
        Fixture f = fixture("guest-slot");
        java.time.LocalDate rawDay = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).plusDays(2);
        java.time.LocalDate day = rawDay.getDayOfWeek() == java.time.DayOfWeek.SUNDAY ? rawDay.plusDays(1) : rawDay;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            List<java.util.concurrent.Callable<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                Guest guest = newGuest();
                // overlapping windows in different hours: the per-hour Redis lock does not serialise these
                String slot = i == 0 ? "10:45" : "11:00";
                String body = guestBookingBody(f, "987652000" + i)
                        .replace("\"bookingType\":\"INSTANT\"", "\"bookingType\":\"SCHEDULED\",\"scheduledDate\":\""
                                + day + "\",\"timeSlot\":\"" + slot + "\"");
                calls.add(() -> guestBooks(guest, body, UUID.randomUUID().toString()).andReturn().getResponse().getStatus());
            }
            List<Integer> statuses = new ArrayList<>();
            for (java.util.concurrent.Future<Integer> result : pool.invokeAll(calls)) {
                statuses.add(result.get());
            }
            assertThat(statuses)
                    .as("exactly one overlapping scheduled booking succeeds and the other is rejected with 409 Conflict")
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM bookings WHERE worker_id = ? AND booking_type = 'SCHEDULED'",
                f.worker().getWorkerId())).as("only one booking gets the partner").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM bookings WHERE service_id = ? AND booking_type = 'SCHEDULED'",
                f.service().getServiceId())).as("no unassigned REQUESTED scheduled booking is created").isEqualTo(1);
    }

    @Test
    @DisplayName("The same X-Idempotency-Key books once")
    void repeatedRequestWithTheSameIdempotencyKey_isServedOnce() throws Exception {
        Fixture f = fixture("idem");
        String key = UUID.randomUUID().toString();

        UUID first = UUID.fromString(createInstantBooking(f, key).get("bookingId").asText());
        UUID second = UUID.fromString(createInstantBooking(f, key).get("bookingId").asText());

        assertThat(second).isEqualTo(first);
        assertThat(count("SELECT count(*) FROM bookings WHERE user_id = ?", f.customer().getUserId())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM booking_assignment WHERE booking_id = ?", first)).isEqualTo(1);
    }

    @Test
    @DisplayName("A cancelled booking disappears from the worker's requests and can no longer be accepted")
    void cancelledBooking_isGoneFromTheWorkersRequests() throws Exception {
        Fixture f = fixture("cancel");
        UUID bookingId = UUID.fromString(createInstantBooking(f, null).get("bookingId").asText());
        assertThat(requestsOf(f.workerUser())).containsExactly(bookingId);

        mockMvc.perform(as(f.customer(), post("/api/v1/bookings/" + bookingId + "/cancel")).contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"changed my mind\"}")).andExpect(status().isOk());

        assertThat(bookingStatus(bookingId)).isEqualTo("CANCELLED");
        assertThat(requestsOf(f.workerUser())).isEmpty();
        int accept = mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/accept"))).andReturn().getResponse().getStatus();
        assertThat(accept).as("accepting a cancelled booking is refused (HTTP " + accept + ")").isBetween(400, 499);
        assertThat(bookingStatus(bookingId)).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("Scheduled E2E: V36 per-date worker slots -> customer slots -> immediate assign -> worker accept -> mandatory-reason cancel")
    void scheduledPerDateAvailabilityAcceptAndWorkerCancelFlow() throws Exception {
        Fixture f = fixture("sched-v36");
        java.time.LocalDate rawDay = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).plusDays(3);
        java.time.LocalDate day = rawDay.getDayOfWeek() == java.time.DayOfWeek.SUNDAY ? rawDay.plusDays(1) : rawDay;

        // 1. Worker saves exact per-date slot availability (ONLY 10:00 - 12:00) via V36 endpoint
        mockMvc.perform(as(f.workerUser(), put("/api/v1/workers/availability/dates/" + day))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"date\":\"" + day + "\",\"timezone\":\"Asia/Kolkata\",\"slots\":[{\"startTime\":\"10:00\",\"endTime\":\"12:00\"}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.date").value(day.toString()))
                .andExpect(jsonPath("$.data.isExplicitlyCleared").value(false))
                .andExpect(jsonPath("$.data.slots[0].startTime").value("10:00"));

        mockMvc.perform(as(f.workerUser(), get("/api/v1/workers/availability/dates"))
                        .param("startDate", day.toString())
                        .param("endDate", day.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].date").value(day.toString()));

        // 2. Customer fetches available time slots -> 10:00 is available, 15:00 is NOT
        JsonNode slotsJson = json(mockMvc.perform(get("/api/v1/bookings/available-slots")
                        .param("date", day.toString())
                        .param("serviceId", f.service().getServiceId().toString()))
                .andExpect(status().isOk()));
        JsonNode slotRows = slotsJson.has("data") ? slotsJson.get("data") : slotsJson;
        boolean has10Open = false;
        boolean has15Open = false;
        for (JsonNode row : slotRows) {
            String start = row.path("startTime").asText("");
            boolean avail = row.path("available").asBoolean(false);
            if ("10:00".equals(start) && avail) has10Open = true;
            if ("15:00".equals(start) && avail) has15Open = true;
        }
        assertThat(has10Open).as("10:00 slot inside worker per-date window must be available").isTrue();
        assertThat(has15Open).as("15:00 slot outside worker per-date window must not be available").isFalse();

        // 3. Booking outside worker's per-date window is rejected with 409 Conflict
        String outsideBody = """
                {
                  "serviceId": "%s",
                  "scheduledDate": "%s",
                  "timeSlot": "15:00",
                  "userLat": %s,
                  "userLng": %s,
                  "pincode": "%s",
                  "paymentMethod": "COD"
                }
                """.formatted(f.service().getServiceId(), day, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE);
        mockMvc.perform(as(f.customer(), post("/api/v1/bookings/scheduled"))
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(outsideBody))
                .andExpect(status().isConflict());

        // 4. Booking inside worker's per-date window succeeds immediately, assigns worker, disables live tracking
        String insideBody = """
                {
                  "serviceId": "%s",
                  "scheduledDate": "%s",
                  "timeSlot": "10:00",
                  "userLat": %s,
                  "userLng": %s,
                  "pincode": "%s",
                  "paymentMethod": "COD"
                }
                """.formatted(f.service().getServiceId(), day, CUSTOMER_LAT, CUSTOMER_LNG, PINCODE);
        JsonNode booked = json(mockMvc.perform(as(f.customer(), post("/api/v1/bookings/scheduled"))
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(insideBody))
                .andExpect(status().isOk()));
        UUID bookingId = UUID.fromString(booked.get("bookingId").asText());
        assertThat(booked.get("bookingType").asText()).isEqualTo("SCHEDULED");
        assertThat(booked.get("status").asText()).isEqualTo("CONFIRMED");
        assertThat(booked.get("workerId").asText()).isEqualTo(f.worker().getWorkerId().toString());

        mockMvc.perform(as(f.customer(), get("/api/v1/bookings/" + bookingId + "/status")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bookingType").value("SCHEDULED"))
                .andExpect(jsonPath("$.trackingActive").value(false))
                .andExpect(jsonPath("$.trackingDisabledReason").value("SCHEDULED_BOOKING"));

        // 5. Assigned worker explicitly accepts scheduled booking (CONFIRMED -> ACCEPTED, idempotent on retry)
        JsonNode accepted = json(mockMvc.perform(as(f.workerUser(), post("/api/v1/workers/bookings/" + bookingId + "/accept")))
                .andExpect(status().isOk()));
        assertThat(accepted.get("status").asText()).isEqualTo("ACCEPTED");
        JsonNode acceptedAgain = json(mockMvc.perform(as(f.workerUser(), post("/api/v1/workers/bookings/" + bookingId + "/accept")))
                .andExpect(status().isOk()));
        assertThat(acceptedAgain.get("status").asText()).isEqualTo("ACCEPTED");

        // 6. Worker cancel with blank reason is rejected (400), valid reason cancels cleanly when no other worker exists
        mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/cancel"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());

        JsonNode cancelled = json(mockMvc.perform(as(f.workerUser(), post("/api/v1/bookings/" + bookingId + "/cancel"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Vehicle breakdown\"}"))
                .andExpect(status().isOk()));
        assertThat(cancelled.get("status").asText()).isEqualTo("CANCELLED");

        // 7. Unauthorized third-party cancel on an already-cancelled booking is refused (403)
        Fixture stranger = fixture("sched-stranger");
        mockMvc.perform(as(stranger.customer(), post("/api/v1/bookings/" + bookingId + "/cancel"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"spoof\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Security: no token, a forged token, or a non-admin on an admin route are all refused")
    void securityRules() throws Exception {
        Fixture f = fixture("sec");
        mockMvc.perform(get("/api/v1/workers/me/requests")).andExpect(status().is4xxClientError());
        int forged = mockMvc.perform(get("/api/v1/workers/me/requests").header("Authorization", "Bearer not.a.token"))
                .andReturn().getResponse().getStatus();
        assertThat(forged).isIn(401, 403);
        mockMvc.perform(as(f.customer(), get("/api/v1/admin/bookings"))).andExpect(status().isForbidden());
        mockMvc.perform(as(f.workerUser(), get("/api/v1/admin/bookings"))).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/bookings/instant").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().is4xxClientError());
    }
}
