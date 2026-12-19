package com.homeease.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.homeease.backend.dto.AdminDto.*;
import com.homeease.backend.dto.AdminServiceManagementDto.*;
import com.homeease.backend.dto.CatalogDto.*;
import com.homeease.backend.dto.ServiceDetailDto;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.DiscountModel;
import com.homeease.backend.model.enums.GenderPreference;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.model.enums.ServiceStatus;
import com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus;
import com.homeease.backend.repository.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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

    @Autowired(required = false)
    private WorkerRepository workerRepository;

    @Autowired(required = false)
    private WorkerServiceEligibilityRepository eligibilityRepository;

    @Autowired(required = false)
    private ServiceAvailablePincodeRepository availablePincodeRepository;

    @Autowired(required = false)
    private ServiceablePincodeRepository serviceablePincodeRepository;

    @Autowired(required = false)
    private ServiceFeatureRepository featureRepository;

    @Autowired(required = false)
    private BookingSettingsRepository bookingSettingsRepository;

    @Autowired(required = false)
    private ServiceCatalogSyncService syncService;

    @Autowired(required = false)
    private ServiceDurationRepository durationRepository;

    @Autowired(required = false)
    private AdminServiceDetailManagementService durationManagementService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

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

    private <T> T inReadOnlyTx(java.util.function.Supplier<T> work) {
        if (transactionManager == null) {
            return work.get();
        }
        TransactionTemplate tt = new TransactionTemplate(transactionManager);
        tt.setReadOnly(true);
        return tt.execute(status -> work.get());
    }

    public List<ServiceResponse> getAllActiveServices() {
        return getAllActiveServices(null);
    }

    public List<ServiceResponse> getAllActiveServices(String rawPincode) {
        String cleanPin = normalizePincode(rawPincode);
        String cacheKey = cleanPin != null
                ? ServiceCatalogSyncService.CACHE_PINCODE_PREFIX + cleanPin
                : ServiceCatalogSyncService.CACHE_ALL_SERVICES;

        if (syncService != null) {
            List<ServiceResponse> cached = syncService.readCache(cacheKey, new TypeReference<List<ServiceResponse>>() {});
            if (cached != null) {
                return cached;
            }
        }

        List<ServiceResponse> result = inReadOnlyTx(() -> loadActiveServicesFromDb(cleanPin, false));
        if (syncService != null && result != null) {
            syncService.writeCache(cacheKey, result);
        }
        return result;
    }

    public List<ServiceResponse> getFeaturedActiveServices() {
        if (syncService != null) {
            List<ServiceResponse> cached = syncService.readCache(
                    ServiceCatalogSyncService.CACHE_FEATURED_SERVICES,
                    new TypeReference<List<ServiceResponse>>() {});
            if (cached != null) {
                return cached;
            }
        }

        List<ServiceResponse> result = inReadOnlyTx(() -> loadActiveServicesFromDb(null, true));
        if (syncService != null && result != null) {
            syncService.writeCache(ServiceCatalogSyncService.CACHE_FEATURED_SERVICES, result);
        }
        return result;
    }

    private List<ServiceResponse> loadActiveServicesFromDb(String cleanPin, boolean featuredOnly) {
        if (cleanPin != null && serviceablePincodeRepository != null) {
            if (!serviceablePincodeRepository.existsByPincodeAndIsActiveTrue(cleanPin)) {
                return Collections.emptyList();
            }
        }

        List<ServiceEntity> raw = featuredOnly
                ? serviceRepository.findByIsActiveTrueAndIsFeaturedTrueOrderByDisplayOrderAscNameAsc()
                : serviceRepository.findByIsActiveTrueOrderByDisplayOrderAscNameAsc();

        Set<UUID> explicitPincodeServiceIds = null;
        if (cleanPin != null && availablePincodeRepository != null) {
            explicitPincodeServiceIds = new HashSet<>(availablePincodeRepository.findActiveServiceIdsByPincode(cleanPin));
        }
        final Set<UUID> matchedIds = explicitPincodeServiceIds;

        return raw.stream()
                .filter(this::isCustomerFacingService)
                .filter(s -> {
                    if (cleanPin == null) return true;
                    if (Boolean.TRUE.equals(s.getAllPincodesEnabled()) || s.getAllPincodesEnabled() == null) {
                        return true;
                    }
                    return matchedIds != null && matchedIds.contains(s.getServiceId());
                })
                .map(s -> mapServiceToResponse(s, cleanPin != null))
                .collect(Collectors.toList());
    }

    public ServiceResponse getServiceBySlug(String slug) {
        if (syncService != null && slug != null) {
            ServiceResponse cached = syncService.readCache(
                    syncService.slugCacheKey(slug),
                    new TypeReference<ServiceResponse>() {});
            if (cached != null) {
                return cached;
            }
        }
        ServiceResponse result = inReadOnlyTx(() -> {
            ServiceEntity service = serviceRepository.findBySlugIgnoreCase(slug)
                    .orElseThrow(() -> new ResourceNotFoundException("Service not found with slug: " + slug));
            if (!isCustomerFacingService(service)) {
                throw new ResourceNotFoundException("Service is not currently active: " + slug);
            }
            return mapServiceToResponse(service, true);
        });
        if (syncService != null && result != null && result.getSlug() != null) {
            syncService.writeCache(syncService.slugCacheKey(result.getSlug()), result);
        }
        return result;
    }

    private boolean isCustomerFacingService(ServiceEntity service) {
        if (service == null || !Boolean.TRUE.equals(service.getIsActive())) {
            return false;
        }
        if (service.getStatus() == ServiceStatus.DRAFT || service.getStatus() == ServiceStatus.ARCHIVED) {
            return false;
        }
        String name = service.getName();
        if (name == null || name.trim().isEmpty()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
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
        return mapServiceToResponse(service, true);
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

        BigDecimal discount;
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

        String code = resolutionService.normalizeServiceCode(service.getServiceCode(), service.getSlug());
        resolutionService.validateUniqueServiceCode(code, null);
        service.setServiceCode(code);

        if (service.getBasePrice() == null) {
            service.setBasePrice(service.getStartingPrice() != null ? service.getStartingPrice() : BigDecimal.ZERO);
        }
        if (service.getStartingPrice() == null) {
            service.setStartingPrice(service.getBasePrice());
        }
        if (service.getEstimatedMinutes() == null || service.getEstimatedMinutes() <= 0) {
            service.setEstimatedMinutes(60);
        }
        if (service.getMinDurationMinutes() == null || service.getMinDurationMinutes() <= 0) {
            service.setMinDurationMinutes(service.getEstimatedMinutes());
        }
        if (service.getMaxDurationMinutes() == null || service.getMaxDurationMinutes() < service.getMinDurationMinutes()) {
            service.setMaxDurationMinutes(Math.max(service.getMinDurationMinutes(), 240));
        }
        if (service.getPricingType() == null) {
            service.setPricingType(PricingModel.FIXED);
        }
        if (service.getPricingVersion() == null || service.getPricingVersion() < 1) {
            service.setPricingVersion(1);
        }
        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        recordOutboxIfAvailable(saved, "SERVICE_CREATED");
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
        if (details.getImageUrl() != null) service.setImageUrl(details.getImageUrl());
        if (details.getBannerImage() != null) service.setBannerImage(details.getBannerImage());

        boolean pricingChanged = false;
        if (details.getBasePrice() != null && (service.getBasePrice() == null || details.getBasePrice().compareTo(service.getBasePrice()) != 0)) {
            pricingChanged = true;
            service.setBasePrice(details.getBasePrice());
            service.setStartingPrice(details.getBasePrice());
        } else if (details.getStartingPrice() != null) {
            pricingChanged = true;
            service.setStartingPrice(details.getStartingPrice());
            service.setBasePrice(details.getStartingPrice());
        }
        if (details.getEstimatedMinutes() != null && details.getEstimatedMinutes() > 0
                && !Objects.equals(details.getEstimatedMinutes(), service.getEstimatedMinutes())) {
            pricingChanged = true;
            service.setEstimatedMinutes(details.getEstimatedMinutes());
            service.setMinDurationMinutes(details.getEstimatedMinutes());
        }
        if (details.getPricingType() != null && details.getPricingType() != service.getPricingType()) {
            pricingChanged = true;
            service.setPricingType(details.getPricingType());
        }
        if (pricingChanged) {
            service.setPricingVersion((service.getPricingVersion() != null ? service.getPricingVersion() : 1) + 1);
        }
        if (details.getIsActive() != null) service.setIsActive(details.getIsActive());
        if (details.getIsFeatured() != null) service.setIsFeatured(details.getIsFeatured());
        if (details.getDisplayOrder() != null) service.setDisplayOrder(details.getDisplayOrder());

        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        recordOutboxIfAvailable(saved, pricingChanged ? "SERVICE_PRICING_UPDATED" : "SERVICE_UPDATED");
        return saved;
    }

    @Transactional
    public void deleteService(UUID serviceId) {
        safeDeleteOrDeactivateService(serviceId);
    }

    @Transactional(readOnly = true)
    public List<BookableServiceAdminResponse> getAllBookableServicesForAdmin() {
        return serviceRepository.findAllByOrderByDisplayOrderAscCreatedAtDesc().stream()
                .map(this::mapServiceToAdminResponse)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public PagedServicesResponse getAdminServicesPaged(String search, Boolean isActive, Boolean isFeatured, int page, int size) {
        return getAdminServicesPaged(search, isActive, isFeatured, null, page, size);
    }

    @Transactional(readOnly = true)
    public PagedServicesResponse getAdminServicesPaged(String search, Boolean isActive, Boolean isFeatured, ServiceStatus status, int page, int size) {
        String cleanSearch = (search != null && !search.isBlank()) ? search.trim().toLowerCase(Locale.ROOT) : null;
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        Specification<ServiceEntity> spec = (root, query, cb) -> {
            List<jakarta.persistence.criteria.Predicate> predicates = new ArrayList<>();
            if (isActive != null) {
                predicates.add(cb.equal(root.get("isActive"), isActive));
            }
            if (isFeatured != null) {
                predicates.add(cb.equal(root.get("isFeatured"), isFeatured));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (cleanSearch != null) {
                String pattern = "%" + cleanSearch + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("name")), pattern),
                        cb.like(cb.lower(cb.coalesce(root.get("slug"), "")), pattern),
                        cb.like(cb.lower(cb.coalesce(root.get("serviceCode"), "")), pattern),
                        cb.like(cb.lower(cb.coalesce(root.get("description"), "")), pattern)
                ));
            }
            return predicates.isEmpty()
                    ? cb.conjunction()
                    : cb.and(predicates.toArray(new jakarta.persistence.criteria.Predicate[0]));
        };
        PageRequest pageable = PageRequest.of(
                safePage,
                safeSize,
                Sort.by(Sort.Order.asc("displayOrder"), Sort.Order.desc("createdAt"))
        );
        Page<ServiceEntity> resultPage = serviceRepository.findAll(spec, pageable);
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
        ServiceStatus targetStatus = req.getStatus() != null
                ? req.getStatus()
                : (Boolean.FALSE.equals(req.getIsActive()) ? ServiceStatus.DRAFT : ServiceStatus.PUBLISHED);
        boolean isDraft = targetStatus == ServiceStatus.DRAFT;

        if (req.getBasePrice() == null || req.getBasePrice().compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("Base price must be non-negative.");
        }
        String imageUrl = req.getImageUrl() != null ? req.getImageUrl().trim() : "";
        if (!isDraft && imageUrl.isBlank()) {
            throw new BadRequestException("Service thumbnail image URL is required before publishing.");
        }

        int minDur = resolveMinDurationInput(req.getMinDurationMinutes(), req.getEstimatedMinutes(), 60);
        int maxDur = resolveMaxDurationInput(req.getMaxDurationMinutes(), minDur, Math.max(minDur, 240));
        int durInterval = (req.getDurationIntervalMinutes() != null && req.getDurationIntervalMinutes() >= 1)
                ? req.getDurationIntervalMinutes()
                : ((req.getAdditionalIntervalMinutes() != null && req.getAdditionalIntervalMinutes() >= 1)
                        ? req.getAdditionalIntervalMinutes()
                        : 30);
        int addIntervalMins = (req.getAdditionalIntervalMinutes() != null && req.getAdditionalIntervalMinutes() > 0)
                ? req.getAdditionalIntervalMinutes() : durInterval;
        int[] bounds = expandExplicitDurationBounds(minDur, maxDur, req.getDurationOptions(), req.getAutoGenerateDurations());
        minDur = bounds[0];
        maxDur = bounds[1];
        int defDur = resolveDefaultDurationInput(req.getDefaultDurationMinutes(), minDur, maxDur);
        String durUnit = normalizeDurationUnit(req.getDurationUnit());
        BigDecimal hourlyPrice = (req.getHourlyPrice() != null && req.getHourlyPrice().compareTo(BigDecimal.ZERO) >= 0)
                ? req.getHourlyPrice().setScale(2, RoundingMode.HALF_UP)
                : (req.getPricingType() == PricingModel.HOURLY ? req.getBasePrice().setScale(2, RoundingMode.HALF_UP) : null);
        boolean allowAdditionalTime = req.getAllowAdditionalTime() == null || Boolean.TRUE.equals(req.getAllowAdditionalTime());
        int maxExtensionMins = req.getMaxExtensionMinutes() != null ? Math.max(0, req.getMaxExtensionMinutes()) : 120;
        BigDecimal addIntervalPrice = (req.getAdditionalIntervalPrice() != null && req.getAdditionalIntervalPrice().compareTo(BigDecimal.ZERO) >= 0)
                ? req.getAdditionalIntervalPrice().setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

        String name = req.getName().trim();
        String slug = resolutionService.normalizeSlug(req.getSlug(), name);
        resolutionService.validateUniqueSlug(slug, null);

        String serviceCode = resolutionService.normalizeServiceCode(req.getServiceCode(), slug);
        resolutionService.validateUniqueServiceCode(serviceCode, null);

        BookingTypeSync btSync = resolveBookingTypeSync(req.getBookingTypes(), req.getInstantBookingEnabled(), req.getScheduledBookingEnabled(), "INSTANT,SCHEDULED");
        PricingModel pricingModel = req.getPricingType() != null ? req.getPricingType() : PricingModel.FIXED;
        boolean requireQuote = pricingModel == PricingModel.STARTING_FROM || Boolean.TRUE.equals(req.getRequireConfirmedQuote());

        BigDecimal basePrice = req.getBasePrice().setScale(2, RoundingMode.HALF_UP);
        BigDecimal mrp = (req.getMrp() != null && req.getMrp().compareTo(BigDecimal.ZERO) > 0)
                ? req.getMrp().setScale(2, RoundingMode.HALF_UP) : null;
        if (mrp != null && mrp.compareTo(basePrice) < 0) {
            throw new BadRequestException("MRP (₹" + mrp + ") cannot be lower than Base Price (₹" + basePrice + ").");
        }
        BigDecimal gst = req.getGstPercentage() != null ? req.getGstPercentage().setScale(2, RoundingMode.HALF_UP) : null;
        PayoutSplit split = resolvePayoutAndCommission(basePrice, req.getWorkerPayout());

        boolean activeFlag = targetStatus == ServiceStatus.PUBLISHED
                ? (req.getIsActive() == null || Boolean.TRUE.equals(req.getIsActive()))
                : false;

        String banner = (req.getBannerImageUrl() != null && !req.getBannerImageUrl().isBlank())
                ? req.getBannerImageUrl().trim()
                : (!imageUrl.isBlank() ? imageUrl : null);

        ServiceEntity service = ServiceEntity.builder()
                .serviceCode(serviceCode)
                .status(targetStatus)
                .publishedAt(targetStatus == ServiceStatus.PUBLISHED ? Instant.now() : null)
                .name(name)
                .slug(slug)
                .subtitle(req.getShortDescription())
                .description(req.getDescription())
                .imageUrl(imageUrl)
                .bannerImage(banner)
                .basePrice(basePrice)
                .startingPrice(basePrice)
                .mrp(mrp)
                .estimatedMinutes(defDur)
                .minDurationMinutes(minDur)
                .maxDurationMinutes(maxDur)
                .additionalIntervalMinutes(addIntervalMins)
                .additionalIntervalPrice(addIntervalPrice)
                .durationUnit(durUnit)
                .durationIntervalMinutes(durInterval)
                .defaultDurationMinutes(defDur)
                .hourlyPrice(hourlyPrice)
                .allowAdditionalTime(allowAdditionalTime)
                .maxExtensionMinutes(maxExtensionMins)
                .gstPercentage(gst)
                .workerPayout(split.workerPayout())
                .platformCommission(split.platformCommission())
                .pricingType(pricingModel)
                .requireConfirmedQuote(requireQuote)
                .bookingTypes(btSync.csv())
                .instantBookingEnabled(btSync.instantEnabled())
                .scheduledBookingEnabled(btSync.scheduledEnabled())
                .advanceBookingDays(req.getAdvanceBookingDays() != null ? Math.max(0, req.getAdvanceBookingDays()) : 14)
                .minNoticeMinutes(req.getMinNoticeMinutes() != null ? Math.max(0, req.getMinNoticeMinutes()) : 30)
                .bufferDurationMinutes(req.getBufferDurationMinutes() != null ? Math.max(0, req.getBufferDurationMinutes()) : 15)
                .cancellationPolicy(req.getCancellationPolicy() != null && !req.getCancellationPolicy().isBlank()
                        ? req.getCancellationPolicy().trim()
                        : "Free cancellation up to 2 hours before scheduled slot.")
                .eligibleSkillsJson(resolutionService.toStringListJson(req.getEligibleSkills()))
                .includedTasksJson(resolutionService.toStringListJson(req.getIncludedTasks()))
                .excludedTasksJson(resolutionService.toStringListJson(req.getExcludedTasks()))
                .genderPreference(req.getGenderPreference() != null ? req.getGenderPreference() : GenderPreference.ANY)
                .equipmentRequirements(req.getEquipmentRequirements() != null ? req.getEquipmentRequirements().trim() : null)
                .requireCompletionPhoto(Boolean.TRUE.equals(req.getRequireCompletionPhoto()))
                .requireStartPin(req.getRequireStartPin() == null || Boolean.TRUE.equals(req.getRequireStartPin()))
                .allPincodesEnabled(req.getAllPincodesEnabled() == null || Boolean.TRUE.equals(req.getAllPincodesEnabled()))
                .pricingVersion(1)
                .isActive(activeFlag)
                .isFeatured(Boolean.TRUE.equals(req.getIsFeatured()))
                .displayOrder(req.getDisplayOrder() != null ? req.getDisplayOrder() : 0)
                .build();

        ServiceEntity saved = serviceRepository.save(service);
        syncServiceFeaturesFromTasks(saved, req.getIncludedTasks(), req.getExcludedTasks());
        syncDurationOptionsForService(saved, req.getDurationOptions(), req.getAutoGenerateDurations());
        resolutionService.ensureAndSyncDefaultSubService(saved);
        syncPerServiceBookingSettings(saved);
        if (req.getAvailablePincodes() != null || req.getAllPincodesEnabled() != null) {
            syncServicePincodesInternal(saved, Boolean.TRUE.equals(saved.getAllPincodesEnabled()), req.getAvailablePincodes());
        }
        if (req.getApprovedWorkerIds() != null) {
            syncApprovedWorkersInternal(saved, req.getApprovedWorkerIds());
        }

        recordOutboxIfAvailable(saved, targetStatus == ServiceStatus.PUBLISHED ? "SERVICE_PUBLISHED" : "SERVICE_CREATED");
        return mapServiceToAdminResponse(saved);
    }

    @Transactional
    public BookableServiceAdminResponse updateBookableService(UUID serviceId, UpsertBookableServiceRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));

        if (req.getExpectedVersion() != null && !req.getExpectedVersion().equals(service.getVersion())) {
            throw new OptimisticLockingFailureException(
                    "Service was modified concurrently (expected version " + req.getExpectedVersion()
                    + ", current " + service.getVersion() + "). Refresh and retry.");
        }

        if (req.getBasePrice() == null || req.getBasePrice().compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("Base price must be non-negative.");
        }

        ServiceStatus targetStatus = req.getStatus() != null
                ? req.getStatus()
                : (service.getStatus() != null ? service.getStatus() : ServiceStatus.PUBLISHED);
        boolean isDraft = targetStatus == ServiceStatus.DRAFT;

        String imageUrl = req.getImageUrl() != null ? req.getImageUrl().trim() : (service.getImageUrl() != null ? service.getImageUrl() : "");
        if (!isDraft && imageUrl.isBlank()) {
            throw new BadRequestException("Service thumbnail image URL is required before publishing.");
        }

        String name = req.getName().trim();
        String slug = resolutionService.normalizeSlug(
                (req.getSlug() != null && !req.getSlug().isBlank()) ? req.getSlug() : service.getSlug(),
                name);
        resolutionService.validateUniqueSlug(slug, serviceId);

        if (req.getServiceCode() != null && !req.getServiceCode().isBlank()) {
            String normalizedCode = resolutionService.normalizeServiceCode(req.getServiceCode(), slug);
            resolutionService.validateUniqueServiceCode(normalizedCode, serviceId);
            service.setServiceCode(normalizedCode);
        } else if (service.getServiceCode() == null || service.getServiceCode().isBlank()) {
            String normalizedCode = resolutionService.normalizeServiceCode(null, slug);
            resolutionService.validateUniqueServiceCode(normalizedCode, serviceId);
            service.setServiceCode(normalizedCode);
        }

        int minDur = resolveMinDurationInput(req.getMinDurationMinutes(), req.getEstimatedMinutes(),
                service.getMinDurationMinutes() != null ? service.getMinDurationMinutes() : 60);
        int maxDur = resolveMaxDurationInput(req.getMaxDurationMinutes(), minDur,
                service.getMaxDurationMinutes() != null ? Math.max(minDur, service.getMaxDurationMinutes()) : Math.max(minDur, 240));
        int durInterval = (req.getDurationIntervalMinutes() != null && req.getDurationIntervalMinutes() >= 1)
                ? req.getDurationIntervalMinutes()
                : (req.getAdditionalIntervalMinutes() != null && req.getAdditionalIntervalMinutes() >= 1
                        ? req.getAdditionalIntervalMinutes()
                        : (service.getDurationIntervalMinutes() != null ? service.getDurationIntervalMinutes() : 30));
        int addIntervalMins = (req.getAdditionalIntervalMinutes() != null && req.getAdditionalIntervalMinutes() > 0)
                ? req.getAdditionalIntervalMinutes()
                : (service.getAdditionalIntervalMinutes() != null ? service.getAdditionalIntervalMinutes() : durInterval);
        int[] bounds = expandExplicitDurationBounds(minDur, maxDur, req.getDurationOptions(), req.getAutoGenerateDurations());
        minDur = bounds[0];
        maxDur = bounds[1];
        int defDur = resolveDefaultDurationInput(req.getDefaultDurationMinutes(), minDur, maxDur);
        String durUnit = req.getDurationUnit() != null ? normalizeDurationUnit(req.getDurationUnit())
                : (service.getDurationUnit() != null ? service.getDurationUnit() : "MINUTES");
        boolean allowAdditionalTime = req.getAllowAdditionalTime() != null ? req.getAllowAdditionalTime()
                : (service.getAllowAdditionalTime() == null || service.getAllowAdditionalTime());
        int maxExtensionMins = req.getMaxExtensionMinutes() != null ? Math.max(0, req.getMaxExtensionMinutes())
                : (service.getMaxExtensionMinutes() != null ? service.getMaxExtensionMinutes() : 120);
        BigDecimal addIntervalPrice = req.getAdditionalIntervalPrice() != null
                ? req.getAdditionalIntervalPrice().setScale(2, RoundingMode.HALF_UP)
                : (service.getAdditionalIntervalPrice() != null ? service.getAdditionalIntervalPrice() : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP));

        BigDecimal newBase = req.getBasePrice().setScale(2, RoundingMode.HALF_UP);
        BigDecimal newMrp = req.getMrp() != null ? req.getMrp().setScale(2, RoundingMode.HALF_UP) : null;
        if (newMrp != null && newMrp.compareTo(newBase) < 0) {
            throw new BadRequestException("MRP (₹" + newMrp + ") cannot be lower than Base Price (₹" + newBase + ").");
        }
        PricingModel pricingModel = req.getPricingType() != null
                ? req.getPricingType()
                : (service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED);
        BigDecimal newHourly = req.getHourlyPrice() != null
                ? req.getHourlyPrice().setScale(2, RoundingMode.HALF_UP)
                : (pricingModel == PricingModel.HOURLY && service.getHourlyPrice() == null ? newBase : service.getHourlyPrice());
        BigDecimal newGst = req.getGstPercentage() != null ? req.getGstPercentage().setScale(2, RoundingMode.HALF_UP) : service.getGstPercentage();
        BigDecimal requestedOrPreservedPayout = req.getWorkerPayout() != null
                ? req.getWorkerPayout()
                : (amountsEqual(service.getBasePrice(), newBase) ? service.getWorkerPayout() : null);
        PayoutSplit split = resolvePayoutAndCommission(newBase, requestedOrPreservedPayout);
        boolean requireQuote = pricingModel == PricingModel.STARTING_FROM || Boolean.TRUE.equals(req.getRequireConfirmedQuote());

        boolean hasDurationMutation = (req.getDurationOptions() != null) || Boolean.TRUE.equals(req.getAutoGenerateDurations());
        boolean pricingChanged = !amountsEqual(service.getBasePrice(), newBase)
                || !amountsEqual(service.getMrp(), newMrp)
                || !amountsEqual(service.getHourlyPrice(), newHourly)
                || !Objects.equals(service.getMinDurationMinutes(), minDur)
                || !Objects.equals(service.getMaxDurationMinutes(), maxDur)
                || !Objects.equals(service.getDefaultDurationMinutes(), defDur)
                || !Objects.equals(service.getDurationIntervalMinutes(), durInterval)
                || !Objects.equals(service.getAdditionalIntervalMinutes(), addIntervalMins)
                || !amountsEqual(service.getAdditionalIntervalPrice(), addIntervalPrice)
                || !amountsEqual(service.getGstPercentage(), newGst)
                || !amountsEqual(service.getWorkerPayout(), split.workerPayout())
                || pricingModel != service.getPricingType()
                || requireQuote != Boolean.TRUE.equals(service.getRequireConfirmedQuote())
                || hasDurationMutation;

        BookingTypeSync btSync = resolveBookingTypeSync(req.getBookingTypes(), req.getInstantBookingEnabled(),
                req.getScheduledBookingEnabled(), service.getBookingTypes());

        service.setName(name);
        service.setSlug(slug);
        service.setStatus(targetStatus);
        if (targetStatus == ServiceStatus.PUBLISHED && service.getPublishedAt() == null) {
            service.setPublishedAt(Instant.now());
        }
        service.setSubtitle(req.getShortDescription());
        service.setDescription(req.getDescription());
        service.setImageUrl(imageUrl);
        if (req.getBannerImageUrl() != null) {
            service.setBannerImage(req.getBannerImageUrl().isBlank() ? null : req.getBannerImageUrl().trim());
        }
        service.setBasePrice(newBase);
        service.setStartingPrice(newBase);
        service.setMrp(newMrp);
        service.setEstimatedMinutes(defDur);
        service.setMinDurationMinutes(minDur);
        service.setMaxDurationMinutes(maxDur);
        service.setAdditionalIntervalMinutes(addIntervalMins);
        service.setAdditionalIntervalPrice(addIntervalPrice);
        service.setDurationUnit(durUnit);
        service.setDurationIntervalMinutes(durInterval);
        service.setDefaultDurationMinutes(defDur);
        service.setHourlyPrice(newHourly);
        service.setAllowAdditionalTime(allowAdditionalTime);
        service.setMaxExtensionMinutes(maxExtensionMins);
        service.setGstPercentage(newGst);
        service.setWorkerPayout(split.workerPayout());
        service.setPlatformCommission(split.platformCommission());
        service.setPricingType(pricingModel);
        service.setRequireConfirmedQuote(requireQuote);
        service.setBookingTypes(btSync.csv());
        service.setInstantBookingEnabled(btSync.instantEnabled());
        service.setScheduledBookingEnabled(btSync.scheduledEnabled());
        if (req.getAdvanceBookingDays() != null) service.setAdvanceBookingDays(Math.max(0, req.getAdvanceBookingDays()));
        if (req.getMinNoticeMinutes() != null) service.setMinNoticeMinutes(Math.max(0, req.getMinNoticeMinutes()));
        if (req.getBufferDurationMinutes() != null) service.setBufferDurationMinutes(Math.max(0, req.getBufferDurationMinutes()));
        if (req.getCancellationPolicy() != null) service.setCancellationPolicy(req.getCancellationPolicy().trim());

        if (req.getIncludedTasks() != null) {
            service.setIncludedTasksJson(resolutionService.toStringListJson(req.getIncludedTasks()));
        }
        if (req.getExcludedTasks() != null) {
            service.setExcludedTasksJson(resolutionService.toStringListJson(req.getExcludedTasks()));
        }
        if (req.getEligibleSkills() != null) {
            service.setEligibleSkillsJson(resolutionService.toStringListJson(req.getEligibleSkills()));
        }
        if (req.getGenderPreference() != null) service.setGenderPreference(req.getGenderPreference());
        if (req.getEquipmentRequirements() != null) service.setEquipmentRequirements(req.getEquipmentRequirements().trim());
        if (req.getRequireCompletionPhoto() != null) service.setRequireCompletionPhoto(req.getRequireCompletionPhoto());
        if (req.getRequireStartPin() != null) service.setRequireStartPin(req.getRequireStartPin());
        if (req.getAllPincodesEnabled() != null) service.setAllPincodesEnabled(req.getAllPincodesEnabled());

        if (req.getStatus() == ServiceStatus.DRAFT || req.getStatus() == ServiceStatus.ARCHIVED) {
            service.setIsActive(false);
        } else if (req.getIsActive() != null) {
            service.setIsActive(req.getIsActive());
        } else if (req.getStatus() == ServiceStatus.PUBLISHED) {
            service.setIsActive(true);
        }

        if (req.getIsFeatured() != null) service.setIsFeatured(req.getIsFeatured());
        if (req.getDisplayOrder() != null) service.setDisplayOrder(req.getDisplayOrder());

        if (pricingChanged) {
            service.setPricingVersion((service.getPricingVersion() != null ? service.getPricingVersion() : 1) + 1);
        }

        ServiceEntity saved = serviceRepository.save(service);

        if (req.getIncludedTasks() != null || req.getExcludedTasks() != null) {
            List<String> inc = req.getIncludedTasks() != null
                    ? req.getIncludedTasks()
                    : resolutionService.parseStringListJson(saved.getIncludedTasksJson());
            List<String> exc = req.getExcludedTasks() != null
                    ? req.getExcludedTasks()
                    : resolutionService.parseStringListJson(saved.getExcludedTasksJson());
            syncServiceFeaturesFromTasks(saved, inc, exc);
        }
        if (req.getDurationOptions() != null || Boolean.TRUE.equals(req.getAutoGenerateDurations())) {
            syncDurationOptionsForService(saved, req.getDurationOptions(), req.getAutoGenerateDurations());
        }
        resolutionService.ensureAndSyncDefaultSubService(saved);
        syncPerServiceBookingSettings(saved);
        if (req.getAvailablePincodes() != null || req.getAllPincodesEnabled() != null) {
            syncServicePincodesInternal(saved, Boolean.TRUE.equals(saved.getAllPincodesEnabled()), req.getAvailablePincodes());
        }
        if (req.getApprovedWorkerIds() != null) {
            syncApprovedWorkersInternal(saved, req.getApprovedWorkerIds());
        }

        recordOutboxIfAvailable(saved, pricingChanged ? "SERVICE_PRICING_UPDATED" : "SERVICE_UPDATED");
        return mapServiceToAdminResponse(saved);
    }

    @Transactional
    public BookableServiceAdminResponse updateServicePricing(UUID serviceId, UpdateServicePricingRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));

        if (req.getExpectedVersion() != null && !req.getExpectedVersion().equals(service.getVersion())) {
            throw new OptimisticLockingFailureException("Concurrent modification detected on service " + serviceId);
        }

        if (req.getPricingType() != null) {
            service.setPricingType(req.getPricingType());
        }
        BigDecimal base = req.getBasePrice() != null
                ? req.getBasePrice().setScale(2, RoundingMode.HALF_UP)
                : service.getBasePrice();
        if (req.getMrp() != null && req.getMrp().compareTo(base) < 0) {
            throw new BadRequestException("MRP cannot be below Base Price.");
        }
        int minDur = req.getMinDurationMinutes() != null
                ? req.getMinDurationMinutes()
                : (service.getMinDurationMinutes() != null ? service.getMinDurationMinutes() : 60);
        int maxDur = req.getMaxDurationMinutes() != null
                ? Math.max(minDur, req.getMaxDurationMinutes())
                : Math.max(minDur, service.getMaxDurationMinutes() != null ? service.getMaxDurationMinutes() : 240);
        if (req.getMaxDurationMinutes() != null && req.getMaxDurationMinutes() < minDur) {
            throw new BadRequestException("Maximum duration cannot be less than minimum duration.");
        }
        int[] bounds = expandExplicitDurationBounds(minDur, maxDur, req.getDurationOptions(), req.getAutoGenerateDurations());
        minDur = bounds[0];
        maxDur = bounds[1];
        int defDur = resolveDefaultDurationInput(req.getDefaultDurationMinutes(), minDur, maxDur);

        PayoutSplit split = resolvePayoutAndCommission(base,
                req.getWorkerPayout() != null ? req.getWorkerPayout() : service.getWorkerPayout());

        service.setBasePrice(base);
        service.setStartingPrice(base);
        if (req.getMrp() != null) service.setMrp(req.getMrp().setScale(2, RoundingMode.HALF_UP));
        service.setMinDurationMinutes(minDur);
        service.setEstimatedMinutes(defDur);
        service.setDefaultDurationMinutes(defDur);
        service.setMaxDurationMinutes(maxDur);
        if (req.getDurationUnit() != null) service.setDurationUnit(normalizeDurationUnit(req.getDurationUnit()));
        if (req.getDurationIntervalMinutes() != null) service.setDurationIntervalMinutes(Math.max(1, req.getDurationIntervalMinutes()));
        if (req.getAdditionalIntervalMinutes() != null) service.setAdditionalIntervalMinutes(req.getAdditionalIntervalMinutes());
        if (req.getAdditionalIntervalPrice() != null) service.setAdditionalIntervalPrice(req.getAdditionalIntervalPrice().setScale(2, RoundingMode.HALF_UP));
        if (req.getHourlyPrice() != null) service.setHourlyPrice(req.getHourlyPrice().setScale(2, RoundingMode.HALF_UP));
        if (req.getAllowAdditionalTime() != null) service.setAllowAdditionalTime(req.getAllowAdditionalTime());
        if (req.getMaxExtensionMinutes() != null) service.setMaxExtensionMinutes(Math.max(0, req.getMaxExtensionMinutes()));
        if (req.getBufferDurationMinutes() != null) service.setBufferDurationMinutes(Math.max(0, req.getBufferDurationMinutes()));
        if (req.getGstPercentage() != null) service.setGstPercentage(req.getGstPercentage().setScale(2, RoundingMode.HALF_UP));
        service.setWorkerPayout(split.workerPayout());
        service.setPlatformCommission(split.platformCommission());
        if (req.getRequireConfirmedQuote() != null) {
            service.setRequireConfirmedQuote(req.getRequireConfirmedQuote());
        } else if (service.getPricingType() == PricingModel.STARTING_FROM) {
            service.setRequireConfirmedQuote(true);
        }
        service.setPricingVersion((service.getPricingVersion() != null ? service.getPricingVersion() : 1) + 1);

        ServiceEntity saved = serviceRepository.save(service);
        if (req.getDurationOptions() != null || Boolean.TRUE.equals(req.getAutoGenerateDurations())) {
            syncDurationOptionsForService(saved, req.getDurationOptions(), req.getAutoGenerateDurations());
        }
        resolutionService.ensureAndSyncDefaultSubService(saved);
        syncPerServiceBookingSettings(saved);
        recordOutboxIfAvailable(saved, "SERVICE_PRICING_UPDATED");
        return mapServiceToAdminResponse(saved);
    }

    @Transactional
    public BookableServiceAdminResponse publishService(UUID serviceId) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        if (service.getName() == null || service.getName().isBlank()) {
            throw new BadRequestException("Service name is required before publishing.");
        }
        if (service.getImageUrl() == null || service.getImageUrl().isBlank()) {
            throw new BadRequestException("Service thumbnail image is required before publishing.");
        }
        service.setStatus(ServiceStatus.PUBLISHED);
        service.setIsActive(true);
        if (service.getPublishedAt() == null) {
            service.setPublishedAt(Instant.now());
        }
        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        recordOutboxIfAvailable(saved, "SERVICE_PUBLISHED");
        return mapServiceToAdminResponse(saved);
    }

    @Transactional
    public BookableServiceAdminResponse toggleBookableServiceStatus(UUID serviceId, boolean isActive) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        service.setIsActive(isActive);
        if (isActive) {
            service.setStatus(ServiceStatus.PUBLISHED);
            if (service.getPublishedAt() == null) service.setPublishedAt(Instant.now());
        } else if (service.getStatus() == ServiceStatus.PUBLISHED) {
            service.setStatus(ServiceStatus.ARCHIVED);
        }
        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        recordOutboxIfAvailable(saved, isActive ? "SERVICE_ACTIVATED" : "SERVICE_DEACTIVATED");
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
        service.setStatus(ServiceStatus.ARCHIVED);
        ServiceEntity saved = serviceRepository.save(service);
        resolutionService.ensureAndSyncDefaultSubService(saved);
        recordOutboxIfAvailable(saved, "SERVICE_DEACTIVATED");
        if (referencedByBookings) {
            return "Service has historical bookings and cannot be permanently deleted. It has been deactivated instead.";
        }
        return "Service deactivated successfully.";
    }

    @Transactional(readOnly = true)
    public List<String> getServicePincodes(UUID serviceId) {
        if (!serviceRepository.existsById(serviceId)) {
            throw new ResourceNotFoundException("Service not found: " + serviceId);
        }
        if (availablePincodeRepository == null) return Collections.emptyList();
        return availablePincodeRepository.findByService_ServiceIdAndIsActiveTrueOrderByPincodeAsc(serviceId)
                .stream().map(ServiceAvailablePincode::getPincode).toList();
    }

    @Transactional
    public BookableServiceAdminResponse updateServicePincodes(UUID serviceId, UpdateServicePincodesRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        boolean allEnabled = req.getAllPincodesEnabled() != null ? req.getAllPincodesEnabled() : true;
        service.setAllPincodesEnabled(allEnabled);
        ServiceEntity saved = serviceRepository.save(service);
        syncServicePincodesInternal(saved, allEnabled, req.getPincodes());
        recordOutboxIfAvailable(saved, "SERVICE_PINCODES_UPDATED");
        return mapServiceToAdminResponse(saved);
    }

    @Transactional(readOnly = true)
    public List<WorkerEligibilitySummary> getServiceWorkers(UUID serviceId) {
        if (!serviceRepository.existsById(serviceId)) {
            throw new ResourceNotFoundException("Service not found: " + serviceId);
        }
        if (eligibilityRepository == null) return Collections.emptyList();
        return eligibilityRepository.findByServiceWithWorker(serviceId).stream()
                .map(this::mapEligibilitySummary)
                .toList();
    }

    @Transactional
    public List<WorkerEligibilitySummary> assignWorkersToService(UUID serviceId, List<UUID> workerIds) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        syncApprovedWorkersInternal(service, workerIds != null ? workerIds : Collections.emptyList());
        recordOutboxIfAvailable(service, "SERVICE_WORKERS_UPDATED");
        return getServiceWorkers(serviceId);
    }

    @Transactional
    public WorkerEligibilitySummary decideWorkerEligibility(UUID serviceId, UUID workerId, WorkerEligibilityDecisionRequest req) {
        if (eligibilityRepository == null || workerRepository == null) {
            throw new IllegalStateException("Worker eligibility repositories not configured.");
        }
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        Worker worker = workerRepository.findById(workerId)
                .orElseThrow(() -> new ResourceNotFoundException("Worker not found: " + workerId));

        WorkerServiceEligibility link = eligibilityRepository
                .findByWorker_WorkerIdAndService_ServiceId(workerId, serviceId)
                .orElseGet(() -> WorkerServiceEligibility.builder()
                        .worker(worker)
                        .service(service)
                        .requestedBy("ADMIN")
                        .build());

        link.setApprovalStatus(req.getApprovalStatus());
        if (req.getNotes() != null) link.setNotes(req.getNotes());
        if (req.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED) {
            link.setApprovedAt(Instant.now());
            ensureWorkerDefaultSubServiceLink(worker, service);
        } else {
            removeWorkerDefaultSubServiceLink(worker, service);
        }

        WorkerServiceEligibility saved = eligibilityRepository.save(link);
        recordOutboxIfAvailable(service, "SERVICE_WORKER_ELIGIBILITY_UPDATED");
        return mapEligibilitySummary(saved);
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
        if (details.getIsActive() != null) subService.setIsActive(details.getIsActive());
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
                addonRepository.deleteBySubServiceId(subServiceId);
                workerServiceLinkRepository.deleteBySubServiceId(subServiceId);
                subServiceRepository.delete(subService);
            } catch (Exception e) {
                subService.setIsActive(false);
                subServiceRepository.save(subService);
                throw new RuntimeException("Sub-service is referenced in booking records and cannot be permanently purged. It has been deactivated and archived instead.");
            }
        } else {
            subService.setIsActive(false);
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
        if (hard) bannerRepository.delete(banner);
        else {
            banner.setIsActive(false);
            bannerRepository.save(banner);
        }
    }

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
        if (hard) couponRepository.delete(coupon);
        else {
            coupon.setIsActive(false);
            couponRepository.save(coupon);
        }
    }

    // ─── Internal helpers ─────────────────────────────────────────────────────

    private record BookingTypeSync(String csv, boolean instantEnabled, boolean scheduledEnabled) { }
    private record PayoutSplit(BigDecimal workerPayout, BigDecimal platformCommission) { }

    private BookingTypeSync resolveBookingTypeSync(
            List<String> requestedList,
            Boolean instantToggle,
            Boolean scheduledToggle,
            String fallbackCsv) {
        if (instantToggle != null || scheduledToggle != null) {
            boolean inst = instantToggle != null ? instantToggle : true;
            boolean sched = scheduledToggle != null ? scheduledToggle : true;
            List<String> types = new ArrayList<>();
            if (inst) types.add("INSTANT");
            if (sched) types.add("SCHEDULED");
            if (types.isEmpty()) {
                throw new BadRequestException("At least one booking mode (Instant or Scheduled) must be enabled.");
            }
            return new BookingTypeSync(String.join(",", types), inst, sched);
        }
        String csv = resolutionService.formatAndValidateBookingTypes(requestedList, fallbackCsv);
        List<String> parsed = resolutionService.parseBookingTypes(csv);
        return new BookingTypeSync(csv, parsed.contains("INSTANT"), parsed.contains("SCHEDULED"));
    }

    private PayoutSplit resolvePayoutAndCommission(BigDecimal basePrice, BigDecimal requestedPayout) {
        BigDecimal safeBase = basePrice != null ? basePrice.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        BigDecimal payout = requestedPayout != null
                ? requestedPayout.setScale(2, RoundingMode.HALF_UP)
                : safeBase.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP);
        if (payout.compareTo(safeBase) > 0) {
            throw new BadRequestException("Worker payout (₹" + payout + ") cannot exceed base price (₹" + safeBase + ").");
        }
        BigDecimal commission = safeBase.subtract(payout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        return new PayoutSplit(payout, commission);
    }

    private int resolveMinDurationInput(Integer explicitMin, Integer estimatedMins, int fallback) {
        int val = (explicitMin != null && explicitMin > 0)
                ? explicitMin
                : ((estimatedMins != null && estimatedMins > 0) ? estimatedMins : fallback);
        return Math.max(1, val);
    }

    private int resolveMaxDurationInput(Integer explicitMax, int minDur, int fallback) {
        int candidate = (explicitMax != null && explicitMax > 0) ? explicitMax : fallback;
        if (candidate < minDur) {
            throw new BadRequestException("Maximum duration (" + candidate + " mins) cannot be less than minimum duration (" + minDur + " mins).");
        }
        return candidate;
    }

    // Custom duration cards are authoritative: extend the configured generation range
    // rather than rejecting a valid positive minute value. AUTO still respects the range.
    private int[] expandExplicitDurationBounds(int min, int max, List<DurationOptionPayload> options, Boolean autoGenerate) {
        if (!Boolean.TRUE.equals(autoGenerate) && options != null) {
            for (DurationOptionPayload option : options) {
                if (option == null || option.getMinutes() == null || option.getMinutes() <= 0) continue;
                min = Math.min(min, option.getMinutes());
                max = Math.max(max, option.getMinutes());
            }
        }
        return new int[] { min, max };
    }

    private int resolveDefaultDurationInput(Integer explicitDefault, int minDur, int maxDur) {
        if (explicitDefault == null || explicitDefault <= 0) {
            return minDur;
        }
        if (explicitDefault < minDur || explicitDefault > maxDur) {
            throw new BadRequestException("Default duration (" + explicitDefault
                    + " mins) must be between minimum (" + minDur + ") and maximum (" + maxDur + ") minutes.");
        }
        return explicitDefault;
    }

    private String normalizeDurationUnit(String raw) {
        if (raw == null || raw.isBlank()) return "MINUTES";
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!"MINUTES".equals(upper) && !"HOURS".equals(upper)) {
            throw new BadRequestException("Unsupported durationUnit: " + raw + ". Allowed values: MINUTES, HOURS.");
        }
        return upper;
    }

    private void syncDurationOptionsForService(ServiceEntity service, List<DurationOptionPayload> explicitOptions, Boolean autoGenerate) {
        if (durationManagementService == null || service == null || service.getServiceId() == null) return;
        if (Boolean.TRUE.equals(autoGenerate)) {
            List<DurationOptionPayload> generated = durationManagementService.generateAutoDurationPayloads(
                    service,
                    service.getMinDurationMinutes(),
                    service.getMaxDurationMinutes(),
                    service.getDurationIntervalMinutes(),
                    service.getDefaultDurationMinutes());
            durationManagementService.replaceServiceDurationsInternal(service, generated);
        } else if (explicitOptions != null) {
            durationManagementService.replaceServiceDurationsInternal(service, explicitOptions);
        }
    }

    private List<ServiceDetailDto.DurationDto> loadDurationDtos(UUID serviceId, boolean activeOnly) {
        if (durationRepository == null || serviceId == null) return Collections.emptyList();
        List<ServiceDuration> rows = activeOnly
                ? durationRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAscMinutesAsc(serviceId)
                : durationRepository.findByService_ServiceIdOrderByDisplayOrderAscMinutesAsc(serviceId);
        return rows.stream().map(d -> ServiceDetailDto.DurationDto.builder()
                .durationId(d.getDurationId())
                .minutes(d.getMinutes())
                .label(d.getLabel() != null ? d.getLabel()
                        : ServiceDefaultResolutionService.formatReadableDurationLabel(d.getMinutes()))
                .price(d.getPrice())
                .originalPrice(d.getOriginalPrice())
                .workerPayout(d.getWorkerPayout())
                .isDefault(Boolean.TRUE.equals(d.getIsDefault()))
                .pricingMode(d.getPricingMode() != null ? d.getPricingMode() : "AUTO")
                .isPopular(Boolean.TRUE.equals(d.getIsPopular()))
                .active(Boolean.TRUE.equals(d.getIsActive()))
                .displayOrder(d.getDisplayOrder() != null ? d.getDisplayOrder() : 0)
                .build()).toList();
    }

    private boolean amountsEqual(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        return a.compareTo(b) == 0;
    }

    private String normalizePincode(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.replaceAll("\\D", "");
        return clean.length() == 6 ? clean : null;
    }

    private void syncServiceFeaturesFromTasks(ServiceEntity service, List<String> included, List<String> excluded) {
        if (featureRepository == null || service.getServiceId() == null) return;
        List<ServiceFeature> existing = featureRepository.findByService_ServiceIdOrderByDisplayOrderAsc(service.getServiceId());
        if (!existing.isEmpty()) {
            featureRepository.deleteAll(existing);
        }
        List<ServiceFeature> toSave = new ArrayList<>();
        int order = 1;
        if (included != null) {
            for (String task : included) {
                if (task == null || task.isBlank()) continue;
                toSave.add(ServiceFeature.builder()
                        .service(service)
                        .title(task.trim())
                        .isIncluded(true)
                        .displayOrder(order++)
                        .build());
            }
        }
        if (excluded != null) {
            for (String task : excluded) {
                if (task == null || task.isBlank()) continue;
                toSave.add(ServiceFeature.builder()
                        .service(service)
                        .title(task.trim())
                        .isIncluded(false)
                        .displayOrder(order++)
                        .build());
            }
        }
        if (!toSave.isEmpty()) {
            featureRepository.saveAll(toSave);
        }
    }

    private void syncPerServiceBookingSettings(ServiceEntity service) {
        if (bookingSettingsRepository == null || service.getServiceId() == null) return;
        BookingSettings settings = bookingSettingsRepository.findByService_ServiceId(service.getServiceId())
                .orElseGet(() -> BookingSettings.builder().service(service).build());
        settings.setSlotDurationMins(service.getMinDurationMinutes() != null ? service.getMinDurationMinutes() : 60);
        settings.setBufferDurationMins(service.getBufferDurationMinutes() != null ? service.getBufferDurationMinutes() : 15);
        settings.setAdvanceBookingDays(service.getAdvanceBookingDays() != null ? service.getAdvanceBookingDays() : 14);
        settings.setMinBookingNoticeMins(service.getMinNoticeMinutes() != null ? service.getMinNoticeMinutes() : 30);
        settings.setIsActive(Boolean.TRUE.equals(service.getIsActive()));
        bookingSettingsRepository.save(settings);
    }

    private void syncServicePincodesInternal(ServiceEntity service, boolean allPincodesEnabled, List<String> rawPincodes) {
        if (availablePincodeRepository == null || service.getServiceId() == null) return;
        availablePincodeRepository.deleteByServiceId(service.getServiceId());
        if (allPincodesEnabled || rawPincodes == null || rawPincodes.isEmpty()) return;

        Set<String> seen = new LinkedHashSet<>();
        for (String raw : rawPincodes) {
            String pin = normalizePincode(raw);
            if (pin == null || !seen.add(pin)) continue;
            ServiceablePincode globalPin = serviceablePincodeRepository != null
                    ? serviceablePincodeRepository.findFirstByPincode(pin).orElse(null)
                    : null;
            ServiceAvailablePincode sap = ServiceAvailablePincode.builder()
                    .service(service)
                    .pincode(pin)
                    .serviceablePincode(globalPin)
                    .city(globalPin != null ? globalPin.getCity() : null)
                    .state(globalPin != null ? globalPin.getState() : null)
                    .isActive(true)
                    .build();
            availablePincodeRepository.save(sap);
        }
    }

    private void syncApprovedWorkersInternal(ServiceEntity service, List<UUID> workerIds) {
        if (eligibilityRepository == null || workerRepository == null || service.getServiceId() == null) return;
        Set<UUID> targetSet = workerIds != null ? new LinkedHashSet<>(workerIds) : Collections.emptySet();

        List<WorkerServiceEligibility> existing = eligibilityRepository.findByService_ServiceIdOrderByUpdatedAtDesc(service.getServiceId());
        for (WorkerServiceEligibility link : existing) {
            UUID wId = link.getWorker() != null ? link.getWorker().getWorkerId() : null;
            if (wId != null && !targetSet.contains(wId) && link.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED) {
                link.setApprovalStatus(WorkerEligibilityApprovalStatus.REJECTED);
                link.setNotes("Removed from approved workers list by Admin");
                eligibilityRepository.save(link);
                removeWorkerDefaultSubServiceLink(link.getWorker(), service);
            }
        }

        for (UUID wId : targetSet) {
            if (wId == null) continue;
            Worker worker = workerRepository.findById(wId)
                    .or(() -> workerRepository.findByUser_UserId(wId))
                    .orElse(null);
            if (worker == null) continue;
            WorkerServiceEligibility link = eligibilityRepository
                    .findByWorker_WorkerIdAndService_ServiceId(worker.getWorkerId(), service.getServiceId())
                    .orElseGet(() -> WorkerServiceEligibility.builder()
                            .worker(worker)
                            .service(service)
                            .requestedBy("ADMIN")
                            .build());
            link.setApprovalStatus(WorkerEligibilityApprovalStatus.APPROVED);
            link.setApprovedAt(Instant.now());
            link.setNotes("Approved by Admin");
            eligibilityRepository.save(link);
            ensureWorkerDefaultSubServiceLink(worker, service);
        }
    }

    private void ensureWorkerDefaultSubServiceLink(Worker worker, ServiceEntity service) {
        if (worker == null || worker.getWorkerId() == null || service == null) return;
        try {
            SubService defaultSub = resolutionService.resolveDefaultSubService(service);
            if (!workerServiceLinkRepository.existsById_WorkerIdAndId_SubServiceId(worker.getWorkerId(), defaultSub.getSubServiceId())) {
                workerServiceLinkRepository.save(WorkerServiceLink.builder()
                        .id(WorkerServiceId.builder()
                                .workerId(worker.getWorkerId())
                                .subServiceId(defaultSub.getSubServiceId())
                                .build())
                        .worker(worker)
                        .subService(defaultSub)
                        .build());
            }
        } catch (Exception ignored) {
        }
    }

    private void removeWorkerDefaultSubServiceLink(Worker worker, ServiceEntity service) {
        if (worker == null || worker.getWorkerId() == null || service == null) return;
        try {
            List<SubService> subs = subServiceRepository.findByService_ServiceId(service.getServiceId());
            for (SubService sub : subs) {
                if (workerServiceLinkRepository.existsById_WorkerIdAndId_SubServiceId(worker.getWorkerId(), sub.getSubServiceId())) {
                    workerServiceLinkRepository.deleteById(WorkerServiceId.builder()
                            .workerId(worker.getWorkerId())
                            .subServiceId(sub.getSubServiceId())
                            .build());
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void recordOutboxIfAvailable(ServiceEntity service, String eventType) {
        if (syncService != null && service != null && service.getServiceId() != null) {
            syncService.recordServiceEvent(service, eventType);
        }
    }

    private WorkerEligibilitySummary mapEligibilitySummary(WorkerServiceEligibility link) {
        Worker w = link.getWorker();
        User u = w != null ? w.getUser() : null;
        return WorkerEligibilitySummary.builder()
                .eligibilityId(link.getId())
                .workerId(w != null ? w.getWorkerId() : null)
                .workerName(u != null ? u.getFullName() : "Worker")
                .phoneNumber(u != null ? u.getPhoneNumber() : null)
                .gender(w != null ? w.getGender() : null)
                .isVerified(w != null && Boolean.TRUE.equals(w.getIsVerified()))
                .isOnline(w != null && Boolean.TRUE.equals(w.getIsOnline()))
                .workingPincodes(w != null ? w.getWorkingPincodes() : null)
                .approvalStatus(link.getApprovalStatus())
                .requestedBy(link.getRequestedBy())
                .notes(link.getNotes())
                .approvedAt(link.getApprovedAt())
                .updatedAt(link.getUpdatedAt())
                .build();
    }

    private ServiceResponse mapServiceToResponse(ServiceEntity service, boolean serviceableForPincode) {
        List<SubServiceResponse> subServices = subServiceRepository.findByService_ServiceIdAndIsActiveTrue(service.getServiceId())
                .stream().map(this::mapSubServiceToResponse).collect(Collectors.toList());

        BigDecimal basePrice = resolutionService.resolveEffectiveBasePrice(service);
        int estimatedDur = resolutionService.resolveEffectiveMinutes(service);
        int minDur = service.getMinDurationMinutes() != null && service.getMinDurationMinutes() > 0
                ? service.getMinDurationMinutes() : estimatedDur;
        int maxDur = (service.getMaxDurationMinutes() != null && service.getMaxDurationMinutes() >= minDur)
                ? service.getMaxDurationMinutes()
                : Math.max(minDur, 240);
        UUID defaultSubId = service.getDefaultSubServiceId();
        if (defaultSubId == null && !subServices.isEmpty()) {
            defaultSubId = subServices.get(0).getSubServiceId();
        }
        List<String> bookingTypes = resolutionService.parseBookingTypes(service.getBookingTypes());
        List<String> availablePins = (availablePincodeRepository != null && Boolean.FALSE.equals(service.getAllPincodesEnabled()))
                ? availablePincodeRepository.findByService_ServiceIdAndIsActiveTrueOrderByPincodeAsc(service.getServiceId())
                        .stream().map(ServiceAvailablePincode::getPincode).toList()
                : Collections.emptyList();

        return ServiceResponse.builder()
                .serviceId(service.getServiceId())
                .serviceCode(service.getServiceCode())
                .status(service.getStatus())
                .name(service.getName())
                .slug(service.getSlug())
                .subtitle(service.getSubtitle())
                .shortDescription(service.getSubtitle())
                .description(service.getDescription())
                .imageUrl(service.getImageUrl())
                .bannerImageUrl(service.getBannerImage() != null ? service.getBannerImage() : service.getImageUrl())
                .basePrice(basePrice)
                .startingPrice(service.getStartingPrice() != null ? service.getStartingPrice() : basePrice)
                .mrp(service.getMrp())
                .estimatedMinutes(estimatedDur)
                .minDurationMinutes(minDur)
                .maxDurationMinutes(maxDur)
                .additionalIntervalMinutes(service.getAdditionalIntervalMinutes() != null ? service.getAdditionalIntervalMinutes() : 30)
                .additionalIntervalPrice(service.getAdditionalIntervalPrice() != null ? service.getAdditionalIntervalPrice() : BigDecimal.ZERO)
                .durationUnit(service.getDurationUnit() != null ? service.getDurationUnit() : "MINUTES")
                .durationIntervalMinutes(service.getDurationIntervalMinutes() != null ? service.getDurationIntervalMinutes() : 30)
                .defaultDurationMinutes(service.getDefaultDurationMinutes() != null ? service.getDefaultDurationMinutes() : minDur)
                .hourlyPrice(service.getHourlyPrice())
                .allowAdditionalTime(service.getAllowAdditionalTime() == null || Boolean.TRUE.equals(service.getAllowAdditionalTime()))
                .maxExtensionMinutes(service.getMaxExtensionMinutes() != null ? service.getMaxExtensionMinutes() : 120)
                .workerBufferMinutes(service.getBufferDurationMinutes() != null ? service.getBufferDurationMinutes() : 15)
                .gstPercentage(service.getGstPercentage() != null ? service.getGstPercentage() : BigDecimal.ZERO)
                .workerPayout(service.getWorkerPayout())
                .platformCommission(service.getPlatformCommission())
                .requireConfirmedQuote(Boolean.TRUE.equals(service.getRequireConfirmedQuote())
                        || service.getPricingType() == PricingModel.STARTING_FROM)
                .pricingType(service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED)
                .rating(service.getRating())
                .totalReviews(service.getTotalReviews())
                .isActive(service.getIsActive())
                .isFeatured(Boolean.TRUE.equals(service.getIsFeatured()))
                .displayOrder(service.getDisplayOrder() != null ? service.getDisplayOrder() : 0)
                .bookingTypes(bookingTypes)
                .instantBookingEnabled(service.getInstantBookingEnabled() != null ? service.getInstantBookingEnabled() : bookingTypes.contains("INSTANT"))
                .scheduledBookingEnabled(service.getScheduledBookingEnabled() != null ? service.getScheduledBookingEnabled() : bookingTypes.contains("SCHEDULED"))
                .advanceBookingDays(service.getAdvanceBookingDays() != null ? service.getAdvanceBookingDays() : 14)
                .minNoticeMinutes(service.getMinNoticeMinutes() != null ? service.getMinNoticeMinutes() : 30)
                .bufferDurationMinutes(service.getBufferDurationMinutes() != null ? service.getBufferDurationMinutes() : 15)
                .cancellationPolicy(service.getCancellationPolicy())
                .includedTasks(resolutionService.parseStringListJson(service.getIncludedTasksJson()))
                .excludedTasks(resolutionService.parseStringListJson(service.getExcludedTasksJson()))
                .eligibleSkills(resolutionService.parseStringListJson(service.getEligibleSkillsJson()))
                .genderPreference(service.getGenderPreference())
                .equipmentRequirements(service.getEquipmentRequirements())
                .requireCompletionPhoto(Boolean.TRUE.equals(service.getRequireCompletionPhoto()))
                .requireStartPin(service.getRequireStartPin() != null ? service.getRequireStartPin() : true)
                .allPincodesEnabled(service.getAllPincodesEnabled() != null ? service.getAllPincodesEnabled() : true)
                .availablePincodes(availablePins)
                .serviceableForPincode(serviceableForPincode)
                .pricingVersion(service.getPricingVersion() != null ? service.getPricingVersion() : 1)
                .defaultSubServiceId(defaultSubId)
                .createdAt(service.getCreatedAt())
                .updatedAt(service.getUpdatedAt())
                .durations(loadDurationDtos(service.getServiceId(), true))
                .durationOptions(loadDurationDtos(service.getServiceId(), true))
                .subServices(subServices)
                .build();
    }

    private BookableServiceAdminResponse mapServiceToAdminResponse(ServiceEntity service) {
        List<ServiceDetailDto.DurationDto> allDurations = loadDurationDtos(service.getServiceId(), false);
        List<SubService> allSubs = subServiceRepository.findByService_ServiceId(service.getServiceId());
        BigDecimal basePrice = resolutionService.resolveEffectiveBasePrice(service);
        int estimatedDur = resolutionService.resolveEffectiveMinutes(service);
        int minDur = service.getMinDurationMinutes() != null && service.getMinDurationMinutes() > 0
                ? service.getMinDurationMinutes() : estimatedDur;
        int maxDur = (service.getMaxDurationMinutes() != null && service.getMaxDurationMinutes() >= minDur)
                ? service.getMaxDurationMinutes()
                : Math.max(minDur, 240);

        UUID defaultSubId = service.getDefaultSubServiceId();
        if (defaultSubId == null && !allSubs.isEmpty()) {
            defaultSubId = allSubs.stream()
                    .filter(s -> Boolean.TRUE.equals(s.getIsDefault()))
                    .map(SubService::getSubServiceId)
                    .findFirst()
                    .orElse(allSubs.get(0).getSubServiceId());
        }

        List<String> availablePins = availablePincodeRepository != null
                ? availablePincodeRepository.findByService_ServiceIdAndIsActiveTrueOrderByPincodeAsc(service.getServiceId())
                        .stream().map(ServiceAvailablePincode::getPincode).toList()
                : Collections.emptyList();

        List<WorkerEligibilitySummary> workerEligibilities = eligibilityRepository != null
                ? eligibilityRepository.findByServiceWithWorker(service.getServiceId()).stream()
                        .map(this::mapEligibilitySummary).toList()
                : Collections.emptyList();

        List<UUID> approvedWorkerIds = workerEligibilities.stream()
                .filter(we -> we.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED && we.getWorkerId() != null)
                .map(WorkerEligibilitySummary::getWorkerId)
                .toList();

        List<String> included = resolutionService.parseStringListJson(service.getIncludedTasksJson());
        List<String> excluded = resolutionService.parseStringListJson(service.getExcludedTasksJson());
        if (included.isEmpty() && excluded.isEmpty() && featureRepository != null) {
            List<ServiceFeature> feats = featureRepository.findByService_ServiceIdOrderByDisplayOrderAsc(service.getServiceId());
            included = feats.stream().filter(f -> Boolean.TRUE.equals(f.getIsIncluded())).map(ServiceFeature::getTitle).toList();
            excluded = feats.stream().filter(f -> !Boolean.TRUE.equals(f.getIsIncluded())).map(ServiceFeature::getTitle).toList();
        }

        PayoutSplit split = resolvePayoutAndCommission(basePrice, service.getWorkerPayout());
        List<String> bookingTypes = resolutionService.parseBookingTypes(service.getBookingTypes());

        return BookableServiceAdminResponse.builder()
                .serviceId(service.getServiceId())
                .serviceCode(service.getServiceCode())
                .status(service.getStatus() != null ? service.getStatus() : ServiceStatus.PUBLISHED)
                .name(service.getName())
                .slug(service.getSlug())
                .description(service.getDescription())
                .shortDescription(service.getSubtitle())
                .imageUrl(service.getImageUrl())
                .bannerImageUrl(service.getBannerImage())
                .includedTasks(included)
                .excludedTasks(excluded)
                .basePrice(basePrice)
                .startingPrice(service.getStartingPrice() != null ? service.getStartingPrice() : basePrice)
                .mrp(service.getMrp())
                .estimatedMinutes(estimatedDur)
                .minDurationMinutes(minDur)
                .maxDurationMinutes(maxDur)
                .additionalIntervalMinutes(service.getAdditionalIntervalMinutes() != null ? service.getAdditionalIntervalMinutes() : 30)
                .additionalIntervalPrice(service.getAdditionalIntervalPrice() != null ? service.getAdditionalIntervalPrice() : BigDecimal.ZERO)
                .durationUnit(service.getDurationUnit() != null ? service.getDurationUnit() : "MINUTES")
                .durationIntervalMinutes(service.getDurationIntervalMinutes() != null ? service.getDurationIntervalMinutes() : 30)
                .defaultDurationMinutes(service.getDefaultDurationMinutes() != null ? service.getDefaultDurationMinutes() : minDur)
                .hourlyPrice(service.getHourlyPrice())
                .allowAdditionalTime(service.getAllowAdditionalTime() == null || Boolean.TRUE.equals(service.getAllowAdditionalTime()))
                .maxExtensionMinutes(service.getMaxExtensionMinutes() != null ? service.getMaxExtensionMinutes() : 120)
                .workerBufferMinutes(service.getBufferDurationMinutes() != null ? service.getBufferDurationMinutes() : 15)
                .durations(allDurations)
                .durationOptions(allDurations)
                .gstPercentage(service.getGstPercentage() != null ? service.getGstPercentage() : BigDecimal.ZERO)
                .workerPayout(split.workerPayout())
                .platformCommission(split.platformCommission())
                .requireConfirmedQuote(Boolean.TRUE.equals(service.getRequireConfirmedQuote())
                        || service.getPricingType() == PricingModel.STARTING_FROM)
                .pricingType(service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED)
                .isActive(service.getIsActive())
                .isFeatured(Boolean.TRUE.equals(service.getIsFeatured()))
                .displayOrder(service.getDisplayOrder() != null ? service.getDisplayOrder() : 0)
                .bookingTypes(bookingTypes)
                .instantBookingEnabled(service.getInstantBookingEnabled() != null ? service.getInstantBookingEnabled() : bookingTypes.contains("INSTANT"))
                .scheduledBookingEnabled(service.getScheduledBookingEnabled() != null ? service.getScheduledBookingEnabled() : bookingTypes.contains("SCHEDULED"))
                .advanceBookingDays(service.getAdvanceBookingDays() != null ? service.getAdvanceBookingDays() : 14)
                .minNoticeMinutes(service.getMinNoticeMinutes() != null ? service.getMinNoticeMinutes() : 30)
                .bufferDurationMinutes(service.getBufferDurationMinutes() != null ? service.getBufferDurationMinutes() : 15)
                .cancellationPolicy(service.getCancellationPolicy())
                .eligibleSkills(resolutionService.parseStringListJson(service.getEligibleSkillsJson()))
                .genderPreference(service.getGenderPreference() != null ? service.getGenderPreference() : GenderPreference.ANY)
                .equipmentRequirements(service.getEquipmentRequirements())
                .requireCompletionPhoto(Boolean.TRUE.equals(service.getRequireCompletionPhoto()))
                .requireStartPin(service.getRequireStartPin() != null ? service.getRequireStartPin() : true)
                .allPincodesEnabled(service.getAllPincodesEnabled() != null ? service.getAllPincodesEnabled() : true)
                .availablePincodes(availablePins)
                .approvedWorkerIds(approvedWorkerIds)
                .workerEligibilities(workerEligibilities)
                .pricingVersion(service.getPricingVersion() != null ? service.getPricingVersion() : 1)
                .version(service.getVersion() != null ? service.getVersion() : 0L)
                .publishedAt(service.getPublishedAt())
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
