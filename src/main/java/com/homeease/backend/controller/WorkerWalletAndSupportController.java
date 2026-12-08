package com.homeease.backend.controller;

import com.homeease.backend.dto.AuthDto.ApiResponse;
import com.homeease.backend.dto.WorkerDto.*;
import com.homeease.backend.security.SecurityUtils;
import com.homeease.backend.service.WorkerWalletAndSupportService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping({"/api/v1", "/api"})
@CrossOrigin(origins = "*")
public class WorkerWalletAndSupportController {

    private final WorkerWalletAndSupportService walletAndSupportService;

    public WorkerWalletAndSupportController(WorkerWalletAndSupportService walletAndSupportService) {
        this.walletAndSupportService = walletAndSupportService;
    }

    @GetMapping({"/workers/wallet", "/wallet/balance"})
    public ResponseEntity<ApiResponse<WalletSummaryResponse>> getWalletSummary(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        return ResponseEntity.ok(ApiResponse.<WalletSummaryResponse>builder()
                .status("SUCCESS")
                .data(walletAndSupportService.getWalletSummary(userId))
                .build());
    }

    @GetMapping({"/workers/wallet/transactions", "/wallet/transactions"})
    public ResponseEntity<ApiResponse<List<WalletTransactionItem>>> getWalletTransactions(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        return ResponseEntity.ok(ApiResponse.<List<WalletTransactionItem>>builder()
                .status("SUCCESS")
                .data(walletAndSupportService.getWalletTransactions(userId))
                .build());
    }

    @PostMapping({"/workers/wallet/withdraw", "/wallet/payout"})
    public ResponseEntity<ApiResponse<WalletWithdrawResponse>> requestWithdrawal(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @Valid @RequestBody WalletWithdrawRequest request) {
        UUID directId = request != null && request.getUserId() != null ? request.getUserId() : queryUserId;
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(directId, headerUserId);
        WalletWithdrawResponse resp = walletAndSupportService.requestWithdrawal(userId, request);
        return ResponseEntity.ok(ApiResponse.<WalletWithdrawResponse>builder()
                .status("SUCCESS")
                .message(resp.getMessage())
                .data(resp)
                .build());
    }

    @GetMapping({"/workers/notifications", "/notifications"})
    public ResponseEntity<ApiResponse<List<WorkerNotificationDto>>> getNotifications(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        return ResponseEntity.ok(ApiResponse.<List<WorkerNotificationDto>>builder()
                .status("SUCCESS")
                .data(walletAndSupportService.getWorkerNotifications(userId))
                .build());
    }

    @PostMapping({"/workers/notifications/{id}/read", "/notifications/{id}/read"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> markNotificationRead(
            @PathVariable("id") UUID notificationId,
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        walletAndSupportService.markNotificationRead(userId, notificationId);
        return ResponseEntity.ok(ApiResponse.<Map<String, Object>>builder()
                .status("SUCCESS")
                .data(Map.of("notificationId", notificationId.toString(), "isRead", true))
                .build());
    }

    @PostMapping({"/workers/notifications/read-all", "/notifications/read-all"})
    public ResponseEntity<ApiResponse<Map<String, Object>>> markAllNotificationsRead(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        int count = walletAndSupportService.markAllNotificationsRead(userId);
        return ResponseEntity.ok(ApiResponse.<Map<String, Object>>builder()
                .status("SUCCESS")
                .data(Map.of("updatedCount", count))
                .build());
    }

    @GetMapping("/workers/preferences")
    public ResponseEntity<ApiResponse<WorkerPreferencesDto>> getPreferences(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        return ResponseEntity.ok(ApiResponse.<WorkerPreferencesDto>builder()
                .status("SUCCESS")
                .data(walletAndSupportService.getPreferences(userId))
                .build());
    }

    @RequestMapping(value = "/workers/preferences", method = {RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.POST})
    public ResponseEntity<ApiResponse<WorkerPreferencesDto>> updatePreferences(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestBody WorkerPreferencesDto request) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        return ResponseEntity.ok(ApiResponse.<WorkerPreferencesDto>builder()
                .status("SUCCESS")
                .message("Preferences saved.")
                .data(walletAndSupportService.updatePreferences(userId, request))
                .build());
    }

    @GetMapping({"/workers/reviews", "/reviews/worker"})
    public ResponseEntity<ApiResponse<WorkerReviewsResponse>> getWorkerReviews(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        return ResponseEntity.ok(ApiResponse.<WorkerReviewsResponse>builder()
                .status("SUCCESS")
                .data(walletAndSupportService.getWorkerReviews(userId))
                .build());
    }

    @GetMapping({"/workers/support/tickets", "/support/tickets"})
    public ResponseEntity<ApiResponse<List<SupportTicketResponse>>> getSupportTickets(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        return ResponseEntity.ok(ApiResponse.<List<SupportTicketResponse>>builder()
                .status("SUCCESS")
                .data(walletAndSupportService.getSupportTickets(userId))
                .build());
    }

    @PostMapping({"/workers/support/tickets", "/support/tickets"})
    public ResponseEntity<ApiResponse<SupportTicketResponse>> createSupportTicket(
            @RequestParam(value = "userId", required = false) UUID queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @Valid @RequestBody CreateSupportTicketRequest request) {
        UUID userId = SecurityUtils.resolveAuthenticatedUserId(queryUserId, headerUserId);
        return ResponseEntity.ok(ApiResponse.<SupportTicketResponse>builder()
                .status("SUCCESS")
                .message("Support ticket submitted.")
                .data(walletAndSupportService.createSupportTicket(userId, request))
                .build());
    }
}
