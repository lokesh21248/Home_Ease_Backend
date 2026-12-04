package com.homeease.backend.service;

import com.homeease.backend.dto.AdminDto.*;
import com.homeease.backend.dto.AdminServiceManagementDto.*;
import com.homeease.backend.dto.CatalogDto.*;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.DiscountModel;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.repository.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class CatalogService {

    private final ServiceRepository serviceRepository;
    private final SubServiceRepository subServiceRepository;
    private final ServiceAddonRepository addonRepository;
    private final WorkerServiceLinkRepository workerServiceLinkRepository;
    private final CouponRepository couponRepository;
    private final BannerRepository bannerRepository;
    private final ServiceDefaultResolutionService resolutionService;
    private final BookingRepository bookingRepository;
    private final BookingServiceItemRepository bookingServiceItemRepository;
    private final CatalogMigrationAuditRepository catalogMigrationAuditRepository;
    @Autowired
    private ServiceFeatureRepository serviceFeatureRepository;

    public CatalogService(ServiceRepository serviceRepository,
                          SubServiceRepository subServiceRepository,
                          ServiceAddonRepository addonRepository,
                          WorkerServiceLinkRepository workerServiceLinkRepository,
                          CouponRepository couponRepository,
                          BannerRepository bannerRepository) {
        this.serviceRepository = serviceRepository;
        this.subServiceRepository = subServiceRepository;
        this.addonRepository = addonRepository;
        this.workerServiceLinkRepository = workerServiceLinkRepository;
        this.couponRepository = couponRepository;
        this.bannerRepository = bannerRepository;
        this.resolutionService = new ServiceDefaultResolutionService(serviceRepository, subServiceRepository);
        this.bookingRepository = null;
        this.bookingServiceItemRepository = null;
        this.catalogMigrationAuditRepository = null;
    }

    @Autowired
    public CatalogService(ServiceRepository serviceRepository,
                          SubServiceRepository subServiceRepository,
                          ServiceAddonRepository addonRepository,
                          WorkerServiceLinkRepository workerServiceLinkRepository,
                          CouponRepository couponRepository,
                          BannerRepository bannerRepository,
                          ServiceDefaultResolutionService resolutionService,
                          BookingRepository bookingRepository,
                          BookingServiceItemRepository bookingServiceItemRepository,
                          CatalogMigrationAuditRepository catalogMigrationAuditRepository) {
        this.serviceRepository = serviceRepository;
        this.subServiceRepository = subServiceRepository;
        this.addonRepository = addonRepository;
        this.workerServiceLinkRepository = workerServiceLinkRepository;
        this.couponRepository = couponRepository;
        this.bannerRepository = bannerRepository;
        this.resolutionService = resolutionService != null
                ? resolutionService
                : new ServiceDefaultResolutionService(serviceRepository, subServiceRepository);
        this.bookingRepository = bookingRepository;
        this.bookingServiceItemRepository = bookingServiceItemRepository;
        this.catalogMigrationAuditRepository = catalogMigrationAuditRepository;
    }

    @Transactional(readOnly = true)
    public List<ServiceResponse> getAllActiveServices() {
        return serviceRepository.findByIsActiveTrueOrderByDisplayOrderAscNameAsc().stream()
                .filter(this::isCustomerFacingService)
                .map(this::mapServiceToResponse)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<ServiceResponse> getFeaturedActiveServices() {
        return serviceRepository.findByIsActiveTrueAndIsFeaturedTrueOrderByDisplayOrderAscNameAsc().stream()
                .filter(this::isCustomerFacingService)
                .map(this::mapServiceToResponse)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public ServiceResponse getServiceBySlug(String slug) {
        ServiceEntity service = serviceRepository.findBySlugIgnoreCase(slug)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found with slug: " + slug));
        if (!Boolean.TRUE.equals(service.getIsActive())) {
            throw new ResourceNotFoundException("Service is not currently active: " + slug);
        }
        return mapServiceToResponse(service);
    }

    private boolean isCustomerFacingService(ServiceEntity service) {
        if (service == null || !Boolean.TRUE.equals(service.getIsActive())) {
            return false;
        }
        String name = service.getName();
        if (name == null || name.trim().isEmpty()) {
            return false;
        }
        String lower = name.toLowerCase();
        if (lower.contains("kafka") ||
            lower.contains("verification") ||
            lower.contains("test") ||
            lower.startsWith("dummy") ||
            lower.startsWith("temp")) {
            return false;
        }
        String imageUrl = service.getImageUrl();
        if (imageUrl != null && imageUrl.contains("example.com")) {
            return false;
        }
        return true;
    }

    @Transactional(readOnly = true)
    public ServiceResponse getServiceById(UUID serviceId) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new RuntimeException("Service vertical not found"));
        return mapServiceToResponse(service);
    }

    @Transactional(readOnly = true)
    public List<SubServiceResponse> getSubServicesByServiceId(UUID serviceId) {
        return subServiceRepository.findByService_ServiceIdAndIsActiveTrue(serviceId).stream()
                .map(this::mapSubServiceToResponse)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<Banner> getActiveBanners() {
        return bannerRepository.findByIsActiveTrue();
    }

    @Transactional(readOnly = true)
    public CouponValidateResponse validateCoupon(CouponValidateRequest request) {
        Coupon coupon = couponRepository.findByCodeAndIsActiveTrue(request.getCode())
                .orElse(null);

        if (coupon == null) {
            return CouponValidateResponse.builder()
                    .isValid(false)
                    .code(request.getCode())
                    .message("Coupon code is invalid or expired")
                    .calculatedDiscount(BigDecimal.ZERO)
                    .build();
        }

        Instant now = Instant.now();
        if (now.isBefore(coupon.getValidFrom()) || now.isAfter(coupon.getValidUntil())) {
            return CouponValidateResponse.builder()
                    .isValid(false)
                    .code(request.getCode())
                    .message("Coupon code is out of valid date range")
                    .calculatedDiscount(BigDecimal.ZERO)
                    .build();
        }

        if (coupon.getUsageLimit() != null && coupon.getTimesUsed() >= coupon.getUsageLimit()) {
            return CouponValidateResponse.builder()
                    .isValid(false)
                    .code(request.getCode())
                    .message("Coupon usage limit exceeded")
                    .calculatedDiscount(BigDecimal.ZERO)
                    .build();
        }

        if (request.getOrderValue().compareTo(coupon.getMinOrderValue()) < 0) {
            return CouponValidateResponse.builder()
                    .isValid(false)
                    .code(request.getCode())
                    .message("Minimum order value of ₹" + coupon.getMinOrderValue() + " required")
                    .calculatedDiscount(BigDecimal.ZERO)
                    .build();
        }

        BigDecimal discount = BigDecimal.ZERO;
        if (coupon.getDiscountType() == DiscountModel.PERCENTAGE) {
            discount = request.getOrderValue()
                    .multiply(coupon.getDiscountVal())
                    .divide(new BigDecimal("100"), 2, RoundingMode.HALF_UP);
            if (coupon.getMaxDiscountAmount() != null && discount.compareTo(coupon.getMaxDiscountAmount()) > 0) {
                discount = coupon.getMaxDiscountAmount();
            }
        } else {
            discount = coupon.getDiscountVal();
        }

        return CouponValidateResponse.builder()
                .isValid(true)
                .code(coupon.getCode())
                .discountType(coupon.getDiscountType())
                .discountVal(coupon.getDiscountVal())
                .calculatedDiscount(discount)
                .message("Coupon applied successfully!")
                .build();
    }

    @Transactional
    public ServiceEntity createService(ServiceEntity service) {
        if (service.getSlug() == null || service.getSlug().isBlank()) {
            service.setSlug(resolutionService.normalizeSlug(null, service.getName()));
        } else {
            service.setSlug(resolutionService.normalizeSlug(service.getSlug(), service.getName()));
        }
        resolutionService.validateUniqueSlug(service.getSlug(), null);
        if (service.getBasePrice() == null) {
            service.setBasePrice(service.getStartingPrice() != null ? service.getStartingPrice() : BigDecimal.ZERO);
        }
        if (service.getStartingPrice() == null) {
            service.setStartingPrice(service.getBasePrice());
        }
        if (service.getEstimatedMinutes() == null || service.getEstimatedMinutes() <= 0) {
            service.setEstimatedMinutes(60);
        }
        if (service.getPricingType() == null) {
            service.setPricingType(PricingModel.FIXED);
        }
        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        return saved;
    }

    @Transactional
    public ServiceEntity updateService(UUID serviceId, ServiceEntity details) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        if (details.getName() != null && !details.getName().isBlank()) {
            service.setName(details.getName().trim());
        }
        if (details.getSlug() != null && !details.getSlug().isBlank()) {
            String normalizedSlug = resolutionService.normalizeSlug(details.getSlug(), service.getName());
            resolutionService.validateUniqueSlug(normalizedSlug, serviceId);
            service.setSlug(normalizedSlug);
        }
        service.setDescription(details.getDescription());
        service.setSubtitle(details.getSubtitle());
        if (details.getImageUrl() != null) {
            service.setImageUrl(details.getImageUrl());
        }
        if (details.getBannerImage() != null) {
            service.setBannerImage(details.getBannerImage());
        }
        if (details.getBasePrice() != null) {
            service.setBasePrice(details.getBasePrice());
            service.setStartingPrice(details.getBasePrice());
        } else if (details.getStartingPrice() != null) {
            service.setStartingPrice(details.getStartingPrice());
            service.setBasePrice(details.getStartingPrice());
        }
        if (details.getEstimatedMinutes() != null && details.getEstimatedMinutes() > 0) {
            service.setEstimatedMinutes(details.getEstimatedMinutes());
        }
        if (details.getPricingType() != null) {
            service.setPricingType(details.getPricingType());
        }
        if (details.getIsActive() != null) {
            service.setIsActive(details.getIsActive());
        }
        if (details.getIsFeatured() != null) {
            service.setIsFeatured(details.getIsFeatured());
        }
        if (details.getDisplayOrder() != null) {
            service.setDisplayOrder(details.getDisplayOrder());
        }
        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        return saved;
    }

    @Transactional
    public void deleteService(UUID serviceId) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        service.setIsActive(false);
        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
    }

    @Transactional(readOnly = true)
    public List<BookableServiceAdminResponse> getAllBookableServicesForAdmin() {
        return serviceRepository.findAllByOrderByDisplayOrderAscCreatedAtDesc().stream()
                .map(this::mapServiceToAdminResponse)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public PagedServicesResponse getAdminServicesPaged(String search, Boolean isActive, Boolean isFeatured, int page, int size) {
        String cleanSearch = (search != null && !search.isBlank()) ? search.trim() : null;
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        Page<ServiceEntity> resultPage = serviceRepository.searchAdminServices(
                cleanSearch, isActive, isFeatured, PageRequest.of(safePage, safeSize));
        List<BookableServiceAdminResponse> items = resultPage.getContent().stream()
                .map(this::mapServiceToAdminResponse)
                .collect(Collectors.toList());
        return PagedServicesResponse.builder()
                .items(items)
                .page(safePage)
                .size(safeSize)
                .totalItems(resultPage.getTotalElements())
                .totalPages(resultPage.getTotalPages())
                .build();
    }

    @Transactional(readOnly = true)
    public BookableServiceAdminResponse getBookableServiceForAdmin(UUID serviceId) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        return mapServiceToAdminResponse(service);
    }

    @Transactional
    public BookableServiceAdminResponse createBookableService(UpsertBookableServiceRequest req) {
        if (req.getBasePrice() == null || req.getBasePrice().compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("Base price must be non-negative.");
        }
        if (req.getEstimatedMinutes() == null || req.getEstimatedMinutes() < 1) {
            throw new BadRequestException("Estimated duration must be at least 1 minute.");
        }
        String name = req.getName().trim();
        String slug = resolutionService.normalizeSlug(req.getSlug(), name);
        resolutionService.validateUniqueSlug(slug, null);

        String bookingTypesCsv = resolutionService.formatAndValidateBookingTypes(req.getBookingTypes(), "INSTANT,SCHEDULED");
        PricingModel pricingModel = req.getPricingType() != null ? req.getPricingType() : PricingModel.FIXED;
        String banner = (req.getBannerImageUrl() != null && !req.getBannerImageUrl().isBlank())
                ? req.getBannerImageUrl().trim()
                : req.getImageUrl().trim();

        ServiceEntity service = ServiceEntity.builder()
                .name(name)
                .slug(slug)
                .subtitle(req.getShortDescription())
                .description(req.getDescription())
                .imageUrl(req.getImageUrl().trim())
                .bannerImage(banner)
                .basePrice(req.getBasePrice())
                .startingPrice(req.getBasePrice())
                .estimatedMinutes(req.getEstimatedMinutes())
                .pricingType(pricingModel)
                .bookingTypes(bookingTypesCsv)
                .cancellationPolicy(req.getCancellationPolicy() != null && !req.getCancellationPolicy().isBlank()
                        ? req.getCancellationPolicy().trim()
                        : "Free cancellation up to 2 hours before scheduled slot.")
                .isActive(req.getIsActive() != null ? req.getIsActive() : true)
                .isFeatured(req.getIsFeatured() != null ? req.getIsFeatured() : false)
                .displayOrder(req.getDisplayOrder() != null ? req.getDisplayOrder() : 0)
                .build();

        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        syncTasks(saved, req.getTasks());
        serviceRepository.flush();
        return mapServiceToAdminResponse(saved);
    }

    @Transactional
    public BookableServiceAdminResponse updateBookableService(UUID serviceId, UpsertBookableServiceRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        if (req.getExpectedVersion() != null && !Objects.equals(req.getExpectedVersion(), service.getCatalogVersion())) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                    "Service was updated by another administrator. Reload before saving.");
        }
        if (req.getBasePrice() == null || req.getBasePrice().compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("Base price must be non-negative.");
        }
        if (req.getEstimatedMinutes() == null || req.getEstimatedMinutes() < 1) {
            throw new BadRequestException("Estimated duration must be at least 1 minute.");
        }
        String name = req.getName().trim();
        String slug = resolutionService.normalizeSlug(
                (req.getSlug() != null && !req.getSlug().isBlank()) ? req.getSlug() : service.getSlug(),
                name);
        resolutionService.validateUniqueSlug(slug, serviceId);

        String bookingTypesCsv = resolutionService.formatAndValidateBookingTypes(
                req.getBookingTypes(), service.getBookingTypes());
        PricingModel pricingModel = req.getPricingType() != null
                ? req.getPricingType()
                : (service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED);

        service.setName(name);
        service.setSlug(slug);
        service.setSubtitle(req.getShortDescription());
        service.setDescription(req.getDescription());
        service.setImageUrl(req.getImageUrl().trim());
        service.setBannerImage((req.getBannerImageUrl() != null && !req.getBannerImageUrl().isBlank())
                ? req.getBannerImageUrl().trim()
                : service.getBannerImage());
        service.setBasePrice(req.getBasePrice());
        service.setStartingPrice(req.getBasePrice());
        service.setEstimatedMinutes(req.getEstimatedMinutes());
        service.setPricingType(pricingModel);
        service.setBookingTypes(bookingTypesCsv);
        if (req.getCancellationPolicy() != null) {
            service.setCancellationPolicy(req.getCancellationPolicy().trim());
        }
        if (req.getIsActive() != null) {
            service.setIsActive(req.getIsActive());
        }
        if (req.getIsFeatured() != null) {
            service.setIsFeatured(req.getIsFeatured());
        }
        if (req.getDisplayOrder() != null) {
            service.setDisplayOrder(req.getDisplayOrder());
        }

        ServiceEntity saved = serviceRepository.save(service);
        // Atomically keep the single internal default sub-service aligned without altering historical booking snapshots.
        resolutionService.ensureAndSyncDefaultSubService(saved);
        syncTasks(saved, req.getTasks());
        // Force version increment even for task-only edits.
        saved.setUpdatedAt(Instant.now());
        serviceRepository.flush();
        return mapServiceToAdminResponse(saved);
    }

    @Transactional
    public BookableServiceAdminResponse toggleBookableServiceStatus(UUID serviceId, boolean isActive) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        service.setIsActive(isActive);
        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        return mapServiceToAdminResponse(saved);
    }

    @Transactional
    public String safeDeleteOrDeactivateService(UUID serviceId) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        boolean referencedByBookings =
                (bookingRepository != null && bookingRepository.existsByService_ServiceId(serviceId))
                || (bookingServiceItemRepository != null
                        && bookingServiceItemRepository.existsBySubService_Service_ServiceIdOrService_ServiceId(
                                serviceId, serviceId));
        service.setIsActive(false);
        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        if (referencedByBookings) {
            return "Service has historical bookings and cannot be permanently deleted. It has been deactivated instead.";
        }
        return "Service deactivated successfully.";
    }

    @Transactional(readOnly = true)
    public List<MigrationAuditResponse> getMigrationAudit() {
        if (catalogMigrationAuditRepository == null) {
            return Collections.emptyList();
        }
        return catalogMigrationAuditRepository.findAllByOrderByCreatedAtDesc().stream()
                .map(a -> MigrationAuditResponse.builder()
                        .auditId(a.getAuditId())
                        .sourceType(a.getSourceType())
                        .sourceId(a.getSourceId())
                        .canonicalServiceId(a.getCanonicalServiceId())
                        .defaultSubServiceId(a.getDefaultSubServiceId())
                        .actionTaken(a.getActionTaken())
                        .details(a.getDetails())
                        .createdAt(a.getCreatedAt())
                        .build())
                .collect(Collectors.toList());
    }

    @Transactional
    public SubService createSubService(SubService subService) {
        return subServiceRepository.save(subService);
    }

    @Transactional
    public SubService updateSubService(UUID subServiceId, SubService details) {
        SubService subService = subServiceRepository.findById(subServiceId)
                .orElseThrow(() -> new RuntimeException("Sub-service not found"));
        subService.setName(details.getName());
        subService.setBasePrice(details.getBasePrice());
        subService.setPricingType(details.getPricingType());
        subService.setUnitLabel(details.getUnitLabel());
        subService.setEstimatedMins(details.getEstimatedMins());
        subService.setImageUrl(details.getImageUrl());
        if (details.getIsActive() != null) {
            subService.setIsActive(details.getIsActive());
        }
        return subServiceRepository.save(subService);
    }

    @Transactional
    public void deleteSubService(UUID subServiceId) {
        deleteSubService(subServiceId, false);
    }

    @Transactional
    public void deleteSubService(UUID subServiceId, boolean hard) {
        SubService subService = subServiceRepository.findById(subServiceId)
                .orElseThrow(() -> new RuntimeException("Sub-service not found with ID: " + subServiceId));
        if (hard) {
            try {
                // Delete associated addons first
                addonRepository.deleteBySubServiceId(subServiceId);
                // Delete associated worker service qualifications
                workerServiceLinkRepository.deleteBySubServiceId(subServiceId);
                // Permanently delete the sub-service
                subServiceRepository.delete(subService);
            } catch (Exception e) {
                // If referenced by booking cart or service items, fallback to soft delete
                subService.setIsActive(false);
                subServiceRepository.save(subService);
                throw new RuntimeException("Sub-service is referenced in booking records and cannot be permanently purged. It has been deactivated and archived instead.");
            }
        } else {
            subService.setIsActive(false); // Soft delete
            subServiceRepository.save(subService);
        }
    }

    @Transactional(readOnly = true)
    public List<ServiceEntity> getAllServicesForAdmin() {
        return serviceRepository.findAll();
    }

    @Transactional(readOnly = true)
    public List<SubService> getAllSubServicesForAdmin() {
        return subServiceRepository.findAll();
    }

    // --- Admin Banner Management APIs ---
    @Transactional(readOnly = true)
    public List<Banner> getAllBannersForAdmin() {
        return bannerRepository.findAll();
    }

    @Transactional(readOnly = true)
    public Banner getBannerById(UUID bannerId) {
        return bannerRepository.findById(bannerId)
                .orElseThrow(() -> new RuntimeException("Banner not found with ID: " + bannerId));
    }

    @Transactional
    public Banner createBanner(BannerRequest request) {
        Banner banner = Banner.builder()
                .title(request.getTitle())
                .imageUrl(request.getImageUrl())
                .targetType(request.getTargetType())
                .targetId(request.getTargetId())
                .isActive(request.getIsActive() != null ? request.getIsActive() : true)
                .build();
        return bannerRepository.save(banner);
    }

    @Transactional
    public Banner patchBanner(UUID bannerId, BannerPatchRequest request) {
        Banner banner = bannerRepository.findById(bannerId)
                .orElseThrow(() -> new RuntimeException("Banner not found"));
        if (request.getTitle() != null) banner.setTitle(request.getTitle());
        if (request.getImageUrl() != null) banner.setImageUrl(request.getImageUrl());
        if (request.getTargetType() != null) banner.setTargetType(request.getTargetType());
        if (request.getTargetId() != null) banner.setTargetId(request.getTargetId());
        if (request.getIsActive() != null) banner.setIsActive(request.getIsActive());
        return bannerRepository.save(banner);
    }

    @Transactional
    public void deleteBanner(UUID bannerId) {
        deleteBanner(bannerId, false);
    }

    @Transactional
    public void deleteBanner(UUID bannerId, boolean hard) {
        Banner banner = bannerRepository.findById(bannerId)
                .orElseThrow(() -> new RuntimeException("Banner not found"));
        if (hard) {
            bannerRepository.delete(banner);
        } else {
            banner.setIsActive(false); // Soft delete
            bannerRepository.save(banner);
        }
    }

    // --- Admin Coupon Management APIs ---
    @Transactional(readOnly = true)
    public List<Coupon> getAllCouponsForAdmin() {
        return couponRepository.findAll();
    }

    @Transactional(readOnly = true)
    public List<Coupon> getActiveCoupons() {
        return couponRepository.findByIsActiveTrue();
    }

    @Transactional
    public Coupon createCoupon(CouponRequest request) {
        String upperCode = request.getCode().toUpperCase();
        Optional<Coupon> existingOpt = couponRepository.findByCode(upperCode);
        if (existingOpt.isPresent()) {
            Coupon existing = existingOpt.get();
            if (Boolean.TRUE.equals(existing.getIsActive())) {
                throw new RuntimeException("Coupon with code '" + upperCode + "' already exists and is active.");
            }
            // Reactivate previously soft-deleted coupon with new configuration
            existing.setDiscountType(request.getDiscountType());
            existing.setDiscountVal(request.getDiscountVal());
            existing.setMinOrderValue(request.getMinOrderValue() != null ? request.getMinOrderValue() : BigDecimal.ZERO);
            existing.setMaxDiscountAmount(request.getMaxDiscountAmount());
            existing.setValidFrom(request.getValidFrom());
            existing.setValidUntil(request.getValidUntil());
            existing.setUsageLimit(request.getUsageLimit());
            existing.setIsActive(request.getIsActive() != null ? request.getIsActive() : true);
            existing.setTimesUsed(0);
            return couponRepository.save(existing);
        }

        Coupon coupon = Coupon.builder()
                .code(upperCode)
                .discountType(request.getDiscountType())
                .discountVal(request.getDiscountVal())
                .minOrderValue(request.getMinOrderValue() != null ? request.getMinOrderValue() : BigDecimal.ZERO)
                .maxDiscountAmount(request.getMaxDiscountAmount())
                .validFrom(request.getValidFrom())
                .validUntil(request.getValidUntil())
                .usageLimit(request.getUsageLimit())
                .isActive(request.getIsActive() != null ? request.getIsActive() : true)
                .build();
        return couponRepository.save(coupon);
    }

    @Transactional
    public Coupon patchCoupon(UUID couponId, CouponPatchRequest request) {
        Coupon coupon = couponRepository.findById(couponId)
                .orElseThrow(() -> new RuntimeException("Coupon not found"));
        if (request.getCode() != null) coupon.setCode(request.getCode().toUpperCase());
        if (request.getDiscountType() != null) coupon.setDiscountType(request.getDiscountType());
        if (request.getDiscountVal() != null) coupon.setDiscountVal(request.getDiscountVal());
        if (request.getMinOrderValue() != null) coupon.setMinOrderValue(request.getMinOrderValue());
        if (request.getMaxDiscountAmount() != null) coupon.setMaxDiscountAmount(request.getMaxDiscountAmount());
        if (request.getValidFrom() != null) coupon.setValidFrom(request.getValidFrom());
        if (request.getValidUntil() != null) coupon.setValidUntil(request.getValidUntil());
        if (request.getUsageLimit() != null) coupon.setUsageLimit(request.getUsageLimit());
        if (request.getIsActive() != null) coupon.setIsActive(request.getIsActive());
        return couponRepository.save(coupon);
    }

    @Transactional
    public void deleteCoupon(UUID couponId) {
        deleteCoupon(couponId, false);
    }

    @Transactional
    public void deleteCoupon(UUID couponId, boolean hard) {
        Coupon coupon = couponRepository.findById(couponId)
                .orElseThrow(() -> new RuntimeException("Coupon not found"));
        if (hard) {
            couponRepository.delete(coupon);
        } else {
            coupon.setIsActive(false); // Soft delete
            couponRepository.save(coupon);
        }
    }

    private ServiceResponse mapServiceToResponse(ServiceEntity service) {
        List<SubServiceResponse> subServices = subServiceRepository.findByService_ServiceIdAndIsActiveTrue(service.getServiceId())
                .stream().map(this::mapSubServiceToResponse).collect(Collectors.toList());

        BigDecimal basePrice = resolutionService.resolveEffectiveBasePrice(service);
        int estimatedMins = resolutionService.resolveEffectiveMinutes(service);
        UUID defaultSubId = service.getDefaultSubServiceId();
        if (defaultSubId == null && !subServices.isEmpty()) {
            defaultSubId = subServices.get(0).getSubServiceId();
        }

        return ServiceResponse.builder()
                .serviceId(service.getServiceId())
                .name(service.getName())
                .slug(service.getSlug())
                .subtitle(service.getSubtitle())
                .shortDescription(service.getSubtitle())
                .description(service.getDescription())
                .imageUrl(service.getImageUrl())
                .bannerImageUrl(service.getBannerImage() != null ? service.getBannerImage() : service.getImageUrl())
                .basePrice(basePrice)
                .startingPrice(service.getStartingPrice() != null ? service.getStartingPrice() : basePrice)
                .estimatedMinutes(estimatedMins)
                .pricingType(service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED)
                .rating(service.getRating())
                .totalReviews(service.getTotalReviews())
                .isActive(service.getIsActive())
                .isFeatured(Boolean.TRUE.equals(service.getIsFeatured()))
                .displayOrder(service.getDisplayOrder() != null ? service.getDisplayOrder() : 0)
                .bookingTypes(resolutionService.parseBookingTypes(service.getBookingTypes()))
                .defaultSubServiceId(defaultSubId)
                .createdAt(service.getCreatedAt())
                .updatedAt(service.getUpdatedAt())
                .subServices(subServices)
                .build();
    }

    private void syncTasks(ServiceEntity service, List<ServiceTask> tasks) {
        if (tasks == null) return; // legacy clients do not overwrite existing tasks
        if (tasks.size() > 100) throw new BadRequestException("Maximum 100 service tasks.");
        if (serviceFeatureRepository == null) throw new IllegalStateException("Service task storage unavailable.");
        List<ServiceFeature> existing = serviceFeatureRepository.findByService_ServiceIdOrderByDisplayOrderAsc(service.getServiceId());
        Map<UUID, ServiceFeature> byId = existing.stream().collect(Collectors.toMap(ServiceFeature::getFeatureId, f -> f));
        Set<UUID> retained = new HashSet<>();
        int order = 0;
        for (ServiceTask task : tasks) {
            if (task == null || task.getTitle() == null || task.getTitle().isBlank() || task.getTitle().trim().length() > 150)
                throw new BadRequestException("Each task requires a title of at most 150 characters.");
            ServiceFeature feature;
            if (task.getFeatureId() != null) {
                feature = byId.get(task.getFeatureId());
                if (feature == null || !retained.add(task.getFeatureId()))
                    throw new BadRequestException("Invalid or duplicate service task.");
            } else {
                feature = ServiceFeature.builder().service(service).build();
            }
            feature.setTitle(task.getTitle().trim());
            feature.setDescription(task.getDescription());
            feature.setIconUrl(task.getIconUrl());
            feature.setIsIncluded(!Boolean.FALSE.equals(task.getIncluded()));
            feature.setDisplayOrder(order++);
            serviceFeatureRepository.save(feature);
        }
        serviceFeatureRepository.deleteAll(existing.stream().filter(f -> !retained.contains(f.getFeatureId())).toList());
    }

    private List<ServiceTask> readTasks(UUID serviceId) {
        if (serviceFeatureRepository == null) return List.of();
        return serviceFeatureRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId).stream()
                .map(f -> ServiceTask.builder().featureId(f.getFeatureId()).title(f.getTitle())
                        .description(f.getDescription()).iconUrl(f.getIconUrl()).included(f.getIsIncluded()).build()).toList();
    }

    private BookableServiceAdminResponse mapServiceToAdminResponse(ServiceEntity service) {
        List<SubService> allSubs = subServiceRepository.findByService_ServiceId(service.getServiceId());
        BigDecimal basePrice = resolutionService.resolveEffectiveBasePrice(service);
        int estimatedMins = resolutionService.resolveEffectiveMinutes(service);
        UUID defaultSubId = service.getDefaultSubServiceId();
        if (defaultSubId == null && !allSubs.isEmpty()) {
            defaultSubId = allSubs.stream()
                    .filter(s -> Boolean.TRUE.equals(s.getIsDefault()))
                    .map(SubService::getSubServiceId)
                    .findFirst()
                    .orElse(allSubs.get(0).getSubServiceId());
        }

        return BookableServiceAdminResponse.builder()
                .version(service.getCatalogVersion())
                .serviceCode(service.getServiceId() == null ? null : "HE-" + service.getServiceId())
                .tasks(readTasks(service.getServiceId()))
                .serviceId(service.getServiceId())
                .name(service.getName())
                .slug(service.getSlug())
                .description(service.getDescription())
                .shortDescription(service.getSubtitle())
                .imageUrl(service.getImageUrl())
                .bannerImageUrl(service.getBannerImage())
                .basePrice(basePrice)
                .startingPrice(service.getStartingPrice() != null ? service.getStartingPrice() : basePrice)
                .estimatedMinutes(estimatedMins)
                .pricingType(service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED)
                .isActive(service.getIsActive())
                .isFeatured(Boolean.TRUE.equals(service.getIsFeatured()))
                .displayOrder(service.getDisplayOrder() != null ? service.getDisplayOrder() : 0)
                .bookingTypes(resolutionService.parseBookingTypes(service.getBookingTypes()))
                .cancellationPolicy(service.getCancellationPolicy())
                .defaultSubServiceId(defaultSubId)
                .subServiceCount(allSubs.size())
                .rating(service.getRating())
                .totalReviews(service.getTotalReviews())
                .createdAt(service.getCreatedAt())
                .updatedAt(service.getUpdatedAt())
                .build();
    }

    private SubServiceResponse mapSubServiceToResponse(SubService subService) {
        List<AddonResponse> addons = addonRepository.findBySubService_SubServiceIdAndIsActiveTrue(subService.getSubServiceId())
                .stream().map(a -> AddonResponse.builder()
                        .addonId(a.getAddonId())
                        .serviceId(subService.getService() != null ? subService.getService().getServiceId() : null)
                        .subServiceId(subService.getSubServiceId())
                        .name(a.getName())
                        .price(a.getPrice())
                        .isActive(a.getIsActive())
                        .build()).collect(Collectors.toList());

        return SubServiceResponse.builder()
                .subServiceId(subService.getSubServiceId())
                .serviceId(subService.getService().getServiceId())
                .name(subService.getName())
                .pricingType(subService.getPricingType())
                .basePrice(subService.getBasePrice())
                .unitLabel(subService.getUnitLabel())
                .estimatedMins(subService.getEstimatedMins())
                .imageUrl(subService.getImageUrl())
                .isActive(subService.getIsActive())
                .addons(addons)
                .build();
    }
}
