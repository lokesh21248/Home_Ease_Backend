package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.AuthDto.AuthTokenResponse;
import com.homeease.backend.dto.AuthDto.SendOtpRequest;
import com.homeease.backend.dto.AuthDto.SendOtpResponse;
import com.homeease.backend.dto.AuthDto.VerifyOtpRequest;
import com.homeease.backend.exception.InvalidOtpException;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.UserRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.security.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.mockito.ArgumentMatchers;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthServiceOtpTest {

    private static final String TEST_SECRET = "test-only-secret-test-only-secret-0123456789";

    @SuppressWarnings("unchecked")
    private AuthService buildService(String profile, RedisTemplate<String, String> redisTemplate, UserRepository userRepo) {
        return buildService(profile, redisTemplate, userRepo, mock(HttpClient.class), false);
    }

    private AuthService buildService(String profile, RedisTemplate<String, String> redisTemplate,
                                     UserRepository userRepo, HttpClient http, boolean configured) {
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        when(workerRepo.findByUser_UserId(any())).thenReturn(Optional.empty());
        JwtService jwtService = new JwtService(new ObjectMapper(), TEST_SECRET);
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profile);
        env.setProperty("homeease.auth.test-otp-phone", "9876543210");
        if (configured) {
            env.setProperty("TWILIO_ACCOUNT_SID", "AC" + "0".repeat(32));
            env.setProperty("TWILIO_AUTH_TOKEN", "fake-unit-test-token");
            env.setProperty("TWILIO_VERIFY_SERVICE_SID", "VA" + "0".repeat(32));
        }
        return new AuthService(userRepo, workerRepo, jwtService, redisTemplate, env, http);
    }

    @SuppressWarnings("unchecked")
    @Test
    void local_and_dev_profiles_accept_123456_and_survive_redis_unavailable() {
        for (String profile : new String[]{"local", "dev", "test"}) {
            RedisTemplate<String, String> redis = mock(RedisTemplate.class);
            ValueOperations<String, String> ops = mock(ValueOperations.class);
            when(redis.opsForValue()).thenReturn(ops);
            when(ops.increment(anyString())).thenThrow(new RedisConnectionFailureException("Redis down locally"));
            when(ops.get(anyString())).thenThrow(new RedisConnectionFailureException("Redis down locally"));

            UserRepository userRepo = mock(UserRepository.class);
            User existing = User.builder()
                    .userId(UUID.randomUUID())
                    .fullName("Test User")
                    .phoneNumber("+919876543210")
                    .role(UserRole.CUSTOMER)
                    .build();
            when(userRepo.findByPhoneNumber("+919876543210")).thenReturn(Optional.of(existing));

            AuthService svc = buildService(profile, redis, userRepo);

            SendOtpResponse sendResp = svc.sendOtp(SendOtpRequest.builder().phoneNumber("9876543210").build());
            assertThat(sendResp.getStatus()).isEqualTo("SUCCESS");

            AuthTokenResponse verifyResp = svc.verifyOtp(VerifyOtpRequest.builder()
                    .phoneNumber("9876543210")
                    .otpCode("123456")
                    .build());
            assertThat(verifyResp.getToken()).isNotBlank();
            assertThat(verifyResp.getToken().split("\\.")).hasSize(3);
            assertThat(verifyResp.getUserId()).isEqualTo(existing.getUserId().toString());
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void production_ignores_redis_otp_and_fails_closed_without_provider() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("auth:otp:+919876543210")).thenReturn("123456");

        UserRepository userRepo = mock(UserRepository.class);
        AuthService prodSvc = buildService("prod", redis, userRepo);

        assertThatThrownBy(() -> prodSvc.verifyOtp(VerifyOtpRequest.builder()
                .phoneNumber("9876543210")
                .otpCode("123456")
                .build()))
                .isInstanceOfSatisfying(AuthService.OtpApiException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(503);
                    assertThat(ex.getCode()).isEqualTo("OTP_UNAVAILABLE");
                });
    }

    @SuppressWarnings("unchecked")
    @Test
    void local_fixed_code_is_rejected_for_any_other_phone() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        UserRepository users = mock(UserRepository.class);
        when(users.findByPhoneNumber(anyString())).thenReturn(Optional.empty());

        AuthService service = buildService("local", redis, users);
        assertThatThrownBy(() -> service.verifyOtp(VerifyOtpRequest.builder()
                .phoneNumber("9123456789")
                .otpCode("123456")
                .build()))
                .isInstanceOfSatisfying(AuthService.OtpApiException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(503);
                    assertThat(ex.getCode()).isEqualTo("OTP_UNAVAILABLE");
                });
    }

    @SuppressWarnings("unchecked")
    @Test
    void prod_profile_rejects_allowlisted_fixed_code() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        UserRepository users = mock(UserRepository.class);

        AuthService service = buildService("prod", redis, users);
        assertThatThrownBy(() -> service.verifyOtp(VerifyOtpRequest.builder()
                .phoneNumber("9876543210")
                .otpCode("123456")
                .build()))
                .isInstanceOfSatisfying(AuthService.OtpApiException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(503);
                    assertThat(ex.getCode()).isEqualTo("OTP_UNAVAILABLE");
                });
    }

    @SuppressWarnings("unchecked")
    @Test
    void dev_profile_supports_comma_separated_allowlisted_phones_for_two_device_testing() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);

        WorkerRepository workerRepo = mock(WorkerRepository.class);
        when(workerRepo.findByUser_UserId(any())).thenReturn(Optional.empty());
        UserRepository users = mock(UserRepository.class);
        User workerUser = User.builder()
                .userId(UUID.randomUUID())
                .fullName("Dev Worker")
                .phoneNumber("+919876543210")
                .role(UserRole.WORKER)
                .build();
        User customerUser = User.builder()
                .userId(UUID.randomUUID())
                .fullName("Dev Customer")
                .phoneNumber("+919876543211")
                .role(UserRole.CUSTOMER)
                .build();
        when(users.findByPhoneNumber("+919876543210")).thenReturn(Optional.of(workerUser));
        when(users.findByPhoneNumber("+919876543211")).thenReturn(Optional.of(customerUser));

        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev");
        env.setProperty("homeease.auth.test-otp-phone", "9876543210, 9876543211");
        AuthService svc = new AuthService(users, workerRepo, new JwtService(new ObjectMapper(), TEST_SECRET),
                redis, env, mock(HttpClient.class));

        assertThat(svc.sendOtp(SendOtpRequest.builder().phoneNumber("9876543210").build()).getStatus()).isEqualTo("SUCCESS");
        assertThat(svc.sendOtp(SendOtpRequest.builder().phoneNumber("9876543211").build()).getStatus()).isEqualTo("SUCCESS");
        assertThat(svc.verifyOtp(VerifyOtpRequest.builder().phoneNumber("9876543211").otpCode("123456").build()).getUserId())
                .isEqualTo(customerUser.getUserId().toString());
        assertThatThrownBy(() -> svc.verifyOtp(VerifyOtpRequest.builder().phoneNumber("9876543299").otpCode("123456").build()))
                .isInstanceOf(AuthService.OtpApiException.class);
    }

    @SuppressWarnings("unchecked")
    private HttpClient provider(int status, String body) throws Exception {
        HttpClient http = mock(HttpClient.class);
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(http.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(response);
        return http;
    }

    @SuppressWarnings("unchecked")
    @Test
    void production_fixed_code_requires_provider_approval() throws Exception {
        HttpClient http = provider(200, "{\"status\":\"pending\",\"to\":\"+919876543210\"}");
        UserRepository users = mock(UserRepository.class);
        AuthService service = buildService("prod", mock(RedisTemplate.class), users, http, true);
        assertThatThrownBy(() -> service.verifyOtp(VerifyOtpRequest.builder()
                .phoneNumber("9876543210").otpCode("123456").build()))
                .isInstanceOf(InvalidOtpException.class);
        verify(http).send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
        verifyNoInteractions(users);
    }

    @SuppressWarnings("unchecked")
    @Test
    void provider_approval_for_different_phone_is_rejected() throws Exception {
        HttpClient http = provider(200, "{\"status\":\"approved\",\"to\":\"+919123456789\"}");
        UserRepository users = mock(UserRepository.class);
        AuthService service = buildService("prod", mock(RedisTemplate.class), users, http, true);
        assertThatThrownBy(() -> service.verifyOtp(VerifyOtpRequest.builder()
                .phoneNumber("9876543210").otpCode("654321").build()))
                .isInstanceOf(InvalidOtpException.class);
        verifyNoInteractions(users);
    }

    @SuppressWarnings("unchecked")
    @Test
    void provider_approval_for_correct_phone_returns_jwt() throws Exception {
        HttpClient http = provider(200, "{\"status\":\"approved\",\"to\":\"+919876543210\"}");
        UserRepository users = mock(UserRepository.class);
        User user = User.builder().userId(UUID.randomUUID()).phoneNumber("+919876543210")
                .fullName("Test User").role(UserRole.CUSTOMER).build();
        when(users.findByPhoneNumber("+919876543210")).thenReturn(Optional.of(user));
        AuthService service = buildService("prod", mock(RedisTemplate.class), users, http, true);
        AuthTokenResponse response = service.verifyOtp(VerifyOtpRequest.builder()
                .phoneNumber("9876543210").otpCode("654321").build());
        assertThat(response.getUserId()).isEqualTo(user.getUserId().toString());
        assertThat(response.getToken().split("\\.")).hasSize(3);
    }

    @SuppressWarnings("unchecked")
    @Test
    void provider_errors_preserve_http_status_and_never_authenticate() throws Exception {
        for (int status : new int[]{429, 500}) {
            UserRepository users = mock(UserRepository.class);
            AuthService service = buildService("prod", mock(RedisTemplate.class), users,
                    provider(status, "{}"), true);
            assertThatThrownBy(() -> service.verifyOtp(VerifyOtpRequest.builder()
                    .phoneNumber("9876543210").otpCode("654321").build()))
                    .isInstanceOfSatisfying(AuthService.OtpApiException.class, ex ->
                            assertThat(ex.getStatus()).isEqualTo(status == 429 ? 429 : 503));
            verifyNoInteractions(users);
        }
    }

    @Test
    void api_error_handler_exposes_retryable_provider_failure_and_rate_limit() {
        var advice = new com.homeease.backend.exception.GlobalExceptionHandler();
        for (int status : new int[]{429, 503}) {
            String code = status == 429 ? "OTP_RATE_LIMITED" : "OTP_UNAVAILABLE";
            var response = advice.handleOtpApi(new AuthService.OtpApiException(status, code, "Try again"));
            assertThat(response.getStatusCode().value()).isEqualTo(status);
            assertThat(response.getBody()).containsEntry("code", code);
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void rate_limit_still_blocks_after_five_send_attempts_when_redis_is_up() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.increment("auth:otp:ratelimit:+919876543210")).thenReturn(6L);

        UserRepository userRepo = mock(UserRepository.class);
        AuthService svc = buildService("local", redis, userRepo);

        assertThatThrownBy(() -> svc.sendOtp(SendOtpRequest.builder().phoneNumber("9876543210").build()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Too many OTP requests");
    }
}
