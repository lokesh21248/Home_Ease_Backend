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
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        when(workerRepo.findByUser_UserId(any())).thenReturn(Optional.empty());
        JwtService jwtService = new JwtService(new ObjectMapper(), TEST_SECRET);
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profile);
        env.setProperty("homeease.auth.test-otp-phone", "9876543210");
        return new AuthService(userRepo, workerRepo, jwtService, redisTemplate, env);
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
    void prod_profile_rejects_123456_unless_actually_stored_in_redis() {
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get("auth:otp:+919876543210")).thenReturn("654321");

        UserRepository userRepo = mock(UserRepository.class);
        AuthService prodSvc = buildService("prod", redis, userRepo);

        assertThatThrownBy(() -> prodSvc.verifyOtp(VerifyOtpRequest.builder()
                .phoneNumber("9876543210")
                .otpCode("123456")
                .build()))
                .isInstanceOf(InvalidOtpException.class);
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
                .isInstanceOf(InvalidOtpException.class);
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
                .isInstanceOf(InvalidOtpException.class);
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
