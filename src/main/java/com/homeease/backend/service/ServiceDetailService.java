package com.homeease.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingDto.AddonRequestItem;
import com.homeease.backend.dto.BookingDto.SubServiceRequestItem;
import com.homeease.backend.dto.CatalogDto.AddonResponse;
import com.homeease.backend.dto.ServiceDetailDto.*;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.DiscountModel;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
public class ServiceDetailService {

    private static final Logger log = LoggerFactory.getLogger(ServiceDetailService.class);
    private static final BigDecimal GST_RATE = new BigDecimal("0.18");
    private static final BigDecimal STANDARD_CONVENIENCE_FEE = new BigDecimal("49.00");

    private final ServiceRepository serviceRepository;
    private final ServiceDurationRepository durationRepository;
    private final ServicePackageRepository packageRepository;
    private final ServiceFeatureRepository featureRepository;
    private final ServiceHowItWorksRepository howItWorksRepository;
    private final ServiceInstructionRepository instructionRepository;
    private final ServiceImageRepository imageRepository;
    private final SubServiceRepository subServiceRepository;
    private final ObjectMapper objectMapper;
    private final ServiceAddonRepository addonRepository;
    private final CouponRepository couponRepository;
    private final ServiceDefaultResolutionService resolutionService;
    private final ServiceAvailablePincodeRepository serviceAvailablePincodeRepository;

    @Autowired(required = false)
    private ServiceCatalogSyncService syncService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    public ServiceDetailService(
            ServiceRepository serviceRepository,
            ServiceDurationRepository durationRepository,
            ServicePackageRepository packageRepository,
            ServiceFeatureRepository featureRepository,
            ServiceHowItWorksRepository howItWorksRepository,
            ServiceInstructionRepository instructionRepository,
            ServiceImageRepository imageRepository,
            SubServiceRepository subServiceRepository,
            ObjectMapper objectMapper) {
        this(serviceRepository, durationRepository, packageRepository, featureRepository,
                howItWorksRepository, instructionRepository, imageRepository, subServiceRepository,
                objectMapper, null, null, new ServiceDefaultResolutionService(serviceRepository, subServiceRepository), null);
    }

    @Autowired
    public ServiceDetailService(
            ServiceRepository serviceRepository,
            ServiceDurationRepository durationRepository,
            ServicePackageRepository packageRepository,
            ServiceFeatureRepository featureRepository,
            ServiceHowItWorksRepository howItWorksRepository,
            ServiceInstructionRepository instructionRepository,
            ServiceImageRepository imageRepository,
            SubServiceRepository subServiceRepository,
            ObjectMapper objectMapper,
            ServiceAddonRepository addonRepository,
            CouponRepository couponRepository,
            ServiceDefaultResolutionService resolutionService,
            @Autowired(required = false) ServiceAvailablePincodeRepository serviceAvailablePincodeRepository) {
        this.serviceRepository = serviceRepository;
        this.durationRepository = durationRepository;
        this.packageRepository = packageRepository;
        this.featureRepository = featureRepository;
        this.howItWorksRepository = howItWorksRepository;
        this.instructionRepository = instructionRepository;
        this.imageRepository = imageRepository;
        this.subServiceRepository = subServiceRepository;
        this.objectMapper = objectMapper;
        this.addonRepository = addonRepository;
        this.couponRepository = couponRepository;
        this.resolutionService = resolutionService != null
                ? resolutionService
                : new ServiceDefaultResolutionService(serviceRepository, subServiceRepository);
        this.serviceAvailablePincodeRepository = serviceAvailablePincodeRepository;
    }

    /**
     * Get complete dynamic service detail by service ID (Redis read-through outside DB TX).
     */
    public ServiceDetailResponse getServiceDetail(UUID serviceId) {
        if (syncService != null) {
            ServiceDetailResponse cached = syncService.readCache(
                    syncService.detailCacheKey(serviceId),
                    new TypeReference<ServiceDetailResponse>() {});
            if (cached != null) {
                return cached;
            }
        }
        ServiceDetailResponse response;
        if (transactionManager != null) {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setReadOnly(true);
            response = tt.execute(status -> loadServiceDetailFromDb(serviceId));
        } else {
            response = loadServiceDetailFromDb(serviceId);
        }
        if (syncService != null && response != null) {
            syncService.writeCache(syncService.detailCacheKey(serviceId), response);
        }
        return response;
    }

    private ServiceDetailResponse loadServiceDetailFromDb(UUID serviceId) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found with id: " + serviceId));

        // 1. Durations
        List<ServiceDuration> durationEntities = durationRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAscMinutesAsc(serviceId);
        List<DurationDto> durations = durationEntities.stream()
                .map(d -> DurationDto.builder()
                        .durationId(d.getDurationId())
                        .minutes(d.getMinutes())
                        .label(d.getLabel() != null ? d.getLabel() : ServiceDefaultResolutionService.formatReadableDurationLabel(d.getMinutes()))
                        .price(d.getPrice())
                        .originalPrice(d.getOriginalPrice())
                        .workerPayout(d.getWorkerPayout())
                        .isDefault(Boolean.TRUE.equals(d.getIsDefault()))
                        .pricingMode(d.getPricingMode() != null ? d.getPricingMode() : "AUTO")
                        .isPopular(Boolean.TRUE.equals(d.getIsPopular()))
                        .active(Boolean.TRUE.equals(d.getIsActive()))
                        .displayOrder(d.getDisplayOrder() != null ? d.getDisplayOrder() : 0)
                        .build())
                .collect(Collectors.toList());

        // 2. Packages
        List<ServicePackage> packageEntities = packageRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAsc(serviceId);
        List<PackageDto> packages = packageEntities.stream()
                .map(p -> {
                    List<String> inclusions = parseInclusions(p.getInclusions());
                    return PackageDto.builder()
                            .packageId(p.getPackageId())
                            .name(p.getName())
                            .description(p.getDescription())
                            .price(p.getPrice())
                            .originalPrice(p.getOriginalPrice())
                            .durationMins(p.getDurationMins())
                            .inclusions(inclusions)
                            .active(p.getIsActive())
                            .displayOrder(p.getDisplayOrder())
                            .build();
                })
                .collect(Collectors.toList());

        // 3. Features & What's Included / Excluded
        List<ServiceFeature> featureEntities = featureRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId);
        List<FeatureDto> features = featureEntities.stream()
                .map(f -> FeatureDto.builder()
                        .featureId(f.getFeatureId())
                        .title(f.getTitle())
                        .description(f.getDescription())
                        .iconUrl(f.getIconUrl())
                        .isIncluded(f.getIsIncluded())
                        .displayOrder(f.getDisplayOrder())
                        .build())
                .collect(Collectors.toList());

        // 4. How It Works Steps
        List<ServiceHowItWorks> howItWorksEntities = howItWorksRepository.findByService_ServiceIdOrderByStepNumberAsc(serviceId);
        List<HowItWorksDto> howItWorks = howItWorksEntities.stream()
                .map(h -> HowItWorksDto.builder()
                        .stepId(h.getStepId())
                        .stepNumber(h.getStepNumber())
                        .title(h.getTitle())
                        .description(h.getDescription())
                        .iconUrl(h.getIconUrl())
                        .build())
                .collect(Collectors.toList());

        // 5. Instructions & Things to Know
        List<ServiceInstruction> instructionEntities = instructionRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId);
        List<InstructionDto> instructions = instructionEntities.stream()
                .map(i -> InstructionDto.builder()
                        .instructionId(i.getInstructionId())
                        .title(i.getTitle())
                        .description(i.getDescription())
                        .displayOrder(i.getDisplayOrder())
                        .build())
                .collect(Collectors.toList());

        // 6. Gallery / Banner Images
        List<ServiceImage> imageEntities = imageRepository.findByService_ServiceIdOrderByDisplayOrderAsc(serviceId);
        List<ImageDto> galleryImages = imageEntities.stream()
                .map(img -> ImageDto.builder()
                        .imageId(img.getImageId())
                        .imageUrl(img.getImageUrl())
                        .caption(img.getCaption())
                        .isBanner(img.getIsBanner())
                        .displayOrder(img.getDisplayOrder())
                        .build())
                .collect(Collectors.toList());

        // 7. Sub-Services (backward-compatibility)
        List<SubService> subServiceEntities = subServiceRepository.findByService_ServiceIdAndIsActiveTrue(serviceId);
        List<SubServiceResponseItem> subServices = subServiceEntities.stream()
                .map(sub -> SubServiceResponseItem.builder()
                        .subServiceId(sub.getSubServiceId())
                        .name(sub.getName())
                        .pricingType(sub.getPricingType() != null ? sub.getPricingType().name() : "FIXED")
                        .basePrice(sub.getBasePrice())
                        .unitLabel(sub.getUnitLabel())
                        .estimatedMins(sub.getEstimatedMins())
                        .imageUrl(sub.getImageUrl())
                        .isActive(sub.getIsActive())
                        .build())
                .collect(Collectors.toList());

        // 8. Canonical base price & starting price calculation
        BigDecimal effectiveBasePrice = resolutionService.resolveEffectiveBasePrice(service);
        BigDecimal startingPrice = service.getStartingPrice();
        if (effectiveBasePrice.compareTo(BigDecimal.ZERO) > 0) {
            startingPrice = (startingPrice != null && startingPrice.compareTo(BigDecimal.ZERO) > 0)
                    ? startingPrice.min(effectiveBasePrice)
                    : effectiveBasePrice;
        }
        if (startingPrice == null || startingPrice.compareTo(BigDecimal.ZERO) <= 0) {
            BigDecimal minDuration = durations.stream().map(DurationDto::getPrice).min(BigDecimal::compareTo).orElse(null);
            BigDecimal minSub = subServices.stream().map(SubServiceResponseItem::getBasePrice).min(BigDecimal::compareTo).orElse(null);
            if (minDuration != null && minSub != null) {
                startingPrice = minDuration.min(minSub);
            } else if (minDuration != null) {
                startingPrice = minDuration;
            } else if (minSub != null) {
                startingPrice = minSub;
            } else {
                startingPrice = effectiveBasePrice;
            }
        }

        // 8b. Service-level addons
        List<AddonResponse> addons = Collections.emptyList();
        if (addonRepository != null) {
            addons = addonRepository.findAllActiveForService(serviceId).stream()
                    .map(a -> AddonResponse.builder()
                            .addonId(a.getAddonId())
                            .serviceId(serviceId)
                            .subServiceId(a.getSubService() != null ? a.getSubService().getSubServiceId() : null)
                            .name(a.getName())
                            .price(a.getPrice())
                            .isActive(a.getIsActive())
                            .build())
                    .collect(Collectors.toList());
        }

        // 9. Booking Types & Default Sub-Service
        List<String> bookingTypes = resolutionService.parseBookingTypes(service.getBookingTypes());
        UUID defaultSubId = service.getDefaultSubServiceId();
        if (defaultSubId == null && !subServices.isEmpty()) {
            defaultSubId = subServices.get(0).getSubServiceId();
        }
        int estimatedMins = resolutionService.resolveEffectiveMinutes(service);

        // 10. Service Availability
        ServiceAvailabilityDto availability = ServiceAvailabilityDto.builder()
                .isAvailableNow(service.getIsActive())
                .nextAvailableSlot(Boolean.TRUE.equals(service.getIsActive()) ? "Today, within 20 mins" : "Currently unavailable")
                .instantEtaMinutes(Boolean.TRUE.equals(service.getIsActive()) ? 18 : null)
                .build();

        List<String> includedTasks = resolutionService.parseStringListJson(service.getIncludedTasksJson());
        if (includedTasks.isEmpty() && !features.isEmpty()) {
            includedTasks = features.stream()
                    .filter(f -> Boolean.TRUE.equals(f.getIsIncluded()))
                    .map(FeatureDto::getTitle)
                    .filter(Objects::nonNull)
                    .toList();
        }
        List<String> excludedTasks = resolutionService.parseStringListJson(service.getExcludedTasksJson());
        if (excludedTasks.isEmpty() && !features.isEmpty()) {
            excludedTasks = features.stream()
                    .filter(f -> !Boolean.TRUE.equals(f.getIsIncluded()))
                    .map(FeatureDto::getTitle)
                    .filter(Objects::nonNull)
                    .toList();
        }
        List<String> eligibleSkills = resolutionService.parseStringListJson(service.getEligibleSkillsJson());
        List<String> availablePincodes = serviceAvailablePincodeRepository != null
                ? serviceAvailablePincodeRepository.findByService_ServiceIdAndIsActiveTrueOrderByPincodeAsc(serviceId)
                        .stream().map(ServiceAvailablePincode::getPincode).toList()
                : Collections.emptyList();

        int minDur = (service.getMinDurationMinutes() != null && service.getMinDurationMinutes() > 0)
                ? service.getMinDurationMinutes()
                : estimatedMins;
        int maxDur = (service.getMaxDurationMinutes() != null && service.getMaxDurationMinutes() >= minDur)
                ? service.getMaxDurationMinutes()
                : Math.max(minDur, 240);

        return ServiceDetailResponse.builder()
                .serviceId(service.getServiceId())
                .serviceCode(service.getServiceCode())
                .status(service.getStatus())
                .serviceName(service.getName())
                .slug(service.getSlug())
                .subtitle(service.getSubtitle() != null ? service.getSubtitle() : service.getDescription())
                .shortDescription(service.getSubtitle())
                .description(service.getDescription())
                .imageUrl(service.getImageUrl())
                .bannerImage(service.getBannerImage() != null ? service.getBannerImage() : service.getImageUrl())
                .bannerImageUrl(service.getBannerImage() != null ? service.getBannerImage() : service.getImageUrl())
                .rating(service.getRating() != null ? service.getRating() : new BigDecimal("4.8"))
                .totalReviews(service.getTotalReviews() != null ? service.getTotalReviews() : 0)
                .basePrice(effectiveBasePrice)
                .startingPrice(startingPrice)
                .mrp(service.getMrp())
                .estimatedMinutes(estimatedMins)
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
                .isActive(service.getIsActive())
                .isFeatured(Boolean.TRUE.equals(service.getIsFeatured()))
                .displayOrder(service.getDisplayOrder() != null ? service.getDisplayOrder() : 0)
                .defaultSubServiceId(defaultSubId)
                .bookingTypes(bookingTypes)
                .instantBookingEnabled(service.getInstantBookingEnabled() != null ? service.getInstantBookingEnabled() : bookingTypes.contains("INSTANT"))
                .scheduledBookingEnabled(service.getScheduledBookingEnabled() != null ? service.getScheduledBookingEnabled() : bookingTypes.contains("SCHEDULED"))
                .advanceBookingDays(service.getAdvanceBookingDays() != null ? service.getAdvanceBookingDays() : 14)
                .minNoticeMinutes(service.getMinNoticeMinutes() != null ? service.getMinNoticeMinutes() : 30)
                .bufferDurationMinutes(service.getBufferDurationMinutes() != null ? service.getBufferDurationMinutes() : 15)
                .cancellationPolicy(service.getCancellationPolicy() != null
                        ? service.getCancellationPolicy()
                        : "Free cancellation up to 2 hours before scheduled slot.")
                .includedTasks(includedTasks)
                .excludedTasks(excludedTasks)
                .eligibleSkills(eligibleSkills)
                .genderPreference(service.getGenderPreference())
                .equipmentRequirements(service.getEquipmentRequirements())
                .requireCompletionPhoto(Boolean.TRUE.equals(service.getRequireCompletionPhoto()))
                .requireStartPin(service.getRequireStartPin() != null ? service.getRequireStartPin() : true)
                .allPincodesEnabled(service.getAllPincodesEnabled() != null ? service.getAllPincodesEnabled() : true)
                .availablePincodes(availablePincodes)
                .pricingVersion(service.getPricingVersion() != null ? service.getPricingVersion() : 1)
                .serviceAvailability(availability)
                .durations(durations)
                .durationOptions(durations)
                .packages(packages)
                .features(features)
                .howItWorks(howItWorks)
                .instructions(instructions)
                .galleryImages(galleryImages)
                .addons(addons)
                .subServices(subServices)
                .createdAt(service.getCreatedAt())
                .updatedAt(service.getUpdatedAt())
                .build();
    }

    @Transactional(readOnly = true)
    public ResolvedServiceResponse resolveServiceForBooking(UUID serviceId) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        SubService defaultSub = resolutionService.resolveDefaultSubService(service);
        int minDur = (service.getMinDurationMinutes() != null && service.getMinDurationMinutes() > 0)
                ? service.getMinDurationMinutes()
                : resolutionService.resolveEffectiveMinutes(service);
        return ResolvedServiceResponse.builder()
                .serviceId(service.getServiceId())
                .serviceCode(service.getServiceCode())
                .name(service.getName())
                .slug(service.getSlug())
                .defaultSubServiceId(defaultSub.getSubServiceId())
                .basePrice(resolutionService.resolveEffectiveBasePrice(service))
                .estimatedMinutes(minDur)
                .minDurationMinutes(minDur)
                .maxDurationMinutes(service.getMaxDurationMinutes() != null ? service.getMaxDurationMinutes() : Math.max(minDur, 240))
                .pricingType(service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED)
                .pricingVersion(service.getPricingVersion() != null ? service.getPricingVersion() : 1)
                .bookingTypes(resolutionService.parseBookingTypes(service.getBookingTypes()))
                .isActive(service.getIsActive())
                .imageUrl(service.getImageUrl())
                .build();
    }

    @Transactional(readOnly = true)
    public ServiceQuoteResponse calculateQuote(UUID serviceId, ServiceQuoteRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        if (!Boolean.TRUE.equals(service.getIsActive())) {
            throw new BadRequestException("Service '" + service.getName() + "' is currently unavailable.");
        }

        List<SubServiceRequestItem> subReq = (req != null && req.getSubServiceId() != null)
                ? List.of(SubServiceRequestItem.builder()
                        .subServiceId(req.getSubServiceId())
                        .quantity(req.getQuantity() != null ? req.getQuantity() : 1)
                        .build())
                : null;

        int qty = (req != null && req.getQuantity() != null && req.getQuantity() > 0) ? req.getQuantity() : 1;
        ServiceDefaultResolutionService.ResolvedBookingPricing resolved = resolutionService.resolveLineItemsAndPrice(
                service,
                null,
                subReq,
                qty,
                req != null ? req.getDurationId() : null,
                req != null ? req.getRequestedDurationMinutes() : null,
                req != null ? req.getPackageId() : null,
                req != null ? req.getAddons() : null,
                req != null ? req.getCouponCode() : null,
                req != null ? req.getPincode() : null,
                null, // quote returns latest pricing without failing with 409; indicates priceChanged instead
                req != null ? req.getQuoteConfirmed() : null,
                req != null ? req.getConfirmedQuoteAmount() : null,
                false,
                false);

        boolean priceChanged = req != null
                && req.getExpectedPricingVersion() != null
                && !req.getExpectedPricingVersion().equals(resolved.pricingVersion());
        boolean requireQuote = Boolean.TRUE.equals(service.getRequireConfirmedQuote())
                || service.getPricingType() == PricingModel.STARTING_FROM;
        boolean quoteConfirmed = Boolean.TRUE.equals(req != null ? req.getQuoteConfirmed() : null)
                && resolved.confirmedQuoteAmount() != null;

        return ServiceQuoteResponse.builder()
                .serviceId(serviceId)
                .serviceName(service.getName())
                .defaultSubServiceId(resolved.firstSubServiceId())
                .pricingVersion(resolved.pricingVersion())
                .pricingType(service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED)
                .quantity(qty)
                .unitPrice(resolved.unitPrice())
                .mrp(service.getMrp())
                .baseSubtotal(resolved.baseSubtotal())
                .additionalDurationMinutes(resolved.additionalDurationMinutes())
                .additionalDurationCharge(resolved.additionalDurationCharge())
                .addonTotal(resolved.addonTotal())
                .discountAmount(resolved.discountAmount())
                .platformFee(BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP))
                .gstPercentage(resolved.gstPercentage())
                .taxAmount(resolved.taxAmount())
                .workerPayout(resolved.workerPayout())
                .platformCommission(resolved.platformCommission())
                .totalPayable(resolved.totalAmount())
                .estimatedMinutes(resolved.totalEstimatedMins())
                .requireConfirmedQuote(requireQuote)
                .quoteConfirmed(quoteConfirmed)
                .confirmedQuoteAmount(resolved.confirmedQuoteAmount())
                .priceChanged(priceChanged)
                .quotedAt(Instant.now())
                .couponApplied(resolved.appliedCoupon() != null)
                .couponCode(resolved.appliedCoupon() != null ? resolved.appliedCoupon().getCode() : null)
                .couponMessage(resolved.couponMessage())
                .build();
    }

    private List<String> parseInclusions(String json) {
        if (json == null || json.trim().isEmpty()) {
            return Collections.emptyList();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            log.warn("Failed to parse inclusions JSON: {}", json);
            return Collections.emptyList();
        }
    }
}

