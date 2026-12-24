package com.homeease.backend.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Public only for signed provider callbacks. Never queries a provider or changes a booking. */
@RestController
@RequestMapping("/api/v1/payments/webhooks/hyperswitch-sandbox")
@Profile("payment-sandbox & !prod & !production")
@ConditionalOnProperty(prefix = "homeease.payment-sandbox",
        name = {"enabled", "webhook-enabled"}, havingValue = "true")
public class SandboxWebhookController {
    static final int MAX_BODY = 65536;
    private final SandboxEvidenceStore store;
    private final ObjectMapper mapper;
    private final String merchant;
    private final String profile;
    private final String secret;

    public SandboxWebhookController(SandboxEvidenceStore store, ObjectMapper mapper,
            @Value("${homeease.payment-sandbox.merchant-id:}") String merchant,
            @Value("${homeease.payment-sandbox.profile-id:}") String profile,
            @Value("${homeease.payment-sandbox.webhook-hash-key:}") String secret) {
        if (!validScope(merchant) || !validScope(profile) || secret == null || secret.isBlank()
                || secret.getBytes(StandardCharsets.UTF_8).length < 32)
            throw new IllegalArgumentException("Sandbox webhook requires merchant, profile and independent hash key");
        this.store = store;
        this.mapper = mapper;
        this.merchant = merchant;
        this.profile = profile;
        this.secret = secret;
    }

    private static boolean validScope(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
    }

    @PostMapping(consumes = "application/json")
    public ResponseEntity<Void> receive(
            @RequestHeader(value = "X-Webhook-Signature-512", required = false) String signature,
            HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > MAX_BODY) return status(HttpStatus.PAYLOAD_TOO_LARGE);
        if (signature == null || signature.length() != 128) return status(HttpStatus.UNAUTHORIZED);
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) return status(HttpStatus.PAYLOAD_TOO_LARGE);
        return receiveBody(signature, body);
    }

    ResponseEntity<Void> receiveBody(String signature, byte[] body) {
        if (body == null || body.length > MAX_BODY) return status(HttpStatus.PAYLOAD_TOO_LARGE);
        if (!HyperswitchSandboxClient.verifyWebhook(body, signature, secret)) return status(HttpStatus.UNAUTHORIZED);
        try {
            SandboxWebhookEvent event = SandboxWebhookEvent.parse(mapper, body, merchant, profile);
            if (event == null) return status(HttpStatus.NO_CONTENT);
            if (!store.registered(event.fixture(), merchant, profile)) return status(HttpStatus.NOT_FOUND);
            var result = store.record(merchant, profile, event);
            return status(result == SandboxEvidenceStore.ReceiptResult.CONFLICT
                    ? HttpStatus.CONFLICT : HttpStatus.NO_CONTENT);
        } catch (SecurityException ex) {
            return status(HttpStatus.FORBIDDEN);
        } catch (IOException | IllegalArgumentException ex) {
            return status(HttpStatus.BAD_REQUEST);
        } catch (DataAccessException ex) {
            // Do not acknowledge an event until the database accepted it. Do not log raw payload.
            return status(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private static ResponseEntity<Void> status(HttpStatus code) {
        return ResponseEntity.status(code).build();
    }
}
