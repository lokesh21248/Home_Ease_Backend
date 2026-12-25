package com.homeease.backend.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.service.AuthService.OtpApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@Component
public class MetaWhatsAppClient {
    private final Environment env;
    private final ObjectMapper json;
    private final HttpClient http;

    @Autowired
    public MetaWhatsAppClient(Environment env, ObjectMapper json) {
        this(env, json, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build());
    }
    MetaWhatsAppClient(Environment env, ObjectMapper json, HttpClient http) {
        this.env = env;
        this.json = json;
        this.http = http;
    }
    private String value(String key) { return env.getProperty(key, "").trim(); }
    public boolean configured() {
        return value("WHATSAPP_META_PHONE_NUMBER_ID").matches("[0-9]{5,30}")
                && value("WHATSAPP_META_GRAPH_VERSION").matches("v[0-9]{1,3}\\.[0-9]{1,2}")
                && value("WHATSAPP_META_TEMPLATE_NAME").matches("[a-z0-9_]{1,512}")
                && value("WHATSAPP_META_TEMPLATE_LANGUAGE").matches("[a-z]{2}(_[A-Z]{2})?")
                && !value("WHATSAPP_META_ACCESS_TOKEN").isBlank();
    }
    // Approved AUTHENTICATION template with COPY_CODE button.
    static Map<String, Object> payload(String phone, String code, String name, String language) {
        var parameter = Map.of("type", "text", "text", code);
        return Map.of("messaging_product", "whatsapp", "recipient_type", "individual",
                "to", phone.substring(1), "type", "template", "template",
                Map.of("name", name, "language", Map.of("code", language),
                        "components", List.of(
                                Map.of("type", "body", "parameters", List.of(parameter)),
                                Map.of("type", "button", "sub_type", "url", "index", "0",
                                        "parameters", List.of(parameter)))));
    }
    public void send(String phone, String code) {
        if (!configured()) throw unavailable();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://graph.facebook.com/"
                            + value("WHATSAPP_META_GRAPH_VERSION") + "/" + value("WHATSAPP_META_PHONE_NUMBER_ID") + "/messages"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + value("WHATSAPP_META_ACCESS_TOKEN"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload(phone, code,
                            value("WHATSAPP_META_TEMPLATE_NAME"), value("WHATSAPP_META_TEMPLATE_LANGUAGE"))))).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 429)
                throw new OtpApiException(429, "OTP_RATE_LIMITED", "Please wait before requesting a new code.");
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw unavailable();
            JsonNode result = json.readTree(response.body());
            if (result == null || result.path("messages").path(0).path("id").asText("").isBlank()) throw unavailable();
            // Acknowledgement is submission, not delivery. Never auto-retry ambiguous sends.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (java.io.IOException | IllegalArgumentException e) {
            throw unavailable();
        }
    }
    static OtpApiException unavailable() {
        return new OtpApiException(503, "OTP_UNAVAILABLE", "WhatsApp verification is temporarily unavailable.");
    }
}
