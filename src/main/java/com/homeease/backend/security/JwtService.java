package com.homeease.backend.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.model.entity.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Service
public class JwtService {

    private static final Logger logger = LoggerFactory.getLogger(JwtService.class);
    private static final String HMAC_SHA256 = "HmacSHA256";

    private final ObjectMapper objectMapper;
    private final String secretKey;

    public JwtService(ObjectMapper objectMapper,
                      @Value("${homeease.jwt.secret}") String secretKey) {
        this.objectMapper = objectMapper;
        this.secretKey = secretKey;
    }

    /** Claim naming the single booking a guest credential is good for. */
    public static final String BOOKING_SCOPE_CLAIM = "bookingScope";

    public String generateToken(User user) {
        return sign(user, Instant.now().plus(30, ChronoUnit.DAYS), Map.of());
    }

    /** A credential for one booking only; the security filter and the WebSocket rules enforce the limit. */
    public String generateBookingToken(User guest, UUID bookingId, Instant expiresAt) {
        return sign(guest, expiresAt, Map.of(BOOKING_SCOPE_CLAIM, bookingId.toString()));
    }

    private String sign(User user, Instant exp, Map<String, Object> extraClaims) {
        try {
            // 1. Header
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("alg", "HS256");
            header.put("typ", "JWT");
            String encodedHeader = base64UrlEncode(objectMapper.writeValueAsString(header).getBytes(StandardCharsets.UTF_8));

            // 2. Payload
            Instant now = Instant.now();

            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("sub", user.getUserId().toString());
            claims.put("userId", user.getUserId().toString());
            claims.put("role", user.getRole() != null ? user.getRole().name() : "CUSTOMER");
            claims.put("phoneNumber", user.getPhoneNumber() != null ? user.getPhoneNumber() : "");
            claims.put("fullName", user.getFullName() != null ? user.getFullName() : "");
            claims.put("iat", now.getEpochSecond());
            claims.put("exp", exp.getEpochSecond());
            claims.putAll(extraClaims);

            String encodedPayload = base64UrlEncode(objectMapper.writeValueAsString(claims).getBytes(StandardCharsets.UTF_8));

            // 3. Signature
            String signatureInput = encodedHeader + "." + encodedPayload;
            String signature = hmacSha256(signatureInput, secretKey);

            return signatureInput + "." + signature;

        } catch (Exception e) {
            logger.error("Failed to generate JWT token for user {}: {}", user.getUserId(), e.getMessage());
            throw new RuntimeException("JWT generation failure: " + e.getMessage(), e);
        }
    }

    public Map<String, Object> validateAndExtractClaims(String authHeaderOrToken) {
        if (authHeaderOrToken == null || authHeaderOrToken.isBlank()) {
            return null;
        }
        String token = authHeaderOrToken.startsWith("Bearer ")
                ? authHeaderOrToken.substring(7).trim()
                : authHeaderOrToken.trim();

        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                return null;
            }

            // Cryptographically verify HMAC-SHA256 signature
            String signatureInput = parts[0] + "." + parts[1];
            String expectedSignature = hmacSha256(signatureInput, secretKey);
            if (!expectedSignature.equals(parts[2])) {
                logger.warn("Invalid JWT signature");
                return null;
            }

            byte[] decoded = Base64.getUrlDecoder().decode(parts[1]);
            Map<String, Object> claims = objectMapper.readValue(decoded, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});

            Number exp = (Number) claims.get("exp");
            if (exp != null && Instant.ofEpochSecond(exp.longValue()).isBefore(Instant.now())) {
                logger.warn("JWT token has expired");
                return null;
            }

            return claims;
        } catch (Exception e) {
            logger.warn("Could not validate and extract claims from token: {}", e.getMessage());
            return null;
        }
    }

    public boolean isTokenValid(String authHeaderOrToken) {
        return validateAndExtractClaims(authHeaderOrToken) != null;
    }

    public UUID extractUserId(String authHeaderOrToken) {
        Map<String, Object> claims = validateAndExtractClaims(authHeaderOrToken);
        if (claims == null) return null;
        Object userIdObj = claims.get("userId") != null ? claims.get("userId") : claims.get("sub");
        if (userIdObj != null) {
            try {
                return UUID.fromString(userIdObj.toString());
            } catch (Exception e) {
                logger.warn("Invalid UUID in token claims: {}", userIdObj);
            }
        }
        return null;
    }

    private String hmacSha256(String data, String key) throws NoSuchAlgorithmException, InvalidKeyException {
        Mac mac = Mac.getInstance(HMAC_SHA256);
        SecretKeySpec secretKeySpec = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), HMAC_SHA256);
        mac.init(secretKeySpec);
        byte[] hash = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        return base64UrlEncode(hash);
    }

    private String base64UrlEncode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
