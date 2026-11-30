package com.homeease.backend.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.AuthDto.AuthTokenResponse;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.UserRepository;
import com.homeease.backend.security.JwtService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Verifies the existing opt-in guest booking contract WITHOUT weakening
 * endpoint authorization. All identities and Redis instances are test-only.
 */
class GuestSessionControllerTest {
    private final UserRepository users = mock(UserRepository.class);
    @SuppressWarnings("unchecked")
    private final RedisTemplate<String, String> redis = mock(RedisTemplate.class);
    private final JwtService jwt = new JwtService(
            new ObjectMapper(),
            "isolated-guest-qa-test-only-secret-0123456789abcdef");
    private final HttpServletRequest request = mock(HttpServletRequest.class);

    private GuestSessionController controller(boolean enabled) {
        return new GuestSessionController(users, jwt, redis, enabled);
    }

    @Test
    void disabledGuestBookingDoesNotCreateIdentityOrAccessRedis() {
        var response = controller(false).create(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).isInstanceOf(java.util.Map.class);
        assertThat(((java.util.Map<?, ?>) response.getBody()).get("code"))
                .isEqualTo("GUEST_BOOKING_DISABLED");
        verifyNoInteractions(users, redis);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void enabledGuestBookingCreatesIsolatedCustomerJwtWithoutOtp() {
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        doReturn(1L).when(redis).execute(any(RedisScript.class), anyList());
        when(users.save(any(User.class))).thenAnswer(invocation -> {
            User newGuest = invocation.getArgument(0);
            newGuest.setUserId(UUID.randomUUID());
            return newGuest;
        });

        var response = controller(true).create(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        AuthTokenResponse body = (AuthTokenResponse) response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.getUserId()).isNotBlank();
        assertThat(body.getPhoneNumber()).startsWith("g:");
        assertThat(body.getRole()).isEqualTo(UserRole.CUSTOMER);
        assertThat(body.getIsVerified()).isFalse();
        assertThat(jwt.validateAndExtractClaims(body.getToken()))
                .containsEntry("role", "CUSTOMER")
                .containsEntry("userId", body.getUserId());
        verify(users, times(1)).save(any(User.class));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void guestSessionRateLimitPreventsUnboundedAnonymousCreation() {
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        doReturn(21L).when(redis).execute(any(RedisScript.class), anyList());

        var response = controller(true).create(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(((java.util.Map<?, ?>) response.getBody()).get("code"))
                .isEqualTo("GUEST_RATE_LIMITED");
        verifyNoInteractions(users);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void redisUnavailableFailsClosedInsteadOfCreatingGuestIdentity() {
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        doThrow(new IllegalStateException("redis unavailable"))
                .when(redis).execute(any(RedisScript.class), anyList());

        var response = controller(true).create(request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(((java.util.Map<?, ?>) response.getBody()).get("code"))
                .isEqualTo("GUEST_UNAVAILABLE");
        verifyNoInteractions(users);
    }
}
