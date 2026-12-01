package com.homeease.backend.controller;

import com.homeease.backend.dto.AuthDto.AuthTokenResponse;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.UserRepository;
import com.homeease.backend.security.JwtService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping({"/api/v1/auth", "/api/auth"})
public class GuestSessionController {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DefaultRedisScript<Long> LIMIT = new DefaultRedisScript<>(
            "local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('EXPIRE',KEYS[1],3600) end; return n", Long.class);
    private final UserRepository users;
    private final JwtService jwt;
    private final RedisTemplate<String,String> redis;
    private final boolean enabled;

    /** No production profile: the switch is {@code enabled} alone. Used by tests that build the controller. */
    GuestSessionController(UserRepository users, JwtService jwt, RedisTemplate<String,String> redis, boolean enabled) {
        this(users, jwt, redis, new org.springframework.core.env.StandardEnvironment(), enabled, false);
    }

    @Autowired
    public GuestSessionController(UserRepository users, JwtService jwt, RedisTemplate<String,String> redis,
                                  org.springframework.core.env.Environment environment,
                                  @Value("${homeease.auth.guest-booking-enabled:false}") boolean enabled,
                                  @Value("${homeease.auth.guest-booking-allow-in-production:false}") boolean allowInProduction) {
        this.users = users;
        this.jwt = jwt;
        this.redis = redis;
        this.enabled = com.homeease.backend.guest.GuestBookingSwitch.isOn(environment, enabled, allowInProduction);
    }

    @PostMapping("/guest-session")
    public ResponseEntity<?> create(HttpServletRequest request) {
        if (!enabled) return ResponseEntity.status(503).body(Map.of(
                "code","GUEST_BOOKING_DISABLED","message","Guest booking is not enabled."));
        Long count;
        try {
            // Use the server-resolved remote address, not a client-supplied forwarding header.
            count = redis.execute(LIMIT, List.of("auth:guest:create:" + request.getRemoteAddr()));
        } catch (RuntimeException ex) {
            return unavailable();
        }
        if (count == null) return unavailable();
        if (count > 20) return ResponseEntity.status(429).body(Map.of(
                "code","GUEST_RATE_LIMITED","message","Too many guest sessions. Try again later."));

        // A new anonymous identity only. Never look up a real account by an unverified number.
        // The opaque marker fits the existing unique 20-character phone_number column.
        byte[] entropy = new byte[12];
        RANDOM.nextBytes(entropy);
        String marker = "g:" + Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        User guest = users.save(User.builder().role(UserRole.CUSTOMER)
                .fullName("Guest Customer").phoneNumber(marker).build());
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(AuthTokenResponse.builder().userId(guest.getUserId().toString())
                        .token(jwt.generateToken(guest)).role(UserRole.CUSTOMER)
                        .fullName(guest.getFullName()).phoneNumber(marker).isVerified(false).build());
    }

    private ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).body(Map.of("code","GUEST_UNAVAILABLE",
                "message","Guest booking is temporarily unavailable. Try again later."));
    }
}
