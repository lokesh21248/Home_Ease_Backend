package com.homeease.backend.whatsapp;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;

import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AdminWhatsAppOtpServiceTest {
    private final EvolutionWhatsAppClient evolution = mock(EvolutionWhatsAppClient.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final UUID admin = UUID.randomUUID();
    private static final String ALLOWED = "919876543210";

    private AdminWhatsAppOtpService service(boolean enabled) {
        when(evolution.configured()).thenReturn(true);
        return new AdminWhatsAppOtpService(evolution, redis, enabled, "test-secret-only".repeat(4), ALLOWED);
    }

    @Test void disabledByDefaultDoesNotTouchRedisOrSend() {
        var service = service(false);
        assertThat(service.status().state()).isEqualTo("disabled");
        assertThatThrownBy(() -> service.send(admin, ALLOWED))
                .isInstanceOfSatisfying(WhatsAppTestException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        verifyNoInteractions(redis);
        verify(evolution, never()).sendOtp(anyString(), anyString());
        verify(evolution, never()).state();
    }

    @Test void rejectsUnapprovedNumberBeforeAnyRedisOrProviderCall() {
        var service = service(true);
        assertThatThrownBy(() -> service.send(admin, "919876543211"))
                .isInstanceOfSatisfying(WhatsAppTestException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.FORBIDDEN));
        verifyNoInteractions(redis);
        verify(evolution, never()).state();
        verify(evolution, never()).sendOtp(anyString(), anyString());
    }

    @Test void cooldownIsEnforcedBeforeCallingWhatsApp() {
        var service = service(true);
        when(redis.execute(eq(AdminWhatsAppOtpService.RESERVE), anyList(), anyString(), eq("60"))).thenReturn(0L);
        assertThatThrownBy(() -> service.send(admin, ALLOWED))
                .isInstanceOfSatisfying(WhatsAppTestException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS));
        verify(evolution, never()).state();
        verify(evolution, never()).sendOtp(anyString(), anyString());
    }

    @Test void redisFailurePreventsMessageAndIsNotReportedAsSuccess() {
        var service = service(true);
        when(redis.execute(eq(AdminWhatsAppOtpService.RESERVE), anyList(), anyString(), eq("60")))
                .thenThrow(new DataAccessResourceFailureException("test failure"));
        assertThatThrownBy(() -> service.send(admin, ALLOWED)).isInstanceOf(DataAccessResourceFailureException.class);
        verify(evolution, never()).sendOtp(anyString(), anyString());
    }
}
