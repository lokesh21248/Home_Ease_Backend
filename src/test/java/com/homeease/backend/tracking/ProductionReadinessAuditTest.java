package com.homeease.backend.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homeease.backend.controller.BookingController;
import com.homeease.backend.exception.TrackingApiException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.BookingOtp;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.BookingStage;
import com.homeease.backend.model.enums.OtpStatus;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.BookingEventRepository;
import com.homeease.backend.repository.BookingOtpRepository;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.BookingServiceItemRepository;
import com.homeease.backend.repository.ReviewRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.security.JwtService;
import com.homeease.backend.security.UserPrincipal;
import com.homeease.backend.service.BookingAssignmentService;
import com.homeease.backend.service.BookingCancellationService;
import com.homeease.backend.service.BookingOtpService;
import com.homeease.backend.service.BookingStateMachine;
import com.homeease.backend.service.DispatchEngine;
import com.homeease.backend.service.FcmNotificationService;
import com.homeease.backend.service.FraudDetectionService;
import com.homeease.backend.service.InstantBookingService;
import com.homeease.backend.service.LedgerService;
import com.homeease.backend.service.ScheduledBookingService;
import com.homeease.backend.service.ServiceSessionService;
import com.homeease.backend.service.WorkerAvailabilityService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.yaml.snakeyaml.Yaml;

class ProductionReadinessAuditTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("PIN recovery: Redis partial failure during arrival recovers on customer read without resetting spent wrong-PIN attempts")
    @SuppressWarnings("unchecked")
    void pinRecoverySurvivesRedisPartialFailureAndPreservesSpentAttempts() {
        BookingOtpRepository otpRepo = mock(BookingOtpRepository.class);
        FcmNotificationService fcm = mock(FcmNotificationService.class);
        SimpMessagingTemplate stomp = mock(SimpMessagingTemplate.class);
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> valOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valOps);

        Map<String, String> redisStore = new HashMap<>();
        AtomicReference<BookingOtp> activeRef = new AtomicReference<>();

        UUID bookingId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID workerUserId = UUID.randomUUID();
        Booking booking = Booking.builder()
                .bookingId(bookingId)
                .status(BookingStage.ARRIVED)
                .user(User.builder().userId(customerId).phoneNumber("9876543210").build())
                .worker(Worker.builder().workerId(UUID.randomUUID())
                        .user(User.builder().userId(workerUserId).build()).build())
                .build();

        when(otpRepo.save(any(BookingOtp.class))).thenAnswer(inv -> {
            BookingOtp saved = inv.getArgument(0);
            if (saved.getOtpId() == null) saved.setOtpId(UUID.randomUUID());
            if (saved.getStatus() == OtpStatus.ACTIVE) {
                activeRef.set(saved);
            }
            return saved;
        });
        when(otpRepo.findFirstByBooking_BookingIdAndStatus(bookingId, OtpStatus.ACTIVE))
                .thenAnswer(inv -> Optional.ofNullable(activeRef.get())
                        .filter(o -> o.getStatus() == OtpStatus.ACTIVE));
        when(otpRepo.findFirstByBooking_BookingIdOrderByCreatedAtDesc(bookingId))
                .thenAnswer(inv -> Optional.ofNullable(activeRef.get()));

        BookingOtpService service = new BookingOtpService(otpRepo, fcm, stomp, redis);

        // 1. Simulate transient Redis write failure during initial arrival PIN issuance
        org.mockito.Mockito.doThrow(new RuntimeException("Redis connection timeout"))
                .when(valOps).set(any(), any(), any());
        BookingOtp initial = service.issueOtp(booking);
        assertThat(initial.getStatus()).isEqualTo(OtpStatus.ACTIVE);
        assertThat(initial.getResendCooldownUntil()).isAfter(Instant.now());

        // Simulate 2 wrong PIN attempts already spent against initial OTP before customer refreshes
        initial.setAttempts(2);

        // 2. Redis recovers: customer requests PIN inside the 60s resend cooldown window
        org.mockito.Mockito.doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valOps).set(any(), any(), any());
        when(valOps.get(any())).thenAnswer(inv -> redisStore.get(inv.getArgument(0)));

        assertThat(service.getCustomerPin(booking)).isNull();
        BookingOtp recovered = service.issueOtp(booking);
        String recoveredPin = service.getCustomerPin(booking);

        assertThat(recoveredPin).matches("^\\d{4}$");
        assertThat(recovered.getAttempts())
                .as("spent brute-force attempts must carry over on Redis cache recovery")
                .isEqualTo(2);
        assertThat(initial.getStatus()).isEqualTo(OtpStatus.REVOKED);

        // 3. With Redis healthy and PIN cached, repeated issueOtp calls within 60s honor cooldown (no rotation)
        BookingOtp secondCall = service.issueOtp(booking);
        assertThat(secondCall).isSameAs(recovered);
        assertThat(service.getCustomerPin(booking)).isEqualTo(recoveredPin);
    }

    @Test
    @DisplayName("PIN expiry & outage safety: expired DB OTP is evicted from Redis, and persistent Redis outage returns 503 instead of null PIN")
    @SuppressWarnings("unchecked")
    void expiredDbOtpIsEvictedAndPersistentRedisOutageThrows503() {
        BookingOtpRepository otpRepo = mock(BookingOtpRepository.class);
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> valOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valOps);

        UUID bookingId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        Booking booking = Booking.builder()
                .bookingId(bookingId)
                .status(BookingStage.ARRIVED)
                .user(User.builder().userId(customerId).phoneNumber("9876543210").build())
                .build();

        BookingOtp expiredOtp = BookingOtp.builder()
                .otpId(UUID.randomUUID())
                .booking(booking)
                .status(OtpStatus.ACTIVE)
                .attempts(0)
                .maxAttempts(5)
                .expiresAt(Instant.now().minusSeconds(5))
                .build();
        when(otpRepo.findFirstByBooking_BookingIdAndStatus(bookingId, OtpStatus.ACTIVE))
                .thenReturn(Optional.of(expiredOtp));
        when(otpRepo.findFirstByBooking_BookingIdOrderByCreatedAtDesc(bookingId))
                .thenReturn(Optional.of(expiredOtp));

        BookingOtpService otpService = new BookingOtpService(
                otpRepo, mock(FcmNotificationService.class), mock(SimpMessagingTemplate.class), redis);

        // Expired DB OTP must never return a lingering Redis value
        assertThat(otpService.getCustomerPin(booking)).isNull();
        verify(otpRepo).closeActive(eq(expiredOtp.getOtpId()), eq(OtpStatus.EXPIRED), eq(null));
        verify(redis).delete("booking:customer_pin:" + bookingId);

        // Controller must fail closed with 503 TRACKING_PERSISTENCE_UNAVAILABLE rather than 200 {pinCode: null}
        BookingRepository bookingRepo = mock(BookingRepository.class);
        when(bookingRepo.findById(bookingId)).thenReturn(Optional.of(booking));
        BookingOtpService unavailableOtpService = mock(BookingOtpService.class);
        when(unavailableOtpService.lockedUntil(bookingId)).thenReturn(Optional.empty());
        when(unavailableOtpService.getCustomerPin(booking)).thenReturn(null);

        BookingController controller = new BookingController(
                mock(BookingStateMachine.class), mock(DispatchEngine.class),
                mock(InstantBookingService.class), mock(ScheduledBookingService.class),
                mock(WorkerAvailabilityService.class), mock(BookingAssignmentService.class),
                mock(BookingCancellationService.class), unavailableOtpService,
                mock(ServiceSessionService.class), mock(BookingEventRepository.class),
                bookingRepo, mock(BookingServiceItemRepository.class),
                mock(WorkerRepository.class), mock(ReviewRepository.class),
                mock(JwtService.class), mock(LedgerService.class), mock(FraudDetectionService.class));

        UserPrincipal verifiedCustomer = UserPrincipal.builder()
                .userId(customerId)
                .role(UserRole.CUSTOMER)
                .jwtVerified(true)
                .authorities(List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER")))
                .build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                verifiedCustomer, null, verifiedCustomer.getAuthorities()));

        assertThatThrownBy(() -> controller.getServiceStartPin(bookingId, null, null, null))
                .isInstanceOf(TrackingApiException.class)
                .extracting(e -> ((TrackingApiException) e).getCode())
                .isEqualTo(TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE);
        verify(unavailableOtpService, never()).verifyOtp(any(), any(), any());
    }

    @Test
    @DisplayName("Staging flags, Nginx WebSocket/Prometheus ACLs, Docker loopback Redis, zero Kafka/SSE invariants")
    void stagingAndDevOpsHardeningInvariantsHold() throws IOException {
        Yaml yaml = new Yaml();

        // 1. Staging profile enables Option-A tracking reliability flags while keeping Kafka disabled
        String coreStaging = Files.readString(Path.of("src/main/resources/application-staging.yml"));
        assertThat((Object) yaml.load(coreStaging)).isNotNull();
        assertThat(coreStaging)
                .contains("single-writer-enabled: ${TRACKING_SINGLE_WRITER_ENABLED:true}")
                .contains("routes-enabled: ${TRACKING_RELIABLE_ROUTES_ENABLED:true}")
                .contains("closure-enabled: ${TRACKING_CLOSURE_RECOVERY_ENABLED:true}")
                .contains("enabled: ${KAFKA_OUTBOX_ENABLED:false}");

        String trackingStaging = Files.readString(Path.of("homeease-tracking-service/src/main/resources/application-staging.yml"));
        assertThat((Object) yaml.load(trackingStaging)).isNotNull();
        assertThat(trackingStaging)
                .contains("enabled: ${TRACKING_RELIABILITY_ENABLED:true}")
                .contains("require-assignment: ${TRACKING_REQUIRE_ASSIGNMENT:true}");

        // 2. Default production/base profiles keep reliability rollout flags defaulted to false
        String coreBase = Files.readString(Path.of("src/main/resources/application.yml"));
        assertThat(coreBase)
                .contains("single-writer-enabled: ${TRACKING_SINGLE_WRITER_ENABLED:false}")
                .contains("routes-enabled: ${TRACKING_RELIABLE_ROUTES_ENABLED:false}")
                .contains("closure-enabled: ${TRACKING_CLOSURE_RECOVERY_ENABLED:false}")
                .contains("enabled: ${KAFKA_OUTBOX_ENABLED:false}");

        String trackingBase = Files.readString(Path.of("homeease-tracking-service/src/main/resources/application.yml"));
        assertThat(trackingBase).contains("enabled: ${TRACKING_RELIABILITY_ENABLED:false}");

        // 3. Nginx configs upgrade /ws WebSocket and restrict /actuator/prometheus to internal scrapers
        for (String nginxPath : List.of(
                "infra/nginx/nginx.conf",
                "deploy/nginx-homeease.conf",
                "nginx/conf.d/homeease_tracking.conf")) {
            String conf = Files.readString(Path.of(nginxPath));
            assertThat(conf).as(nginxPath)
                    .contains("ws")
                    .contains("proxy_set_header Upgrade")
                    .contains("prometheus")
                    .contains("deny all;");
        }

        // 4. Docker Compose binds Redis to 127.0.0.1 and sets container memory/CPU limits
        String compose = Files.readString(Path.of("docker-compose.yml"));
        assertThat((Object) yaml.load(compose)).isNotNull();
        assertThat(compose)
                .contains("127.0.0.1:6379:6379")
                .doesNotContain("\"6379:6379\"")
                .contains("mem_limit:")
                .contains("cpus:");

        // 5. Prometheus scrape + alert rules parse cleanly
        assertThat((Object) yaml.load(Files.readString(Path.of("deploy/monitoring/prometheus.yml")))).isNotNull();
        assertThat((Object) yaml.load(Files.readString(Path.of("deploy/monitoring/alert-rules.yml")))).isNotNull();

        // 6. Zero SSE (SseEmitter / TEXT_EVENT_STREAM) anywhere in main Java sources
        for (String root : List.of("src/main/java", "homeease-tracking-service/src/main/java", "homeease-dispatch-service/src/main/java")) {
            try (Stream<Path> walk = Files.walk(Path.of(root))) {
                for (Path p : walk.filter(f -> f.toString().endsWith(".java")).toList()) {
                    String src = Files.readString(p);
                    assertThat(src).as(p.toString())
                            .doesNotContain("SseEmitter")
                            .doesNotContain("TEXT_EVENT_STREAM");
                }
            }
        }
    }
}
