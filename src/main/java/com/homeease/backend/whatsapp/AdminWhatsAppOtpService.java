package com.homeease.backend.whatsapp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class AdminWhatsAppOtpService {
    private static final Logger log = LoggerFactory.getLogger(AdminWhatsAppOtpService.class);
    static final int EXPIRY = 300, COOLDOWN = 60, MAX_ATTEMPTS = 5;
    private static final String PREFIX = "homeease:admin:whatsapp:test:";
    // Both keys share a Redis hash tag (one recipient); resend invalidates the previous challenge in one operation.
    static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
        if redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2], 'NX') == false then return 0 end
        redis.call('DEL', KEYS[2])
        return 1
        """, Long.class);
    static final DefaultRedisScript<Long> COMMIT = new DefaultRedisScript<>("""
        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
        redis.call('HSET', KEYS[2], 'id', ARGV[1], 'owner', ARGV[2], 'digest', ARGV[3], 'attempts', 0)
        redis.call('EXPIRE', KEYS[2], ARGV[4])
        return 1
        """, Long.class);
    static final DefaultRedisScript<Long> VERIFY = new DefaultRedisScript<>("""
        if redis.call('HGET', KEYS[1], 'id') ~= ARGV[1] or
           redis.call('HGET', KEYS[1], 'owner') ~= ARGV[2] then return 0 end
        local expected = redis.call('HGET', KEYS[1], 'digest')
        if not expected then return 0 end
        local difference = 0
        for i = 1, 64 do
          difference = bit.bor(difference, bit.bxor(string.byte(expected, i), string.byte(ARGV[3], i)))
        end
        if difference == 0 then redis.call('DEL', KEYS[1]); return 1 end
        local attempts = redis.call('HINCRBY', KEYS[1], 'attempts', 1)
        if attempts >= tonumber(ARGV[4]) then redis.call('DEL', KEYS[1]); return -2 end
        return -1
        """, Long.class);
    static final DefaultRedisScript<Long> DAILY = new DefaultRedisScript<>("""
        local count = redis.call('INCR', KEYS[1])
        if count == 1 then redis.call('EXPIRE', KEYS[1], 86400) end
        return count
        """, Long.class);

    private final EvolutionWhatsAppClient evolution;
    private final StringRedisTemplate redis;
    private final boolean enabled;
    private final byte[] secret;
    private final Set<String> allowedPhones;
    private final SecureRandom random = new SecureRandom();

    public AdminWhatsAppOtpService(EvolutionWhatsAppClient evolution, StringRedisTemplate redis,
            @Value("${EVOLUTION_TEST_ENABLED:false}") boolean enabled,
            @Value("${EVOLUTION_OTP_HMAC_SECRET:}") String secret,
            @Value("${EVOLUTION_TEST_ALLOWED_PHONES:}") String allowed) {
        this.evolution = evolution;
        this.redis = redis;
        this.enabled = enabled;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.allowedPhones = Arrays.stream(allowed.split(",")).map(String::trim)
                .filter(p -> !p.isEmpty()).map(AdminWhatsAppOtpService::normalize)
                .filter(p -> p != null).collect(Collectors.toUnmodifiableSet());
    }

    public boolean configured() {
        return evolution.configured() && secret.length >= 32 && !allowedPhones.isEmpty();
    }

    public Status status() {
        String state = !enabled ? "disabled" : !configured() ? "unconfigured" : evolution.state();
        return new Status(enabled, configured(), evolution.instanceName(), state, allowedPhones.size());
    }

    public EvolutionWhatsAppClient.Pairing pair(UUID admin) {
        requireReady();
        Boolean acquired = redis.opsForValue().setIfAbsent(PREFIX + "pair", "1", Duration.ofSeconds(10));
        if (acquired == null) throw new WhatsAppTestException(HttpStatus.SERVICE_UNAVAILABLE, "OTP storage unavailable.");
        if (!acquired) throw new WhatsAppTestException(HttpStatus.TOO_MANY_REQUESTS,
                "Wait 10 seconds before requesting a new QR.");
        EvolutionWhatsAppClient.Pairing pairing = evolution.pair();
        log.info("WhatsApp admin test pairing requested admin={} state={}", admin, pairing.state());
        return pairing;
    }

    public Sent send(UUID admin, String rawPhone) {
        requireReady();
        String phone = allowedPhone(rawPhone);
        String id = UUID.randomUUID().toString();
        List<String> keys = keys(phone);
        if (execution(RESERVE, keys, id, String.valueOf(COOLDOWN)) != 1) {
            throw new WhatsAppTestException(HttpStatus.TOO_MANY_REQUESTS, "Wait 60 seconds between test messages.");
        }
        if (execution(DAILY, List.of(PREFIX + "admin-limit:" + admin)) > 20
                || execution(DAILY, List.of(PREFIX + "global-limit")) > 40) {
            throw new WhatsAppTestException(HttpStatus.TOO_MANY_REQUESTS, "Daily admin test limit reached.");
        }
        if (!"open".equals(evolution.state())) throw new WhatsAppTestException(HttpStatus.CONFLICT,
                "WhatsApp sender is not connected. Connect it before sending a test.");
        String otp = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        try {
            evolution.sendOtp(phone, otp); // No automatic retries: upstream may receive a timed-out send.
            if (execution(COMMIT, keys, id, admin.toString(), digest(phone, admin, id, otp),
                    String.valueOf(EXPIRY)) != 1) {
                throw new WhatsAppTestException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Test expired before it could be stored. Wait before requesting a new code.");
            }
        } catch (RuntimeException ex) {
            log.info("WhatsApp admin test not confirmed admin={} recipient={}", admin, mask(phone));
            throw ex;
        }
        log.info("WhatsApp admin test submitted admin={} recipient={}", admin, mask(phone));
        return new Sent(id, mask(phone), "SUBMITTED", EXPIRY, COOLDOWN);
    }

    public Verified verify(UUID admin, String rawPhone, String challengeId, String otp) {
        requireReady();
        String phone = allowedPhone(rawPhone);
        if (challengeId == null || !challengeId.matches("[0-9a-f-]{36}") || otp == null || !otp.matches("[0-9]{6}")) {
            throw new WhatsAppTestException(HttpStatus.BAD_REQUEST, "Provide the test challenge and six-digit code.");
        }
        long result = execution(VERIFY, List.of(keys(phone).get(1)), challengeId, admin.toString(),
                digest(phone, admin, challengeId, otp), String.valueOf(MAX_ATTEMPTS));
        if (result == 1) {
            log.info("WhatsApp admin test verified admin={} recipient={}", admin, mask(phone));
            return new Verified(true, "VERIFIED");
        }
        log.info("WhatsApp admin test verification rejected admin={} recipient={}", admin, mask(phone));
        if (result == -2) throw new WhatsAppTestException(HttpStatus.TOO_MANY_REQUESTS,
                "Five incorrect attempts. Request a new test code.");
        if (result == -1) throw new WhatsAppTestException(HttpStatus.BAD_REQUEST, "Incorrect test code.");
        throw new WhatsAppTestException(HttpStatus.BAD_REQUEST, "Test code expired, already used, or unavailable. Request a new code.");
    }

    private long execution(DefaultRedisScript<Long> script, List<String> keys, String... args) {
        Long result = redis.execute(script, keys, (Object[]) args);
        if (result == null) throw new WhatsAppTestException(HttpStatus.SERVICE_UNAVAILABLE,
                "OTP storage is unavailable. No test result has been confirmed.");
        return result;
    }

    private void requireReady() {
        if (!enabled) throw new WhatsAppTestException(HttpStatus.SERVICE_UNAVAILABLE, "Admin WhatsApp testing is disabled.");
        if (!configured()) throw new WhatsAppTestException(HttpStatus.SERVICE_UNAVAILABLE,
                "Set the Evolution URL, key, OTP secret and test-number allowlist on the server.");
    }

    private String allowedPhone(String raw) {
        String phone = normalize(raw);
        if (phone == null) throw new WhatsAppTestException(HttpStatus.BAD_REQUEST, "Enter a valid Indian mobile number.");
        if (!allowedPhones.contains(phone)) throw new WhatsAppTestException(HttpStatus.FORBIDDEN,
                "This number is not on the server's test-number allowlist.");
        return phone;
    }

    static String normalize(String raw) {
        if (raw == null) return null;
        String phone = raw.trim().replaceAll("[ +()-]", "");
        if (phone.matches("[6-9][0-9]{9}")) phone = "91" + phone;
        return phone.matches("91[6-9][0-9]{9}") ? phone : null;
    }

    static String mask(String phone) { return "+91 ••••••" + phone.substring(phone.length() - 4); }

    private List<String> keys(String phone) {
        String tag = "{" + hmac("recipient:" + phone) + "}";
        return List.of(PREFIX + tag + ":cooldown", PREFIX + tag + ":challenge");
    }

    private String digest(String phone, UUID admin, String id, String otp) {
        return hmac("otp:" + phone + ":" + admin + ":" + id + ":" + otp);
    }

    private String hmac(String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("OTP cryptographic service unavailable");
        }
    }

    public record Status(boolean enabled, boolean configured, String instanceName, String state, int allowedTestNumbers) {}
    public record Sent(String challengeId, String recipient, String status, int expiresInSeconds, int resendAfterSeconds) {}
    public record Verified(boolean verified, String status) {}
}
