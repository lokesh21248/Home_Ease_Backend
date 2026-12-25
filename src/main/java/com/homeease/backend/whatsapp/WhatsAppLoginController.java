package com.homeease.backend.whatsapp;

import com.homeease.backend.dto.AuthDto.ApiResponse;
import com.homeease.backend.dto.AuthDto.AuthTokenResponse;
import com.homeease.backend.service.AuthService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping({"/api/v1/auth/whatsapp", "/api/auth/whatsapp"})
public class WhatsAppLoginController {
    private final WhatsAppLoginService login;
    private final AuthService accounts;
    public WhatsAppLoginController(WhatsAppLoginService login, AuthService accounts) {
        this.login = login;
        this.accounts = accounts;
    }
    @GetMapping("/status")
    public Map<String, Boolean> status() { return Map.of("available", login.available()); }
    @PostMapping("/send")
    public WhatsAppLoginService.Sent send(@Valid @RequestBody SendRequest request) {
        return login.send(request.phoneNumber(), request.consent());
    }
    @PostMapping("/verify")
    public ApiResponse<AuthTokenResponse> verify(@Valid @RequestBody VerifyRequest request) {
        String phone = login.verify(request.phoneNumber(), request.otpId(), request.otpCode());
        return ApiResponse.<AuthTokenResponse>builder().status("SUCCESS")
                .data(accounts.completeVerifiedPhone(phone)).build();
    }
    public record SendRequest(@NotBlank @Size(max = 25) String phoneNumber, boolean consent) {}
    public record VerifyRequest(@NotBlank @Size(max = 25) String phoneNumber,
                                @NotBlank @Size(max = 36) String otpId,
                                @NotBlank @Size(min = 6, max = 6) String otpCode) {}
}
