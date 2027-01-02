package com.homeease.backend.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

/** Fixed server-side destination; no admin-supplied URLs or provider credentials. */
@Component
public class EvolutionWhatsAppClient {
    private final URI base;
    private final String apiKey;
    private final String instance;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public EvolutionWhatsAppClient(ObjectMapper mapper,
            @Value("${EVOLUTION_API_URL:}") String baseUrl,
            @Value("${EVOLUTION_API_KEY:}") String apiKey,
            @Value("${EVOLUTION_INSTANCE_NAME:homeease-otp-test}") String instance) {
        this.mapper = mapper;
        this.base = safeBase(baseUrl);
        this.apiKey = apiKey.trim();
        this.instance = instance.trim();
    }

    static URI safeBase(String value) {
        try {
            URI uri = URI.create(value.trim().replaceAll("/+$", ""));
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) return null;
            return uri;
        } catch (IllegalArgumentException ex) { return null; }
    }

    public boolean configured() {
        return base != null && !apiKey.isBlank() && apiKey.length() <= 512
                && apiKey.chars().noneMatch(c -> c < 33 || c > 126)
                && instance.matches("[a-zA-Z0-9_-]{1,64}");
    }

    public String instanceName() { return instance; }

    public String state() {
        JsonNode response = call("GET", "/instance/connectionState/" + instance, null, true);
        if (response == null) return "missing";
        String state = response.path("instance").path("state").asText("");
        return switch (state) {
            case "open", "close", "connecting" -> state;
            default -> "unknown";
        };
    }

    public Pairing pair() {
        String state = state();
        if ("open".equals(state)) return new Pairing("open", null, null);
        if ("missing".equals(state)) {
            JsonNode created = call("POST", "/instance/create", Map.of(
                    "instanceName", instance, "integration", "WHATSAPP-BAILEYS",
                    "qrcode", true, "syncFullHistory", false, "readMessages", false,
                    "readStatus", false, "groupsIgnore", true), false);
            Pairing qr = parsePairing(created.path("qrcode"));
            if (qr.qrDataUrl() != null || qr.pairingCode() != null) return qr;
        }
        return parsePairing(call("GET", "/instance/connect/" + instance, null, false));
    }

    public void sendOtp(String phone, String otp) {
        // Evolution 2.3.x SendTextDto uses a top-level text field.
        JsonNode result = call("POST", "/message/sendText/" + instance,
                Map.of("number", phone, "text",
                        "HomeEase admin test code: " + otp
                                + ". Valid for 5 minutes. Do not share this code. This does not sign you in.",
                        "linkPreview", false), false);
        if (result.path("key").path("id").asText("").isBlank()) {
            throw new WhatsAppTestException(HttpStatus.BAD_GATEWAY,
                    "WhatsApp did not confirm message submission. Check the sender before retrying.");
        }
    }

    static Pairing parsePairing(JsonNode value) {
        String image = value.path("base64").asText("");
        String code = value.path("pairingCode").asText("");
        // Only accept bounded PNG data, never an arbitrary provider URL or executable SVG.
        String prefix = "data:image/png;base64,";
        String qr = null;
        if (image.startsWith(prefix) && image.length() <= 400_000) {
            try {
                byte[] bytes = Base64.getDecoder().decode(image.substring(prefix.length()));
                if (bytes.length > 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P'
                        && bytes[2] == 'N' && bytes[3] == 'G' && bytes[4] == 13
                        && bytes[5] == 10 && bytes[6] == 26 && bytes[7] == 10) qr = image;
            } catch (IllegalArgumentException ignored) { /* invalid provider image */ }
        }
        return new Pairing("connecting", qr, code.matches("[A-Za-z0-9-]{4,20}") ? code : null);
    }

    private JsonNode call(String method, String path, Object body, boolean allowMissing) {
        if (!configured()) throw new WhatsAppTestException(HttpStatus.SERVICE_UNAVAILABLE,
                "Evolution API is not configured on the server.");
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve(path))
                    .timeout(Duration.ofSeconds(6))
                    .header("Accept", "application/json").header("apikey", apiKey);
            if (body == null) builder.GET();
            else builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (allowMissing && status == 404) return null;
            if (status == 401 || status == 403) throw new WhatsAppTestException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Evolution API rejected the server credentials. Check its API key.");
            if (status == 503 && response.body().contains("LICENSE_REQUIRED")) {
                throw new WhatsAppTestException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Activate the Evolution API instance in its manager first.");
            }
            if (status < 200 || status >= 300) throw new WhatsAppTestException(HttpStatus.BAD_GATEWAY,
                    "Evolution API rejected the request (HTTP " + status + "). Check the sender and server.");
            JsonNode json = mapper.readTree(response.body());
            if (json == null || !json.isObject()) throw new WhatsAppTestException(HttpStatus.BAD_GATEWAY,
                    "Evolution returned an unexpected response.");
            return json;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WhatsAppTestException(HttpStatus.SERVICE_UNAVAILABLE, "WhatsApp request interrupted.");
        } catch (IOException | IllegalArgumentException e) {
            // Do not expose HTTP bodies, URI, recipient or credentials in exceptions or logs.
            throw new WhatsAppTestException(HttpStatus.BAD_GATEWAY, "Evolution API is unreachable or timed out.");
        }
    }

    public record Pairing(String state, String qrDataUrl, String pairingCode) {}
}
