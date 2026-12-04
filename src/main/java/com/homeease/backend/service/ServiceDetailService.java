package com.homeease.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingDto.AddonRequestItem;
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
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Transactional(readOnly = true)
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
                objectMapper, null, null, new ServiceDefaultResolutionService(serviceRepository, subServiceRepository));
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
            ServiceDefaultResolutionService resolutionService) {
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
    }

    /**
     * Get complete dynamic service detail by service ID (Pronto / Urban Company style)
     */
    public ServiceDetailResponse getServiceDetail(UUID serviceId) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found with id: " + serviceId));

        // 1. Durations
        List<ServiceDuration> durationEntities = durationRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAscMinutesAsc(serviceId);
        List<DurationDto> durations = durationEntities.stream()
                .map(d -> DurationDto.builder()
                        .durationId(d.getDurationId())
                        .minutes(d.getMinutes())
                        .label(d.getLabel() != null ? d.getLabel() : (d.getMinutes() + " Mins"))
                        .price(d.getPrice())
                        .originalPrice(d.getOriginalPrice())
                        .isPopular(d.getIsPopular())
                        .active(d.getIsActive())
                        .displayOrder(d.getDisplayOrder())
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

        return ServiceDetailResponse.builder()
                .serviceId(service.getServiceId())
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
                .estimatedMinutes(estimatedMins)
                .pricingType(service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED)
                .isActive(service.getIsActive())
                .isFeatured(Boolean.TRUE.equals(service.getIsFeatured()))
                .displayOrder(service.getDisplayOrder() != null ? service.getDisplayOrder() : 0)
                .defaultSubServiceId(defaultSubId)
                .bookingTypes(bookingTypes)
                .cancellationPolicy(service.getCancellationPolicy() != null
                        ? service.getCancellationPolicy()
                        : "Free cancellation up to 2 hours before scheduled slot.")
                .serviceAvailability(availability)
                .durations(durations)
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

    public ResolvedServiceResponse resolveServiceForBooking(UUID serviceId) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        SubService defaultSub = resolutionService.resolveDefaultSubService(service);
        return ResolvedServiceResponse.builder()
                .serviceId(service.getServiceId())
                .name(service.getName())
                .slug(service.getSlug())
                .defaultSubServiceId(defaultSub.getSubServiceId())
                .basePrice(resolutionService.resolveEffectiveBasePrice(service))
                .estimatedMinutes(resolutionService.resolveEffectiveMinutes(service))
                .pricingType(service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED)
                .bookingTypes(resolutionService.parseBookingTypes(service.getBookingTypes()))
                .isActive(service.getIsActive())
                .imageUrl(service.getImageUrl())
                .build();
    }

    public ServiceQuoteResponse calculateQuote(UUID serviceId, ServiceQuoteRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        if (!Boolean.TRUE.equals(service.getIsActive())) {
            throw new BadRequestException("Service '" + service.getName() + "' is currently unavailable.");
        }

        SubService resolvedSub = resolutionService.validateAndResolveSubService(
                service, req != null ? req.getSubServiceId() : null, null);

        int qty = (req != null && req.getQuantity() != null && req.getQuantity() > 0) ? req.getQuantity() : 1;
        BigDecimal unitPrice = resolutionService.resolveEffectiveBasePrice(service);
        int estimatedMinutes = resolutionService.resolveEffectiveMinutes(service);

        if (req != null && req.getPackageId() != null) {
            ServicePackage pkg = packageRepository.findByPackageIdAndService_ServiceId(req.getPackageId(), serviceId)
                    .orElseThrow(() -> new BadRequestException("Selected package does not belong to service " + serviceId));
            if (!Boolean.TRUE.equals(pkg.getIsActive())) {
                throw new BadRequestException("Selected service package is currently inactive.");
            }
            unitPrice = pkg.getPrice();
            if (pkg.getDurationMins() != null && pkg.getDurationMins() > 0) {
                estimatedMinutes = pkg.getDurationMins();
            }
        } else if (req != null && req.getDurationId() != null) {
            ServiceDuration dur = durationRepository.findByDurationIdAndService_ServiceId(req.getDurationId(), serviceId)
                    .orElseThrow(() -> new BadRequestException("Selected duration does not belong to service " + serviceId));
            if (!Boolean.TRUE.equals(dur.getIsActive())) {
                throw new BadRequestException("Selected duration is currently inactive.");
            }
            unitPrice = dur.getPrice();
            if (dur.getMinutes() != null && dur.getMinutes() > 0) {
                estimatedMinutes = dur.getMinutes();
            }
        } else if (req != null && req.getSubServiceId() != null) {
            unitPrice = resolvedSub.getBasePrice();
            if (resolvedSub.getEstimatedMins() != null && resolvedSub.getEstimatedMins() > 0) {
                estimatedMinutes = resolvedSub.getEstimatedMins();
            }
        }

        BigDecimal baseSubtotal = unitPrice.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal addonTotal = BigDecimal.ZERO;

        if (req != null && req.getAddons() != null && addonRepository != null) {
            for (AddonRequestItem addonReq : req.getAddons()) {
                if (addonReq == null || addonReq.getAddonId() == null) continue;
                int addonQty = (addonReq.getQuantity() != null && addonReq.getQuantity() > 0) ? addonReq.getQuantity() : 1;
                ServiceAddon addon = addonRepository.findById(addonReq.getAddonId())
                        .orElseThrow(() -> new BadRequestException("Add-on not found: " + addonReq.getAddonId()));
                UUID addonServiceId = addon.getService() != null
                        ? addon.getService().getServiceId()
                        : (addon.getSubService() != null && addon.getSubService().getService() != null
                                ? addon.getSubService().getService().getServiceId()
                                : null);
                if (!serviceId.equals(addonServiceId) || !Boolean.TRUE.equals(addon.getIsActive())) {
                    throw new BadRequestException("Selected add-on is invalid or inactive for this service.");
                }
                addonTotal = addonTotal.add(addon.getPrice().multiply(BigDecimal.valueOf(addonQty)));
            }
        }
        addonTotal = addonTotal.setScale(2, RoundingMode.HALF_UP);

        BigDecimal subtotal = baseSubtotal.add(addonTotal).setScale(2, RoundingMode.HALF_UP);
        BigDecimal platformFee = subtotal.compareTo(BigDecimal.ZERO) > 0 ? STANDARD_CONVENIENCE_FEE : BigDecimal.ZERO;
        BigDecimal taxAmount = subtotal.add(platformFee).multiply(GST_RATE).setScale(2, RoundingMode.HALF_UP);

        BigDecimal discountAmount = BigDecimal.ZERO;
        boolean couponApplied = false;
        String appliedCode = null;
        String couponMessage = null;

        if (req != null && req.getCouponCode() != null && !req.getCouponCode().isBlank() && couponRepository != null) {
            String code = req.getCouponCode().trim().toUpperCase(Locale.ROOT);
            Optional<Coupon> opt = couponRepository.findByCodeAndIsActiveTrue(code);
            if (opt.isEmpty()) {
                couponMessage = "Invalid or inactive coupon code.";
            } else {
                Coupon c = opt.get();
                Instant now = Instant.now();
                boolean timeValid = (c.getValidFrom() == null || !now.isBefore(c.getValidFrom()))
                        && (c.getValidUntil() == null || !now.isAfter(c.getValidUntil()));
                boolean usageValid = (c.getUsageLimit() == null || c.getTimesUsed() == null || c.getTimesUsed() < c.getUsageLimit());
                boolean minOrderValid = (c.getMinOrderValue() == null || subtotal.compareTo(c.getMinOrderValue()) >= 0);

                if (!timeValid) {
                    couponMessage = "Coupon has expired or is not yet active.";
                } else if (!usageValid) {
                    couponMessage = "Coupon usage limit has been reached.";
                } else if (!minOrderValid) {
                    couponMessage = "Minimum order value of " + c.getMinOrderValue() + " required.";
                } else {
                    if (c.getDiscountType() == DiscountModel.PERCENTAGE) {
                        BigDecimal pct = c.getDiscountVal() != null ? c.getDiscountVal() : BigDecimal.ZERO;
                        discountAmount = subtotal.multiply(pct).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
                        if (c.getMaxDiscountAmount() != null && discountAmount.compareTo(c.getMaxDiscountAmount()) > 0) {
                            discountAmount = c.getMaxDiscountAmount();
                        }
                    } else {
                        discountAmount = c.getDiscountVal() != null ? c.getDiscountVal() : BigDecimal.ZERO;
                    }
                    if (discountAmount.compareTo(subtotal) > 0) {
                        discountAmount = subtotal;
                    }
                    couponApplied = true;
                    appliedCode = c.getCode();
                    couponMessage = "Coupon applied successfully.";
                }
            }
        }
        discountAmount = discountAmount.setScale(2, RoundingMode.HALF_UP);

        BigDecimal totalPayable = subtotal.add(platformFee).add(taxAmount).subtract(discountAmount);
        if (totalPayable.compareTo(BigDecimal.ZERO) < 0) {
            totalPayable = BigDecimal.ZERO;
        }
        totalPayable = totalPayable.setScale(2, RoundingMode.HALF_UP);

        return ServiceQuoteResponse.builder()
                .serviceId(serviceId)
                .defaultSubServiceId(resolvedSub.getSubServiceId())
                .quantity(qty)
                .unitPrice(unitPrice.setScale(2, RoundingMode.HALF_UP))
                .baseSubtotal(baseSubtotal)
                .addonTotal(addonTotal)
                .discountAmount(discountAmount)
                .platformFee(platformFee)
                .taxAmount(taxAmount)
                .totalPayable(totalPayable)
                .estimatedMinutes(estimatedMinutes)
                .couponApplied(couponApplied)
                .couponCode(appliedCode)
                .couponMessage(couponMessage)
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

