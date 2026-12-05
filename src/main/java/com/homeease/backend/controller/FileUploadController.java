package com.homeease.backend.controller;

import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.security.SecurityUtils;
import com.homeease.backend.service.StorageService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/upload")
@CrossOrigin(origins = "*")
public class FileUploadController {

    private final StorageService storageService;
    private final WorkerRepository workerRepository;
    private final BookingRepository bookingRepository;

    public FileUploadController(StorageService storageService) {
        this(storageService, null, null);
    }

    @Autowired
    public FileUploadController(StorageService storageService,
                                @Autowired(required = false) WorkerRepository workerRepository,
                                @Autowired(required = false) BookingRepository bookingRepository) {
        this.storageService = storageService;
        this.workerRepository = workerRepository;
        this.bookingRepository = bookingRepository;
    }

    private Map<String, Object> formatUploadResponse(String url, String bucket) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "SUCCESS");
        body.put("url", url);
        body.put("bucket", bucket);
        body.put("data", Map.of("url", url, "bucket", bucket));
        return body;
    }

    @PostMapping(value = "/service-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> uploadServiceImage(@RequestParam("file") MultipartFile file) {
        String url = storageService.uploadServiceImage(file);
        return ResponseEntity.ok(formatUploadResponse(url, storageService.getServicesBucket()));
    }

    @PostMapping(value = "/sub-service-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> uploadSubServiceImage(@RequestParam("file") MultipartFile file) {
        String url = storageService.uploadSubServiceImage(file);
        return ResponseEntity.ok(formatUploadResponse(url, storageService.getSubServicesBucket()));
    }

    @PostMapping(value = "/explore-service-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> uploadExploreServiceImage(@RequestParam("file") MultipartFile file) {
        String url = storageService.uploadExploreServiceImage(file);
        return ResponseEntity.ok(formatUploadResponse(url, storageService.getServicesBucket()));
    }

    @PostMapping(value = "/banner-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Map<String, Object>> uploadBannerImage(@RequestParam("file") MultipartFile file) {
        String url = storageService.uploadBannerImage(file);
        return ResponseEntity.ok(formatUploadResponse(url, storageService.getBannersBucket()));
    }

    @PostMapping(value = "/worker-profile/{workerId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadWorkerProfilePhoto(
            @PathVariable("workerId") UUID workerId,
            @RequestParam("file") MultipartFile file) {
        assertWorkerOwnerOrAdmin(workerId);
        String url = storageService.uploadWorkerProfilePhoto(workerId, file);
        return ResponseEntity.ok(formatUploadResponse(url, storageService.getWorkerProfileBucket()));
    }

    @PostMapping(value = "/worker-kyc/pan/{workerId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadWorkerPan(
            @PathVariable("workerId") UUID workerId,
            @RequestParam("file") MultipartFile file) {
        assertWorkerOwnerOrAdmin(workerId);
        String url = storageService.uploadWorkerPanDoc(workerId, file);
        return ResponseEntity.ok(formatUploadResponse(url, storageService.getWorkerKycBucket()));
    }

    @PostMapping(value = "/worker-kyc/aadhaar/{workerId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadWorkerAadhaar(
            @PathVariable("workerId") UUID workerId,
            @RequestParam("file") MultipartFile file) {
        assertWorkerOwnerOrAdmin(workerId);
        String url = storageService.uploadWorkerAadhaarDoc(workerId, file);
        return ResponseEntity.ok(formatUploadResponse(url, storageService.getWorkerKycBucket()));
    }

    /**
     * Private KYC Document Access Gate:
     * Accessible strictly to the owning worker or an authenticated ADMIN.
     */
    @GetMapping("/worker-kyc/files/{workerId}/{docType}/{fileName}")
    public ResponseEntity<byte[]> getPrivateWorkerKycDocument(
            @PathVariable("workerId") UUID workerId,
            @PathVariable("docType") String docType,
            @PathVariable("fileName") String fileName) {
        assertWorkerOwnerOrAdmin(workerId);
        StorageService.StoredDocumentPayload payload = storageService.readPrivateKycDocument(workerId, docType, fileName);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore().mustRevalidate())
                .header(HttpHeaders.PRAGMA, "no-cache")
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + payload.fileName() + "\"")
                .contentType(MediaType.parseMediaType(payload.contentType()))
                .body(payload.bytes());
    }

    @GetMapping("/assets/**")
    public ResponseEntity<byte[]> getLocalAsset(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String marker = "/api/v1/upload/assets/";
        int idx = uri.indexOf(marker);
        if (idx < 0) {
            throw new ResourceNotFoundException("Asset not found.");
        }
        String relativePath = uri.substring(idx + marker.length());
        StorageService.StoredDocumentPayload payload = storageService.readLocalPublicAsset(relativePath);
        return ResponseEntity.ok()
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(payload.contentType()))
                .body(payload.bytes());
    }

    @PostMapping(value = "/job-proof/{bookingId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadJobProof(
            @PathVariable("bookingId") UUID bookingId,
            @RequestParam(value = "type", required = false, defaultValue = "completion") String type,
            @RequestParam("file") MultipartFile file) {
        assertBookingAssignedWorkerOrAdmin(bookingId);
        String url = storageService.uploadJobProofPhoto(bookingId, type, file);
        return ResponseEntity.ok(formatUploadResponse(url, storageService.getServicesBucket()));
    }

    private void assertWorkerOwnerOrAdmin(UUID targetWorkerOrUserId) {
        if (isCallerAdmin()) {
            return;
        }
        UUID callerUserId = resolveCallerUserIdOrDeny();
        if (callerUserId.equals(targetWorkerOrUserId)) {
            return;
        }
        if (workerRepository != null) {
            Optional<Worker> workerOpt = workerRepository.findById(targetWorkerOrUserId);
            if (workerOpt.isPresent() && workerOpt.get().getUser() != null
                    && callerUserId.equals(workerOpt.get().getUser().getUserId())) {
                return;
            }
        }
        throw new AccessDeniedException("Forbidden: KYC and profile files are private to the owning partner and administrators.");
    }

    private void assertBookingAssignedWorkerOrAdmin(UUID bookingId) {
        if (isCallerAdmin()) {
            return;
        }
        UUID callerUserId = resolveCallerUserIdOrDeny();
        if (bookingRepository == null) {
            return;
        }
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found: " + bookingId));
        boolean assigned = booking.getWorker() != null && (
                callerUserId.equals(booking.getWorker().getWorkerId())
                        || (booking.getWorker().getUser() != null
                        && callerUserId.equals(booking.getWorker().getUser().getUserId()))
        );
        if (!assigned) {
            throw new AccessDeniedException("Forbidden: Only the assigned partner or an administrator may upload job proof.");
        }
    }

    private boolean isCallerAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        for (GrantedAuthority authority : auth.getAuthorities()) {
            if ("ROLE_ADMIN".equalsIgnoreCase(authority.getAuthority())) {
                return true;
            }
        }
        return false;
    }

    private UUID resolveCallerUserIdOrDeny() {
        try {
            return SecurityUtils.resolveAuthenticatedUserId(null, null);
        } catch (Exception e) {
            throw new AccessDeniedException("Authentication is required to access partner documents.");
        }
    }
}
