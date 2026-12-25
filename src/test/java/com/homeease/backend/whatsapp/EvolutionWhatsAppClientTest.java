package com.homeease.backend.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.security.UserPrincipal;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;

class EvolutionWhatsAppClientTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private EvolutionWhatsAppClient client;
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> key = new AtomicReference<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client = new EvolutionWhatsAppClient(mapper, "http://127.0.0.1:" + server.getAddress().getPort(),
                "local-test-key", "homeease-otp-test");
    }

    @AfterEach void stop() { server.stop(0); }

    private void respond(String path, int status, String json) {
        server.createContext(path, exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            key.set(exchange.getRequestHeaders().getFirst("apikey"));
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
    }

    @Test void usesPinnedV2SendTextContract() throws Exception {
        respond("/message/sendText/homeease-otp-test", 201, "{\"key\":{\"id\":\"test-message-id\"}}");
        client.sendOtp("919876543210", "000012");
        assertThat(key.get()).isEqualTo("local-test-key");
        var json = mapper.readTree(body.get());
        assertThat(json.path("number").asText()).isEqualTo("919876543210");
        assertThat(json.path("text").asText()).contains("000012", "This does not sign you in");
        assertThat(json.has("textMessage")).isFalse();
    }

    @Test void reportsMissingInstanceAndCreatesDedicatedSender() throws Exception {
        respond("/instance/connectionState/homeease-otp-test", 404, "{}");
        respond("/instance/create", 201, "{\"qrcode\":{\"pairingCode\":\"ABCD-1234\"}}");
        var result = client.pair();
        assertThat(result.pairingCode()).isEqualTo("ABCD-1234");
        assertThat(mapper.readTree(body.get()).path("integration").asText()).isEqualTo("WHATSAPP-BAILEYS");
    }

    @Test void anOpenSenderDoesNotCreateAnotherInstance() {
        respond("/instance/connectionState/homeease-otp-test", 200, "{\"instance\":{\"state\":\"open\"}}");
        assertThat(client.pair().state()).isEqualTo("open");
    }

    @Test void licenseFailureIsSanitized() {
        respond("/instance/connectionState/homeease-otp-test", 503, "{\"code\":\"LICENSE_REQUIRED\",\"secret\":\"not-for-ui\"}");
        assertThatThrownBy(client::state).isInstanceOf(WhatsAppTestException.class)
                .hasMessageContaining("Activate").hasMessageNotContaining("not-for-ui");
    }

    @Test void aSuccessfulHttpStatusWithoutMessageIdDoesNotConfirmSend() {
        respond("/message/sendText/homeease-otp-test", 200, "{}");
        assertThatThrownBy(() -> client.sendOtp("919876543210", "123456"))
                .isInstanceOf(WhatsAppTestException.class).hasMessageContaining("did not confirm");
    }

    @Test void onlySafeServerConfigurationAndImageAreAccepted() throws Exception {
        assertThat(EvolutionWhatsAppClient.safeBase("http://user:password@localhost")).isNull();
        assertThat(EvolutionWhatsAppClient.safeBase("http://localhost/path")).isNull();
        assertThat(EvolutionWhatsAppClient.safeBase("https://localhost:8085/")).isNotNull();
        assertThat(EvolutionWhatsAppClient.parsePairing(mapper.readTree(
                "{\"base64\":\"data:image/svg+xml;base64,AAAA\"}")).qrDataUrl()).isNull();
    }

    @Test void requiresVerifiedAdminEvenIfLegacyRoleIsAdmin() {
        var id = UUID.randomUUID();
        var legacy = UserPrincipal.builder().userId(id).role(UserRole.ADMIN).jwtVerified(false).build();
        var customer = UserPrincipal.builder().userId(id).role(UserRole.CUSTOMER).jwtVerified(true).build();
        var admin = UserPrincipal.builder().userId(id).role(UserRole.ADMIN).jwtVerified(true).build();
        assertThatThrownBy(() -> AdminWhatsAppOtpController.requireSignedAdmin(legacy))
                .isInstanceOfSatisfying(WhatsAppTestException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> AdminWhatsAppOtpController.requireSignedAdmin(customer))
                .isInstanceOfSatisfying(WhatsAppTestException.class, e -> assertThat(e.status()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThat(AdminWhatsAppOtpController.requireSignedAdmin(admin)).isEqualTo(id);
    }

    @Test void phoneNormalizationIsRestrictedToIndianMobiles() {
        assertThat(AdminWhatsAppOtpService.normalize("+91 98765 43210")).isEqualTo("919876543210");
        assertThat(AdminWhatsAppOtpService.normalize("9876543210")).isEqualTo("919876543210");
        assertThat(AdminWhatsAppOtpService.normalize("+1 1234567890")).isNull();
        assertThat(AdminWhatsAppOtpService.normalize("919876543210@s.whatsapp.net")).isNull();
    }
}
