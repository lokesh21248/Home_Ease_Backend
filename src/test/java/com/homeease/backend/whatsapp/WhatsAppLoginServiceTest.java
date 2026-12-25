package com.homeease.backend.whatsapp;

import com.homeease.backend.exception.InvalidOtpException;
import com.homeease.backend.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class WhatsAppLoginServiceTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final MetaWhatsAppClient meta = mock(MetaWhatsAppClient.class);

    private WhatsAppLoginService service(boolean enabled) {
        when(meta.configured()).thenReturn(true);
        return new WhatsAppLoginService(redis, meta, new MockEnvironment()
                .withProperty("WHATSAPP_AUTH_ENABLED", Boolean.toString(enabled))
                .withProperty("WHATSAPP_AUTH_HMAC_SECRET", "a".repeat(64)));
    }

    @Test void disabledFeatureNeverSends() {
        var svc = service(false);
        assertThat(svc.available()).isFalse();
        assertThatThrownBy(() -> svc.send("+919876543210", true))
                .isInstanceOf(AuthService.OtpApiException.class);
        verifyNoInteractions(redis);
        verify(meta, never()).send(anyString(), anyString());
    }

    @Test void explicitConsentAndValidIndianNumberRequired() {
        var svc = service(true);
        assertThatThrownBy(() -> svc.send("+919876543210", false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> svc.send("+12123456789", true)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(redis);
        verify(meta, never()).send(anyString(), anyString());
    }

    @Test void redisFailureNeverSends() {
        var svc = service(true);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new IllegalStateException("Redis unavailable"));
        assertThatThrownBy(() -> svc.send("+919876543210", true))
                .isInstanceOf(AuthService.OtpApiException.class);
        verify(meta, never()).send(anyString(), anyString());
    }

    @Test void rejectsMalformedChallengeAndCannotIssueJwt() {
        var svc = service(true);
        var accounts = mock(AuthService.class);
        var controller = new WhatsAppLoginController(svc, accounts);
        assertThatThrownBy(() -> controller.verify(new WhatsAppLoginController.VerifyRequest(
                "+919876543210", "wrong-id", "123456"))).isInstanceOf(InvalidOtpException.class);
        verifyNoInteractions(accounts, redis);
    }

    @Test void buildsApprovedAuthenticationTemplatePayload() {
        var payload = MetaWhatsAppClient.payload("+919876543210", "012345", "homeease_login", "en");
        assertThat(payload).containsEntry("to", "919876543210").containsEntry("type", "template");
        assertThat(payload.get("template").toString()).contains("homeease_login", "012345", "button", "url");
    }
}
