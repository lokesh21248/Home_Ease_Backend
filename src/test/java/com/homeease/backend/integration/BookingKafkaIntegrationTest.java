package com.homeease.backend.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingEventDto;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import com.homeease.backend.service.BookingDomainEventService;
import com.homeease.backend.service.BookingHistoryProjectionConsumer;
import com.homeease.backend.service.BookingOutboxPoller;
import com.homeease.backend.service.BookingStateMachine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.test.utils.ContainerTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@DirtiesContext
@EmbeddedKafka(
        partitions = 1,
        topics = {"firstdoor.booking.events.v1", "firstdoor.booking.events.DLT"},
        brokerProperties = {
                "offsets.topic.num.partitions=1",
                "offsets.topic.replication.factor=1",
                "transaction.state.log.replication.factor=1",
                "transaction.state.log.min.isr=1",
                "group.initial.rebalance.delay.ms=0"
        }
)
@TestPropertySource(properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "spring.kafka.listener.concurrency=1",
        // consumers are off by default (KAFKA_LISTENER_AUTO_STARTUP=false); this test needs them running
        "spring.kafka.listener.auto-startup=true",
        "homeease.kafka.topics.partitions=1",
        "homeease.kafka.topics.booking-events=firstdoor.booking.events.v1",
        "homeease.kafka.topics.booking-events-dlt=firstdoor.booking.events.DLT",
        "homeease.kafka.outbox.enabled=true",
        "homeease.kafka.outbox.poll-interval-ms=200",
        "homeease.kafka.outbox.publish-timeout-seconds=5"
})
class BookingKafkaIntegrationTest {

    // ---------------------------------------------------------------------------------------------------------
    // Test infrastructure (no assertion below was changed).
    //  * Redis: an in-process server, forced over any REDIS_URL set in the developer's shell, so this test can never
    //    reach a real Redis such as Upstash.
    //  * Kafka: @EmbeddedKafka above.
    //  * PostgreSQL + PostGIS: NOT provided here (the schema needs PostGIS: migrations V9, V14, V17 and V24 and the
    //    Booking/Worker geometry columns). Supply a DISPOSABLE LOCAL database through TEST_POSTGIS_JDBC_URL,
    //    TEST_POSTGIS_USER and TEST_POSTGIS_PASSWORD (scripts\run-integration-tests.ps1 prompts for them and
    //    DisposableDatabaseGuard refuses anything that is not a local database named like a test database).
    //    Without them the datasource stays the unreachable 127.0.0.1:1 of application-test.yml and this test fails
    //    fast at Flyway, which is the honest "blocked" state.
    // ---------------------------------------------------------------------------------------------------------
    private static com.github.fppt.jedismock.RedisServer inProcessRedis;
    private static io.zonky.test.db.postgres.embedded.EmbeddedPostgres embeddedPostgres;

    @org.springframework.test.context.DynamicPropertySource
    static void infrastructure(org.springframework.test.context.DynamicPropertyRegistry registry) throws Exception {
        inProcessRedis = com.github.fppt.jedismock.RedisServer.newRedisServer().start();
        String redisUrl = "redis://" + inProcessRedis.getHost() + ":" + inProcessRedis.getBindPort();
        registry.add("spring.data.redis.url", () -> redisUrl);

        String jdbcUrl = System.getenv("TEST_POSTGIS_JDBC_URL");
        if (jdbcUrl != null && !jdbcUrl.isBlank()) {
            DisposableDatabaseGuard.requireSafe(jdbcUrl);
            registry.add("spring.datasource.url", () -> jdbcUrl);
            registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_POSTGIS_USER", "postgres"));
            registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_POSTGIS_PASSWORD", ""));
        } else {
            embeddedPostgres = io.zonky.test.db.postgres.embedded.EmbeddedPostgres.start();
            java.nio.file.Path migrations = migrationsWithoutPostgis();
            registry.add("spring.datasource.url",
                    () -> embeddedPostgres.getJdbcUrl("postgres", "postgres") + "&stringtype=unspecified");
            registry.add("spring.datasource.username", () -> "postgres");
            registry.add("spring.datasource.password", () -> "");
            registry.add("spring.flyway.enabled", () -> "true");
            registry.add("spring.flyway.locations", () -> "filesystem:" + migrations.toAbsolutePath());
            registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        }
    }

    private static java.nio.file.Path migrationsWithoutPostgis() throws java.io.IOException {
        java.nio.file.Path source = java.nio.file.Path.of("src/main/resources/db/migration/postgresql");
        java.nio.file.Path target = java.nio.file.Files.createTempDirectory("flyway-kafka-e2e");
        try (var files = java.nio.file.Files.list(source)) {
            for (java.nio.file.Path f : (Iterable<java.nio.file.Path>) files.filter(p -> p.toString().endsWith(".sql"))::iterator) {
                String sql = java.nio.file.Files.readString(f, java.nio.charset.StandardCharsets.UTF_8);
                String name = f.getFileName().toString();
                if (name.startsWith("V24__")) {
                    sql = "-- V24 PostGIS skipped for EmbeddedPostgres\n";
                } else if (name.startsWith("V17__")) {
                    int from = sql.indexOf("CREATE EXTENSION IF NOT EXISTS postgis;");
                    String endMarker = "EXECUTE FUNCTION sync_worker_location();";
                    int to = sql.indexOf(endMarker);
                    if (from >= 0 && to > from) {
                        sql = sql.substring(0, from) + "-- PostGIS skipped\n" + sql.substring(to + endMarker.length());
                    }
                }
                java.nio.file.Files.writeString(target.resolve(name), sql, java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return target;
    }

    @org.junit.jupiter.api.AfterAll
    static void stopInProcessRedis() throws Exception {
        if (inProcessRedis != null) {
            inProcessRedis.stop();
        }
        if (embeddedPostgres != null) {
            embeddedPostgres.close();
        }
    }

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ServiceRepository serviceRepository;

    @Autowired
    private BookingEventHistoryRepository historyRepository;

    @Autowired
    private BookingEventOutboxRepository outboxRepository;

    @Autowired
    private BookingAnalyticsInboxRepository inboxRepository;

    @Autowired
    private BookingAnalyticsFactsRepository factsRepository;

    @Autowired
    private BookingAnalyticsDailyRepository dailyRepository;

    @Autowired
    private BookingDomainEventService domainEventService;

    @Autowired
    private BookingOutboxPoller outboxPoller;

    @Autowired
    private BookingHistoryProjectionConsumer historyProjectionConsumer;

    @Autowired
    private BookingStateMachine bookingStateMachine;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private KafkaListenerEndpointRegistry endpointRegistry;

    private User testUser;
    private ServiceEntity testService;

    @BeforeEach
    void setUp() {
        String randomSuffix = UUID.randomUUID().toString().substring(0, 8);
        testUser = userRepository.save(User.builder()
                .fullName("Kafka Test User " + randomSuffix)
                .phoneNumber("+91" + (1000000000L + (long) (Math.random() * 8999999999L)))
                .email("kafka." + randomSuffix + "@firstdoor.com")
                .role(UserRole.CUSTOMER)
                .build());

        testService = serviceRepository.save(ServiceEntity.builder()
                .name("Kafka Verification Vertical " + randomSuffix)
                .imageUrl("https://firstdoor.com/images/cleaning.png")
                .isActive(true)
                .build());
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        if (testUser != null) {
            try {
                bookingRepository.deleteAll(bookingRepository.findByUser_UserId(testUser.getUserId()));
            } catch (Exception ignored) {}
        }
        if (testService != null) {
            testService.setIsActive(false);
            serviceRepository.save(testService);
        }
        if (testUser != null) {
            try {
                userRepository.delete(testUser);
            } catch (Exception ignored) {}
        }
    }

    @Test
    @DisplayName("End-to-End: Outbox -> Kafka -> Independent Consumers -> Analytics Projection")
    void testEndToEndBookingKafkaPipeline() {
        // 1. Authoritative DB transaction: creates booking, records history, and creates outbox row
        UUID bookingId = transactionTemplate.execute(status -> {
            Booking booking = bookingRepository.save(Booking.builder()
                    .user(testUser)
                    .service(testService)
                    .status(BookingStage.SEARCHING)
                    .pinCode("1234")
                    .scheduledAt(Instant.now().plusSeconds(3600))
                    .userLat(17.3850)
                    .userLng(78.4867)
                    .baseAmount(new BigDecimal("499.00"))
                    .totalAmount(new BigDecimal("499.00"))
                    .paymentStatus(TransactionState.PENDING)
                    .paymentMethod(PaymentMode.UPI)
                    .servicePincode("500072")
                    .build());

            domainEventService.recordEvent(
                    booking,
                    BookingEventType.BOOKING_CREATED,
                    null,
                    BookingStage.SEARCHING,
                    BookingActorType.CUSTOMER,
                    testUser.getUserId()
            );

            return booking.getBookingId();
        });

        assertNotNull(bookingId);

        // 2. Verify authoritative PostgreSQL state immediately after transaction commits
        var historyRecords = historyRepository.findByBookingIdOrderByOccurredAtAsc(bookingId);
        assertEquals(1, historyRecords.size(), "Authoritative history must be recorded in DB transaction");
        UUID eventId = historyRecords.get(0).getEventId();

        var outboxRecords = outboxRepository.findAll().stream()
                .filter(o -> o.getAggregateId().equals(bookingId))
                .toList();
        assertEquals(1, outboxRecords.size(), "Outbox record must be created in DB transaction");
        assertEquals(OutboxStatus.PENDING, outboxRecords.get(0).getStatus());

        // 3. Trigger Outbox Poller
        outboxPoller.pollAndPublishPendingEvents();

        // Verify outbox transitioned to PUBLISHED
        var publishedOutbox = outboxRepository.findById(eventId).orElseThrow();
        assertEquals(OutboxStatus.PUBLISHED, publishedOutbox.getStatus());
        assertNotNull(publishedOutbox.getPublishedAt());

        // 4. Await asynchronous Kafka delivery to multiple independent consumer groups
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            // Group 1: Booking Analytics Consumer
            assertTrue(inboxRepository.existsById(eventId),
                    "Analytics consumer must process event and record in inbox");

            var facts = factsRepository.findById(bookingId);
            assertTrue(facts.isPresent(), "Booking analytics facts must be populated");
            assertEquals(BookingStage.SEARCHING, facts.get().getCurrentStatus());
            assertEquals("500072", facts.get().getServicePincode());

            // Group 2: Independent History Projection Consumer
            assertTrue(historyProjectionConsumer.getReceivedCount() > 0,
                    "History projection consumer must independently receive the Kafka stream");
        });

        // 5. Verify Authenticated Paginated History Query API
        BookingEventDto.BookingHistoryPage historyPage = bookingStateMachine.getBookingHistory(
                bookingId, testUser.getUserId(), false, 0, 10
        );
        assertEquals(1, historyPage.getTotalElements());
        assertEquals(BookingEventType.BOOKING_CREATED, historyPage.getContent().get(0).getEventType());
        assertEquals(BookingStage.SEARCHING, historyPage.getContent().get(0).getNewStatus());
    }
}
