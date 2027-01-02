package com.homeease.backend.whatsapp;

import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.security.UserPrincipal;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping({"/api/v1/admin/whatsapp-otp", "/api/admin/whatsapp-otp"})
@PreAuthorize("hasRole('ADMIN')")
public class AdminWhatsAppOtpController {
    private final AdminWhatsAppOtpService service;

    public AdminWhatsAppOtpController(AdminWhatsAppOtpService service) { this.service = service; }

    @GetMapping("/status")
    public ResponseEntity<AdminWhatsAppOtpService.Status> status(@AuthenticationPrincipal UserPrincipal caller) {
        requireSignedAdmin(caller);
        return noStore(service.status());
    }

    @PostMapping("/connect")
    public ResponseEntity<EvolutionWhatsAppClient.Pairing> connect(@AuthenticationPrincipal UserPrincipal caller) {
        return noStore(service.pair(requireSignedAdmin(caller)));
    }

    @PostMapping("/send")
    public ResponseEntity<AdminWhatsAppOtpService.Sent> send(@AuthenticationPrincipal UserPrincipal caller,
                                                                @RequestBody SendRequest request) {
        return noStore(service.send(requireSignedAdmin(caller), request.phone()));
    }

    @PostMapping("/verify")
    public ResponseEntity<AdminWhatsAppOtpService.Verified> verify(@AuthenticationPrincipal UserPrincipal caller,
                                                                     @RequestBody VerifyRequest request) {
        return noStore(service.verify(requireSignedAdmin(caller), request.phone(), request.challengeId(), request.otp()));
    }

    // Existing legacy UUID auth and the tracking-specific emergency bypass must never authorize this module.
    static UUID requireSignedAdmin(UserPrincipal caller) {
        if (caller == null || !caller.isJwtVerified() || caller.getUserId() == null)
            throw new WhatsAppTestException(HttpStatus.UNAUTHORIZED, "A signed admin login is required.");
        if (caller.getRole() != UserRole.ADMIN)
            throw new WhatsAppTestException(HttpStatus.FORBIDDEN, "Admin access required.");
        return caller.getUserId();
    }

    @ExceptionHandler(WhatsAppTestException.class)
    public ResponseEntity<Map<String, String>> safeError(WhatsAppTestException ex) {
        return ResponseEntity.status(ex.status()).cacheControl(CacheControl.noStore()).body(Map.of("message", ex.getMessage()));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, String>> redisUnavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                .body(Map.of("message", "OTP storage unavailable; no success confirmed. Try again later."));
    }

    private static <T> ResponseEntity<T> noStore(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    public record SendRequest(String phone) {}
    public record VerifyRequest(String phone, String challengeId, String otp) {}
}
