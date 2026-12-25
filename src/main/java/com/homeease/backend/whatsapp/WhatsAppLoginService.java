package com.homeease.backend.whatsapp;

import com.homeease.backend.exception.InvalidOtpException;
import com.homeease.backend.service.AuthService.OtpApiException;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class WhatsAppLoginService {
    private static final String PREFIX = "homeease:auth:whatsapp:v1:";
    static final int TTL = 300, COOLDOWN = 60, ATTEMPTS = 5;
    static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
        if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
        local count = tonumber(redis.call('GET', KEYS[3]) or '0')
        if count >= 5 then return 0 end
        count = redis.call('INCR', KEYS[3])
        if count == 1 then redis.call('EXPIRE', KEYS[3], 3600) end
        redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
        redis.call('DEL', KEYS[2])
        return 1
        """, Long.class);
    static final DefaultRedisScript<Long> LIMIT = new DefaultRedisScript<>("""
        local count = tonumber(redis.call('GET', KEYS[1]) or '0')
        if count >= tonumber(ARGV[1]) then return 0 end
        count = redis.call('INCR', KEYS[1])
        if count == 1 then redis.call('EXPIRE', KEYS[1], ARGV[2]) end
        return 1
        """, Long.class);
    static final DefaultRedisScript<Long> COMMIT = new DefaultRedisScript<>("""
        if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
        redis.call('HSET', KEYS[2], 'id', ARGV[1], 'digest', ARGV[2], 'attempts', 0)
        redis.call('EXPIRE', KEYS[2], ARGV[3])
        return 1
        """, Long.class);
    static final DefaultRedisScript<Long> VERIFY = new DefaultRedisScript<>("""
        if redis.call('HGET', KEYS[1], 'id') ~= ARGV[1] then return 0 end
        local expected = redis.call('HGET', KEYS[1], 'digest')
        if not expected or #expected ~= 64 then return 0 end
        local diff = 0
        for i = 1, 64 do
          diff = bit.bor(diff, bit.bxor(string.byte(expected, i), string.byte(ARGV[2], i)))
        end
        if diff == 0 then redis.call('DEL', KEYS[1]); return 1 end
        local attempts = redis.call('HINCRBY', KEYS[1], 'attempts', 1)
        if attempts >= tonumber(ARGV[3]) then redis.call('DEL', KEYS[1]); return -2 end
        return -1
        """, Long.class);

    private final StringRedisTemplate redis;
    private final MetaWhatsAppClient provider;
    private final boolean enabled;
    private final byte[] key;
    private final int globalDailyLimit;
    private final SecureRandom random = new SecureRandom();

    public WhatsAppLoginService(StringRedisTemplate redis, MetaWhatsAppClient provider, Environment env) {
        this.redis = redis;
        this.provider = provider;
        this.enabled = env.getProperty("WHATSAPP_AUTH_ENABLED", Boolean.class, false);
        String secret = env.getProperty("WHATSAPP_AUTH_HMAC_SECRET", "");
        this.key = secret.matches("[0-9a-fA-F]{64}") ? HexFormat.of().parseHex(secret) : new byte[0];
        this.globalDailyLimit = env.getProperty("WHATSAPP_AUTH_DAILY_LIMIT", Integer.class, 500);
    }
    public boolean available() {
        return enabled && key.length == 32 && provider.configured() && globalDailyLimit > 0;
    }
    private void ready() { if (!available()) throw MetaWhatsAppClient.unavailable(); }
    static String normalize(String raw) {
        if (raw == null || raw.length() > 25) throw new IllegalArgumentException("Enter a valid Indian mobile number.");
        String p = raw.trim().replaceAll("[ ()-]", "");
        if (p.matches("[6-9][0-9]{9}")) p = "+91" + p;
        if (p.matches("91[6-9][0-9]{9}")) p = "+" + p;
        if (!p.matches("\\+91[6-9][0-9]{9}")) throw new IllegalArgumentException("Enter a valid Indian mobile number.");
        return p;
    }
    public Sent send(String raw, boolean consent) {
        ready();
        if (!consent) throw new IllegalArgumentException("Request consent to receive the WhatsApp code.");
        String phone = normalize(raw);
        String id = UUID.randomUUID().toString();
        List<String> keys = keys(phone);
        if (run(RESERVE, keys, id, String.valueOf(COOLDOWN)) != 1
                || run(LIMIT, List.of(PREFIX + "daily"), String.valueOf(globalDailyLimit), "86400") != 1) {
            throw new OtpApiException(429, "OTP_RATE_LIMITED", "Please wait before requesting another verification code.");
        }
        String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        provider.send(phone, code);
        if (run(COMMIT, keys.subList(0, 2), id, digest(phone, id, code), String.valueOf(TTL)) != 1)
            throw MetaWhatsAppClient.unavailable();
        return new Sent(id, "SUBMITTED", TTL, COOLDOWN);
    }
    public String verify(String raw, String id, String code) {
        ready();
        String phone = normalize(raw);
        if (id == null || !id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                || code == null || !code.matches("[0-9]{6}")) throw invalid();
        long result = run(VERIFY, List.of(keys(phone).get(1)), id, digest(phone, id, code), String.valueOf(ATTEMPTS));
        if (result == 1) return phone;
        if (result == -2) throw new OtpApiException(429, "OTP_RATE_LIMITED", "Too many incorrect attempts. Request a new code.");
        throw invalid();
    }
    private InvalidOtpException invalid() {
        return new InvalidOtpException("INVALID_OTP: The OTP code is invalid or has expired.");
    }
    private List<String> keys(String phone) {
        String tag = PREFIX + "{" + hmac("phone:" + phone) + "}";
        return List.of(tag + ":cooldown", tag + ":challenge", tag + ":hour");
    }
    private String digest(String phone, String id, String code) {
        return hmac("login:" + phone + ":" + id + ":" + code);
    }
    private String hmac(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) { throw MetaWhatsAppClient.unavailable(); }
    }
    private long run(DefaultRedisScript<Long> script, List<String> keys, String... args) {
        try {
            Long n = redis.execute(script, keys, (Object[]) args);
            if (n != null) return n;
        } catch (RuntimeException ignored) { /* fail closed; no sensitive fields in logs */ }
        throw MetaWhatsAppClient.unavailable();
    }
    public record Sent(String otpId, String status, int expiresInSeconds, int resendAfterSeconds) {}
}
