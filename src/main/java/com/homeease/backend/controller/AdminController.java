package com.homeease.backend.controller;

import com.homeease.backend.dto.AdminDto.*;
import com.homeease.backend.dto.AdminServiceManagementDto.*;
import com.homeease.backend.dto.CatalogDto.AdminDashboardStats;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.ServiceStatus;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.service.AdminService;
import com.homeease.backend.service.CatalogService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin")
@PreAuthorize("hasRole('ADMIN')")
public class AdminController {

    private final AdminService adminService;
    private final CatalogService catalogService;

    public AdminController(AdminService adminService, CatalogService catalogService) {
        this.adminService = adminService;
        this.catalogService = catalogService;
    }

    // --- 1. Dashboard & Analytics APIs ---
    @GetMapping("/dashboard/stats")
    public ResponseEntity<AdminDashboardStats> getDashboardStats() {
        return ResponseEntity.ok(adminService.getDashboardStats());
    }

    // --- 2. Payments Management APIs ---
    @GetMapping("/payments")
    public ResponseEntity<List<PaymentResponse>> getAllPayments() {
        return ResponseEntity.ok(adminService.getAllPayments());
    }

    @GetMapping("/payments/{id}")
    public ResponseEntity<PaymentResponse> getPaymentById(@PathVariable("id") UUID paymentId) {
        return ResponseEntity.ok(adminService.getPaymentById(paymentId));
    }

    @PatchMapping("/payments/{id}/status")
    public ResponseEntity<PaymentResponse> updatePaymentStatus(
            @PathVariable("id") UUID paymentId,
            @Valid @RequestBody PaymentStatusUpdateRequest request) {
        return ResponseEntity.ok(adminService.updatePaymentStatus(paymentId, request.getStatus()));
    }

    // --- 3. Banner Management APIs ---
    @GetMapping("/banners")
    public ResponseEntity<List<Banner>> getAllBannersForAdmin(
            @RequestParam(name = "activeOnly", required = false, defaultValue = "false") boolean activeOnly) {
        return ResponseEntity.ok(activeOnly ? catalogService.getActiveBanners() : catalogService.getAllBannersForAdmin());
    }

    @GetMapping("/banners/{id}")
    public ResponseEntity<Banner> getBannerById(@PathVariable("id") UUID bannerId) {
        return ResponseEntity.ok(catalogService.getBannerById(bannerId));
    }

    @PostMapping("/banners")
    public ResponseEntity<Banner> createBanner(@Valid @RequestBody BannerRequest request) {
        return ResponseEntity.ok(catalogService.createBanner(request));
    }

    @PatchMapping("/banners/{id}")
    public ResponseEntity<Banner> patchBanner(
            @PathVariable("id") UUID bannerId,
            @RequestBody BannerPatchRequest request) {
        return ResponseEntity.ok(catalogService.patchBanner(bannerId, request));
    }

    @DeleteMapping("/banners/{id}")
    public ResponseEntity<String> deleteBanner(
            @PathVariable("id") UUID bannerId,
            @RequestParam(name = "hard", required = false, defaultValue = "false") boolean hard) {
        catalogService.deleteBanner(bannerId, hard);
        return ResponseEntity.ok(hard ? "Banner permanently deleted from database." : "Banner soft-deleted successfully.");
    }

    // --- 4. Coupon Management APIs ---
    @GetMapping("/coupons")
    public ResponseEntity<List<Coupon>> getAllCouponsForAdmin(
            @RequestParam(name = "activeOnly", required = false, defaultValue = "false") boolean activeOnly) {
        return ResponseEntity.ok(activeOnly ? catalogService.getActiveCoupons() : catalogService.getAllCouponsForAdmin());
    }

    @PostMapping("/coupons")
    public ResponseEntity<Coupon> createCoupon(@Valid @RequestBody CouponRequest request) {
        return ResponseEntity.ok(catalogService.createCoupon(request));
    }

    @PatchMapping("/coupons/{id}")
    public ResponseEntity<Coupon> patchCoupon(
            @PathVariable("id") UUID couponId,
            @RequestBody CouponPatchRequest request) {
        return ResponseEntity.ok(catalogService.patchCoupon(couponId, request));
    }

    @DeleteMapping("/coupons/{id}")
    public ResponseEntity<String> deleteCoupon(
            @PathVariable("id") UUID couponId,
            @RequestParam(name = "hard", required = false, defaultValue = "false") boolean hard) {
        catalogService.deleteCoupon(couponId, hard);
        return ResponseEntity.ok(hard ? "Coupon permanently deleted from database." : "Coupon soft-deleted successfully.");
    }

    // --- 5. Live Location Tracking APIs ---
    @GetMapping("/locations/live-map")
    public ResponseEntity<LiveMapOverviewResponse> getLiveMapOverview() {
        return ResponseEntity.ok(adminService.getLiveMapOverview());
    }

    // --- 6. Notification Dispatch & Scheduling APIs ---
    @PostMapping("/notifications/instant")
    public ResponseEntity<String> sendInstantNotification(@Valid @RequestBody InstantNotificationRequest request) {
        return ResponseEntity.ok(adminService.sendInstantNotification(request));
    }

    @PostMapping("/notifications/schedule")
    public ResponseEntity<NotificationResponse> scheduleNotification(@Valid @RequestBody ScheduledNotificationRequest request) {
        return ResponseEntity.ok(adminService.scheduleNotification(request));
    }

    @GetMapping("/notifications")
    public ResponseEntity<List<NotificationResponse>> getAllNotifications() {
        return ResponseEntity.ok(adminService.getAllNotifications());
    }

    // --- 7. Worker Partner Governance APIs ---
    @GetMapping("/workers")
    public ResponseEntity<List<Worker>> getAllWorkers() {
        return ResponseEntity.ok(adminService.getAllWorkers());
    }

    @GetMapping("/workers/{id}")
    public ResponseEntity<Worker> getWorkerById(@PathVariable("id") UUID workerId) {
        return ResponseEntity.ok(adminService.getWorkerById(workerId));
    }

    @PutMapping("/workers/{id}/verify-kyc")
    public ResponseEntity<Worker> verifyWorkerKyc(@PathVariable("id") UUID workerId) {
        return ResponseEntity.ok(adminService.verifyWorkerKyc(workerId));
    }

    @PutMapping("/workers/{id}/reject-kyc")
    public ResponseEntity<Worker> rejectWorkerKyc(
            @PathVariable("id") UUID workerId,
            @RequestParam(value = "reason", required = false) String reason) {
        return ResponseEntity.ok(adminService.rejectWorkerKyc(workerId, reason));
    }

    @PutMapping("/workers/{id}/block")
    public ResponseEntity<Worker> blockWorker(
            @PathVariable("id") UUID workerId,
            @RequestParam(value = "hours", required = false, defaultValue = "24") Integer hours) {
        return ResponseEntity.ok(adminService.blockWorker(workerId, hours));
    }

    @PutMapping("/workers/{id}/unblock")
    public ResponseEntity<Worker> unblockWorker(@PathVariable("id") UUID workerId) {
        return ResponseEntity.ok(adminService.unblockWorker(workerId));
    }

    @PutMapping("/workers/{id}/qualifications")
    public ResponseEntity<Worker> updateWorkerQualifications(
            @PathVariable("id") UUID workerId,
            @RequestParam(value = "workingPincodes", required = false) String workingPincodes) {
        return ResponseEntity.ok(adminService.updateWorkerQualifications(workerId, workingPincodes));
    }

    // --- 8. User / Customer Management APIs ---
    @GetMapping("/users")
    public ResponseEntity<List<UserResponse>> getAllUsers(
            @RequestParam(value = "role", required = false) UserRole role) {
        return ResponseEntity.ok(adminService.getAllUsers(role));
    }

    @GetMapping("/users/{id}")
    public ResponseEntity<UserResponse> getUserById(@PathVariable("id") UUID userId) {
        return ResponseEntity.ok(adminService.getUserById(userId));
    }

    @PatchMapping("/users/{id}/role")
    public ResponseEntity<UserResponse> updateUserRole(
            @PathVariable("id") UUID userId,
            @Valid @RequestBody UserRoleUpdateRequest request) {
        return ResponseEntity.ok(adminService.updateUserRole(userId, request.getRole()));
    }

    // --- 9. Canonical Bookable Services Management APIs ---
    @GetMapping("/services")
    public ResponseEntity<?> getAllServicesForAdmin(
            @RequestParam(value = "search", required = false) String search,
            @RequestParam(value = "active", required = false) Boolean active,
            @RequestParam(value = "featured", required = false) Boolean featured,
            @RequestParam(value = "status", required = false) ServiceStatus status,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size,
            @RequestParam(value = "paginated", required = false, defaultValue = "false") boolean paginated) {
        if (paginated || page != null || size != null || search != null || active != null || featured != null || status != null) {
            return ResponseEntity.ok(catalogService.getAdminServicesPaged(
                    search, active, featured, status,
                    page != null ? page : 0,
                    size != null ? size : 20));
        }
        return ResponseEntity.ok(catalogService.getAllBookableServicesForAdmin());
    }

    @PostMapping("/services")
    public ResponseEntity<BookableServiceAdminResponse> createService(
            @Valid @RequestBody UpsertBookableServiceRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(catalogService.createBookableService(request));
    }

    @GetMapping("/services/{serviceId}")
    public ResponseEntity<BookableServiceAdminResponse> getServiceByIdForAdmin(
            @PathVariable("serviceId") UUID serviceId) {
        return ResponseEntity.ok(catalogService.getBookableServiceForAdmin(serviceId));
    }

    @PutMapping("/services/{serviceId}")
    public ResponseEntity<BookableServiceAdminResponse> updateService(
            @PathVariable("serviceId") UUID serviceId,
            @Valid @RequestBody UpsertBookableServiceRequest request) {
        return ResponseEntity.ok(catalogService.updateBookableService(serviceId, request));
    }

    @PatchMapping("/services/{serviceId}/pricing")
    public ResponseEntity<BookableServiceAdminResponse> updateServicePricing(
            @PathVariable("serviceId") UUID serviceId,
            @Valid @RequestBody UpdateServicePricingRequest request) {
        return ResponseEntity.ok(catalogService.updateServicePricing(serviceId, request));
    }

    @PostMapping("/services/{serviceId}/publish")
    public ResponseEntity<BookableServiceAdminResponse> publishService(
            @PathVariable("serviceId") UUID serviceId) {
        return ResponseEntity.ok(catalogService.publishService(serviceId));
    }

    @PatchMapping("/services/{serviceId}/status")
    public ResponseEntity<BookableServiceAdminResponse> toggleServiceStatus(
            @PathVariable("serviceId") UUID serviceId,
            @Valid @RequestBody ToggleServiceStatusRequest request) {
        return ResponseEntity.ok(catalogService.toggleBookableServiceStatus(
                serviceId, Boolean.TRUE.equals(request.getIsActive())));
    }

    @GetMapping("/services/{serviceId}/pincodes")
    public ResponseEntity<List<String>> getServicePincodes(@PathVariable("serviceId") UUID serviceId) {
        return ResponseEntity.ok(catalogService.getServicePincodes(serviceId));
    }

    @PutMapping("/services/{serviceId}/pincodes")
    public ResponseEntity<BookableServiceAdminResponse> updateServicePincodes(
            @PathVariable("serviceId") UUID serviceId,
            @Valid @RequestBody UpdateServicePincodesRequest request) {
        return ResponseEntity.ok(catalogService.updateServicePincodes(serviceId, request));
    }

    @GetMapping("/services/{serviceId}/workers")
    public ResponseEntity<List<WorkerEligibilitySummary>> getServiceWorkers(
            @PathVariable("serviceId") UUID serviceId) {
        return ResponseEntity.ok(catalogService.getServiceWorkers(serviceId));
    }

    @PutMapping("/services/{serviceId}/workers")
    public ResponseEntity<List<WorkerEligibilitySummary>> assignWorkersToService(
            @PathVariable("serviceId") UUID serviceId,
            @Valid @RequestBody AssignWorkersToServiceRequest request) {
        return ResponseEntity.ok(catalogService.assignWorkersToService(serviceId, request.getWorkerIds()));
    }

    @PatchMapping("/services/{serviceId}/workers/{workerId}")
    public ResponseEntity<WorkerEligibilitySummary> decideWorkerEligibility(
            @PathVariable("serviceId") UUID serviceId,
            @PathVariable("workerId") UUID workerId,
            @Valid @RequestBody WorkerEligibilityDecisionRequest request) {
        return ResponseEntity.ok(catalogService.decideWorkerEligibility(serviceId, workerId, request));
    }

    @DeleteMapping("/services/{serviceId}")
    public ResponseEntity<Map<String, String>> deleteService(@PathVariable("serviceId") UUID serviceId) {
        String message = catalogService.safeDeleteOrDeactivateService(serviceId);
        return ResponseEntity.ok(Map.of("message", message));
    }

    @GetMapping("/catalog/migration-audit")
    public ResponseEntity<List<MigrationAuditResponse>> getCatalogMigrationAudit() {
        return ResponseEntity.ok(catalogService.getMigrationAudit());
    }

    // --- 10. Sub-Services Catalog Management APIs ---
    @GetMapping("/sub-services")
    public ResponseEntity<List<SubService>> getAllSubServicesForAdmin() {
        return ResponseEntity.ok(catalogService.getAllSubServicesForAdmin());
    }

    @PostMapping("/sub-services")
    public ResponseEntity<SubService> createSubService(@RequestBody SubService subService) {
        return ResponseEntity.ok(catalogService.createSubService(subService));
    }

    @PutMapping("/sub-services/{id}")
    public ResponseEntity<SubService> updateSubService(
            @PathVariable("id") UUID id,
            @RequestBody SubService subService) {
        return ResponseEntity.ok(catalogService.updateSubService(id, subService));
    }

    @DeleteMapping("/sub-services/{id}")
    public ResponseEntity<String> deleteSubService(
            @PathVariable("id") UUID id,
            @RequestParam(name = "hard", required = false, defaultValue = "false") boolean hard) {
        catalogService.deleteSubService(id, hard);
        return ResponseEntity.ok(hard ? "Sub-service item permanently deleted from database." : "Sub-service item soft-deleted successfully.");
    }
}
