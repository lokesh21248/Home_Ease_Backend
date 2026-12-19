package com.homeease.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.BookingDto.AddonRequestItem;
import com.homeease.backend.dto.BookingDto.SubServiceRequestItem;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.exception.ServiceabilityException;
import com.homeease.backend.exception.StalePricingVersionException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.model.enums.DiscountModel;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.model.enums.ServiceStatus;
import com.homeease.backend.repository.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.*;

/**
 * Resolves and synchronizes canonical ServiceEntity -> deterministic internal default SubService
 * mappings and server-authoritative pricing without selecting arbitrary cross-service rows.
 */
@Service
public class ServiceDefaultResolutionService {

    private final ServiceRepository serviceRepository;
    private final SubServiceRepository subServiceRepository;
    private final ServiceDurationRepository durationRepository;
    private final ServicePackageRepository packageRepository;
    private final ServiceAddonRepository addonRepository;
    private final CouponRepository couponRepository;
    private final ServiceAvailablePincodeRepository serviceAvailablePincodeRepository;
    private final ObjectMapper objectMapper;

    public ServiceDefaultResolutionService(ServiceRepository serviceRepository,
                                           SubServiceRepository subServiceRepository) {
        this(serviceRepository, subServiceRepository, null, null, null, null, null, new ObjectMapper());
    }

    public ServiceDefaultResolutionService(ServiceRepository serviceRepository,
                                           SubServiceRepository subServiceRepository,
                                           ServiceDurationRepository durationRepository,
                                           ServicePackageRepository packageRepository,
                                           ServiceAddonRepository addonRepository,
                                           CouponRepository couponRepository) {
        this(serviceRepository, subServiceRepository, durationRepository, packageRepository, addonRepository, couponRepository, null, new ObjectMapper());
    }

    @Autowired
    public ServiceDefaultResolutionService(ServiceRepository serviceRepository,
                                           SubServiceRepository subServiceRepository,
                                           ServiceDurationRepository durationRepository,
                                           ServicePackageRepository packageRepository,
                                           ServiceAddonRepository addonRepository,
                                           CouponRepository couponRepository,
                                           @Autowired(required = false) ServiceAvailablePincodeRepository serviceAvailablePincodeRepository,
                                           @Autowired(required = false) ObjectMapper objectMapper) {
        this.serviceRepository = serviceRepository;
        this.subServiceRepository = subServiceRepository;
        this.durationRepository = durationRepository;
        this.packageRepository = packageRepository;
        this.addonRepository = addonRepository;
        this.couponRepository = couponRepository;
        this.serviceAvailablePincodeRepository = serviceAvailablePincodeRepository;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public record ResolvedLineItem(SubService subService, int quantity, BigDecimal unitPrice, int estimatedMins) { }

    public record ResolvedAddonItem(ServiceAddon addon, int quantity, BigDecimal unitPrice) { }

    public record ResolvedBookingPricing(
            UUID firstSubServiceId,
            List<ResolvedLineItem> items,
            List<ResolvedAddonItem> addons,
            BigDecimal unitPrice,
            BigDecimal baseSubtotal,
            int additionalDurationMinutes,
            BigDecimal additionalDurationCharge,
            BigDecimal addonTotal,
            BigDecimal baseAmount,
            BigDecimal gstPercentage,
            BigDecimal taxAmount,
            BigDecimal discountAmount,
            BigDecimal totalAmount,
            BigDecimal workerPayout,
            BigDecimal platformCommission,
            int totalEstimatedMins,
            int pricingVersion,
            Coupon appliedCoupon,
            String couponMessage,
            BigDecimal confirmedQuoteAmount) {

        public ResolvedBookingPricing(
                UUID firstSubServiceId,
                List<ResolvedLineItem> items,
                List<ResolvedAddonItem> addons,
                BigDecimal baseAmount,
                BigDecimal discountAmount,
                BigDecimal totalAmount,
                int totalEstimatedMins,
                Coupon appliedCoupon) {
            this(firstSubServiceId, items, addons,
                    items != null && !items.isEmpty() ? items.get(0).unitPrice() : baseAmount,
                    baseAmount, 0, BigDecimal.ZERO, BigDecimal.ZERO, baseAmount,
                    BigDecimal.ZERO, BigDecimal.ZERO, discountAmount, totalAmount,
                    totalAmount.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP),
                    totalAmount.subtract(totalAmount.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP)).max(BigDecimal.ZERO),
                    totalEstimatedMins, 1, appliedCoupon, null, null);
        }
    }

    public String normalizeServiceCode(String rawCode, String fallbackSlug) {
        String base = (rawCode != null && !rawCode.isBlank()) ? rawCode.trim() : null;
        if (base == null) {
            String slugPart = (fallbackSlug != null ? fallbackSlug : "SVC")
                    .replaceAll("[^A-Za-z0-9]", "")
                    .toUpperCase(Locale.ROOT);
            if (slugPart.isEmpty()) slugPart = "SVC";
            if (slugPart.length() > 8) slugPart = slugPart.substring(0, 8);
            base = "SVC-" + slugPart + "-" + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT);
        } else {
            base = base.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9-]+", "-").replaceAll("(^-+|-+$)", "");
            if (base.isEmpty()) {
                throw new BadRequestException("Could not derive a valid alphanumeric service code.");
            }
        }
        return base.length() > 40 ? base.substring(0, 40) : base;
    }

    public void validateUniqueServiceCode(String serviceCode, UUID excludeServiceId) {
        if (serviceRepository == null || serviceCode == null || serviceCode.isBlank()) return;
        boolean exists = (excludeServiceId == null)
                ? serviceRepository.existsByServiceCodeIgnoreCase(serviceCode)
                : serviceRepository.existsByServiceCodeIgnoreCaseAndServiceIdNot(serviceCode, excludeServiceId);
        if (exists) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A service with serviceCode '" + serviceCode + "' already exists.");
        }
    }

    public List<String> parseStringListJson(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            List<String> parsed = objectMapper.readValue(json, new TypeReference<List<String>>() {});
            if (parsed == null) return Collections.emptyList();
            return parsed.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList();
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    public String toStringListJson(List<String> list) {
        if (list == null || list.isEmpty()) return "[]";
        List<String> cleaned = list.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        try {
            return objectMapper.writeValueAsString(cleaned);
        } catch (Exception e) {
            return "[]";
        }
    }

    public String normalizeSlug(String rawSlug, String fallbackName) {
        String source = (rawSlug != null && !rawSlug.isBlank()) ? rawSlug : fallbackName;
        if (source == null || source.isBlank()) {
            throw new BadRequestException("Service slug or name is required.");
        }
        String normalized = source.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-+|-+$)", "");
        if (normalized.isEmpty()) {
            throw new BadRequestException("Could not derive a valid alphanumeric slug for service.");
        }
        return normalized.length() > 160 ? normalized.substring(0, 160) : normalized;
    }

    public void validateUniqueSlug(String slug, UUID excludeServiceId) {
        if (serviceRepository == null) return;
        boolean exists = (excludeServiceId == null)
                ? serviceRepository.existsBySlugIgnoreCase(slug)
                : serviceRepository.existsBySlugIgnoreCaseAndServiceIdNot(slug, excludeServiceId);
        if (exists) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A service with slug '" + slug + "' already exists. Choose a different slug or name.");
        }
    }

    public List<String> parseBookingTypes(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of("INSTANT", "SCHEDULED");
        }
        List<String> list = new ArrayList<>();
        for (String part : csv.split(",")) {
            String trimmed = part.trim().toUpperCase(Locale.ROOT);
            if (("INSTANT".equals(trimmed) || "SCHEDULED".equals(trimmed)) && !list.contains(trimmed)) {
                list.add(trimmed);
            }
        }
        return list.isEmpty() ? List.of("INSTANT", "SCHEDULED") : list;
    }

    public String formatAndValidateBookingTypes(List<String> requestedTypes, String fallbackCsv) {
        if (requestedTypes != null && !requestedTypes.isEmpty()) {
            List<String> normalized = new ArrayList<>();
            for (String type : requestedTypes) {
                if (type == null || type.isBlank()) continue;
                String upper = type.trim().toUpperCase(Locale.ROOT);
                if (!"INSTANT".equals(upper) && !"SCHEDULED".equals(upper)) {
                    throw new BadRequestException("Unsupported booking type: " + type + ". Allowed values: INSTANT, SCHEDULED.");
                }
                if (!normalized.contains(upper)) {
                    normalized.add(upper);
                }
            }
            if (normalized.isEmpty()) {
                throw new BadRequestException("At least one valid booking type (INSTANT or SCHEDULED) is required.");
            }
            return String.join(",", normalized);
        }
        if (fallbackCsv != null && !fallbackCsv.isBlank()) {
            return String.join(",", parseBookingTypes(fallbackCsv));
        }
        return "INSTANT,SCHEDULED";
    }

    public void assertSupportsBookingType(ServiceEntity service, BookingType bookingType) {
        if (service == null) {
            throw new ResourceNotFoundException("Service not found.");
        }
        if (!Boolean.TRUE.equals(service.getIsActive())) {
            throw new BadRequestException("Service '" + service.getName() + "' is currently inactive and cannot be booked.");
        }
        if (service.getStatus() == ServiceStatus.DRAFT || service.getStatus() == ServiceStatus.ARCHIVED) {
            throw new BadRequestException("Service '" + service.getName() + "' is not published for bookings.");
        }
        if (bookingType != null) {
            if (bookingType == BookingType.INSTANT && Boolean.FALSE.equals(service.getInstantBookingEnabled())) {
                throw new BadRequestException("Service '" + service.getName() + "' does not support INSTANT booking.");
            }
            if (bookingType == BookingType.SCHEDULED && Boolean.FALSE.equals(service.getScheduledBookingEnabled())) {
                throw new BadRequestException("Service '" + service.getName() + "' does not support SCHEDULED booking.");
            }
            List<String> supported = parseBookingTypes(service.getBookingTypes());
            if (!supported.contains(bookingType.name())) {
                throw new BadRequestException("Service '" + service.getName() + "' does not support " + bookingType.name() + " booking.");
            }
        }
    }

    public void assertServiceAvailableForPincode(ServiceEntity service, String pincode) {
        assertServiceAvailableForPincode(service, pincode, false);
    }

    public void assertServiceAvailableForPincode(ServiceEntity service, String pincode, boolean strictRequirePincode) {
        if (service == null) return;
        boolean restrictedPincodes = Boolean.FALSE.equals(service.getAllPincodesEnabled());
        String cleanPin = pincode != null ? pincode.replaceAll("\\D", "") : "";
        if (cleanPin.length() != 6) {
            if (restrictedPincodes && strictRequirePincode && serviceAvailablePincodeRepository != null) {
                throw new ServiceabilityException(
                        "A valid 6-digit pincode is required to book restricted service '" + service.getName() + "'.");
            }
            return;
        }
        if (restrictedPincodes && serviceAvailablePincodeRepository != null) {
            boolean allowed = serviceAvailablePincodeRepository
                    .existsByService_ServiceIdAndPincodeAndIsActiveTrue(service.getServiceId(), cleanPin);
            if (!allowed) {
                throw new ServiceabilityException(
                        "Service '" + service.getName() + "' is not available in pincode " + cleanPin + ".");
            }
        }
    }

    public SubService resolveDefaultSubService(ServiceEntity service) {
        if (service == null || service.getServiceId() == null) {
            throw new ResourceNotFoundException("Service not found.");
        }
        UUID serviceId = service.getServiceId();
        if (service.getDefaultSubServiceId() != null) {
            Optional<SubService> byPointer = subServiceRepository.findById(service.getDefaultSubServiceId());
            if (byPointer.isPresent()) {
                SubService sub = byPointer.get();
                if (sub.getService() != null && serviceId.equals(sub.getService().getServiceId())) {
                    return sub;
                }
                throw new IllegalStateException("Corrupted default_sub_service_id mapping for service " + serviceId);
            }
        }
        Optional<SubService> byFlag = subServiceRepository.findByService_ServiceIdAndIsDefaultTrue(serviceId);
        if (byFlag.isPresent()) {
            return byFlag.get();
        }
        List<SubService> ordered = subServiceRepository.findByService_ServiceIdOrderByIsDefaultDescIsActiveDescCreatedAtAsc(serviceId);
        if (!ordered.isEmpty()) {
            return ordered.get(0);
        }
        List<SubService> activeSubs = subServiceRepository.findByService_ServiceIdAndIsActiveTrue(serviceId);
        if (!activeSubs.isEmpty()) {
            return activeSubs.get(0);
        }
        throw new IllegalStateException("Service '" + service.getName() + "' (" + serviceId + ") has no internal default sub-service mapping.");
    }

    @Transactional
    public SubService ensureAndSyncDefaultSubService(ServiceEntity service) {
        UUID serviceId = service.getServiceId();
        SubService existing = null;
        if (service.getDefaultSubServiceId() != null) {
            existing = subServiceRepository.findById(service.getDefaultSubServiceId()).orElse(null);
            if (existing != null && (existing.getService() == null || !serviceId.equals(existing.getService().getServiceId()))) {
                throw new IllegalStateException("Cross-service default sub-service pointer detected for " + serviceId);
            }
        }
        if (existing == null) {
            existing = subServiceRepository.findByService_ServiceIdAndIsDefaultTrue(serviceId).orElse(null);
        }
        if (existing == null) {
            List<SubService> existingList = subServiceRepository
                    .findByService_ServiceIdOrderByIsDefaultDescIsActiveDescCreatedAtAsc(serviceId);
            if (!existingList.isEmpty()) {
                existing = existingList.get(0);
            }
        }

        String truncatedName = service.getName() != null && service.getName().length() > 150
                ? service.getName().substring(0, 150)
                : (service.getName() != null ? service.getName() : "Service");
        BigDecimal price = service.getBasePrice() != null
                ? service.getBasePrice()
                : (service.getStartingPrice() != null ? service.getStartingPrice() : BigDecimal.ZERO);
        int mins = (service.getEstimatedMinutes() != null && service.getEstimatedMinutes() > 0)
                ? service.getEstimatedMinutes()
                : 60;
        PricingModel pricingModel = service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED;
        String img = (service.getImageUrl() != null && !service.getImageUrl().isBlank())
                ? service.getImageUrl()
                : (service.getBannerImage() != null ? service.getBannerImage() : "");
        boolean active = Boolean.TRUE.equals(service.getIsActive());

        if (existing == null) {
            SubService created = SubService.builder()
                    .service(service)
                    .name(truncatedName)
                    .pricingType(pricingModel)
                    .basePrice(price)
                    .estimatedMins(mins)
                    .imageUrl(img)
                    .isActive(active)
                    .isDefault(true)
                    .build();
            existing = subServiceRepository.save(created);
        } else {
            existing.setName(truncatedName);
            existing.setPricingType(pricingModel);
            existing.setBasePrice(price);
            existing.setEstimatedMins(mins);
            if (!img.isEmpty()) {
                existing.setImageUrl(img);
            }
            existing.setIsActive(active);
            existing.setIsDefault(true);
            existing = subServiceRepository.save(existing);
        }

        if (!existing.getSubServiceId().equals(service.getDefaultSubServiceId()) && serviceRepository != null) {
            service.setDefaultSubServiceId(existing.getSubServiceId());
            serviceRepository.save(service);
        } else {
            service.setDefaultSubServiceId(existing.getSubServiceId());
        }
        return existing;
    }

    public SubService validateAndResolveSubService(ServiceEntity service,
                                                   UUID requestedSubServiceId,
                                                   List<SubServiceRequestItem> requestedItems) {
        UUID targetSubId = requestedSubServiceId;
        if (targetSubId == null && requestedItems != null && !requestedItems.isEmpty()) {
            for (SubServiceRequestItem item : requestedItems) {
                if (item != null && item.getSubServiceId() != null) {
                    SubService ss = subServiceRepository.findById(item.getSubServiceId())
                            .orElseThrow(() -> new ResourceNotFoundException("Sub-service not found: " + item.getSubServiceId()));
                    if (ss.getService() == null || !service.getServiceId().equals(ss.getService().getServiceId())) {
                        throw new BadRequestException("Sub-service " + item.getSubServiceId()
                                + " does not belong to service " + service.getServiceId());
                    }
                    if (Boolean.FALSE.equals(ss.getIsActive())) {
                        throw new BadRequestException("Selected service option is currently inactive.");
                    }
                    if (targetSubId == null) {
                        targetSubId = ss.getSubServiceId();
                    }
                }
            }
            if (targetSubId != null) {
                return subServiceRepository.findById(targetSubId).orElseThrow();
            }
        }
        if (targetSubId != null) {
            SubService ss = subServiceRepository.findById(targetSubId)
                    .orElseThrow(() -> new ResourceNotFoundException("Sub-service not found: " + requestedSubServiceId));
            if (ss.getService() == null || !service.getServiceId().equals(ss.getService().getServiceId())) {
                throw new BadRequestException("Sub-service " + requestedSubServiceId
                        + " does not belong to service " + service.getServiceId());
            }
            if (Boolean.FALSE.equals(ss.getIsActive())) {
                throw new BadRequestException("Selected service option is currently inactive.");
            }
            return ss;
        }
        return resolveDefaultSubService(service);
    }

    public ResolvedBookingPricing resolveLineItemsAndPrice(
            ServiceEntity service,
            BookingType bookingType,
            List<SubServiceRequestItem> requestedSubServices,
            Integer requestedQuantity,
            UUID durationId,
            UUID packageId,
            List<AddonRequestItem> requestedAddons,
            String rawCouponCode) {
        return resolveLineItemsAndPrice(
                service,
                bookingType,
                requestedSubServices,
                requestedQuantity,
                durationId,
                null,
                packageId,
                requestedAddons,
                rawCouponCode,
                null,
                null,
                null,
                null,
                true,
                true);
    }

    public ResolvedBookingPricing resolveLineItemsAndPrice(
            ServiceEntity service,
            BookingType bookingType,
            List<SubServiceRequestItem> requestedSubServices,
            Integer requestedQuantity,
            UUID durationId,
            Integer requestedDurationMinutes,
            UUID packageId,
            List<AddonRequestItem> requestedAddons,
            String rawCouponCode,
            String resolvedPincode,
            Integer expectedPricingVersion,
            Boolean quoteConfirmed,
            BigDecimal confirmedQuoteAmount,
            boolean incrementCouponUsage,
            boolean requireConfirmedQuoteOnBooking) {
        assertSupportsBookingType(service, bookingType);
        assertServiceAvailableForPincode(service, resolvedPincode, requireConfirmedQuoteOnBooking);

        List<ResolvedLineItem> items = new ArrayList<>();
        BigDecimal baseAmount = BigDecimal.ZERO;
        int totalEstimatedMins = 0;
        UUID firstSubServiceId = null;

        BigDecimal effectiveBase = resolveEffectiveBasePrice(service);
        BigDecimal displayUnitPrice = effectiveBase;
        int additionalDurationMinutes = 0;
        BigDecimal additionalDurationCharge = BigDecimal.ZERO;
        PricingModel pricingModel = service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED;
        int currentPricingVersion = (service.getPricingVersion() != null && service.getPricingVersion() > 0)
                ? service.getPricingVersion()
                : 1;
        BigDecimal resolvedConfirmedQuote = null;

        if (requestedSubServices != null && !requestedSubServices.isEmpty()) {
            for (SubServiceRequestItem reqItem : requestedSubServices) {
                SubService sub = subServiceRepository.findById(reqItem.getSubServiceId())
                        .orElseThrow(() -> new ResourceNotFoundException("Sub-service not found: " + reqItem.getSubServiceId()));
                if (sub.getService() != null && !service.getServiceId().equals(sub.getService().getServiceId())) {
                    throw new BadRequestException("Sub-service " + reqItem.getSubServiceId()
                            + " does not belong to service " + service.getServiceId());
                }
                if (Boolean.FALSE.equals(sub.getIsActive())) {
                    throw new BadRequestException("Sub-service '" + sub.getName() + "' is currently inactive.");
                }
                int qty = (reqItem.getQuantity() != null && reqItem.getQuantity() > 0) ? reqItem.getQuantity() : 1;
                BigDecimal unitPrice = sub.getBasePrice() != null ? sub.getBasePrice() : effectiveBase;
                int mins = (sub.getEstimatedMins() != null && sub.getEstimatedMins() > 0)
                        ? sub.getEstimatedMins()
                        : resolveEffectiveMinutes(service);
                if (firstSubServiceId == null) {
                    firstSubServiceId = sub.getSubServiceId();
                    displayUnitPrice = unitPrice;
                }
                items.add(new ResolvedLineItem(sub, qty, unitPrice, mins));
                baseAmount = baseAmount.add(unitPrice.multiply(BigDecimal.valueOf(qty)));
                totalEstimatedMins += mins * qty;
            }
        } else {
            SubService defaultSub = resolveDefaultSubService(service);
            firstSubServiceId = defaultSub.getSubServiceId();
            int qty = (requestedQuantity != null && requestedQuantity > 0) ? requestedQuantity : 1;
            BigDecimal unitPrice = effectiveBase;
            int defaultDuration = resolveEffectiveMinutes(service);
            int minDuration = service.getMinDurationMinutes() != null && service.getMinDurationMinutes() > 0
                    ? service.getMinDurationMinutes() : defaultDuration;
            int maxDuration = (service.getMaxDurationMinutes() != null && service.getMaxDurationMinutes() >= minDuration)
                    ? service.getMaxDurationMinutes()
                    : Math.max(minDuration, 240);
            int mins = defaultDuration;

            if (packageId != null && packageRepository != null) {
                ServicePackage pkg = packageRepository.findByPackageIdAndService_ServiceId(packageId, service.getServiceId())
                        .orElseThrow(() -> new BadRequestException("Package does not belong to service " + service.getServiceId()));
                if (Boolean.FALSE.equals(pkg.getIsActive())) {
                    throw new BadRequestException("Selected service package is currently inactive.");
                }
                unitPrice = pkg.getPrice();
                if (pkg.getDurationMins() != null && pkg.getDurationMins() > 0) {
                    mins = pkg.getDurationMins();
                }
            } else if (durationId != null && durationRepository != null) {
                ServiceDuration dur = durationRepository.findByDurationIdAndService_ServiceId(durationId, service.getServiceId())
                        .orElseThrow(() -> new BadRequestException("Duration does not belong to service " + service.getServiceId()));
                if (Boolean.FALSE.equals(dur.getIsActive())) {
                    throw new BadRequestException("Selected duration is currently inactive.");
                }
                unitPrice = dur.getPrice();
                if (dur.getMinutes() != null && dur.getMinutes() > 0) {
                    mins = dur.getMinutes();
                }
            } else if (requestedDurationMinutes != null) {
                if (requestedDurationMinutes < minDuration || requestedDurationMinutes > maxDuration) {
                    throw new BadRequestException("Requested duration (" + requestedDurationMinutes
                            + " mins) must be between " + minDuration + " and " + maxDuration + " minutes.");
                }
                mins = requestedDurationMinutes;
                Optional<ServiceDuration> matchingOption = durationRepository != null
                        ? durationRepository.findFirstByService_ServiceIdAndMinutesAndIsActiveTrue(service.getServiceId(), mins)
                        : Optional.empty();
                if (matchingOption.isPresent()) {
                    unitPrice = matchingOption.get().getPrice();
                } else if (mins > minDuration) {
                    additionalDurationMinutes = mins - minDuration;
                    additionalDurationCharge = calculateExtraDurationCharge(service, effectiveBase, minDuration, additionalDurationMinutes);
                } else if (pricingModel == PricingModel.HOURLY
                        && service.getHourlyPrice() != null
                        && service.getHourlyPrice().compareTo(BigDecimal.ZERO) > 0
                        && mins != 60) {
                    unitPrice = service.getHourlyPrice()
                            .multiply(BigDecimal.valueOf(mins))
                            .divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
                }
            } else if (durationRepository != null) {
                Optional<ServiceDuration> defaultOpt = durationRepository
                        .findFirstByService_ServiceIdAndIsDefaultTrueAndIsActiveTrue(service.getServiceId());
                if (defaultOpt.isPresent()) {
                    unitPrice = defaultOpt.get().getPrice();
                    if (defaultOpt.get().getMinutes() != null && defaultOpt.get().getMinutes() > 0) {
                        mins = defaultOpt.get().getMinutes();
                    }
                }
            }

            if (pricingModel == PricingModel.STARTING_FROM || Boolean.TRUE.equals(service.getRequireConfirmedQuote())) {
                if (requireConfirmedQuoteOnBooking) {
                    if (!Boolean.TRUE.equals(quoteConfirmed) || confirmedQuoteAmount == null) {
                        throw new BadRequestException(
                                "This Starting From service requires a final confirmed quote before booking can be confirmed.");
                    }
                    if (confirmedQuoteAmount.compareTo(effectiveBase) < 0) {
                        throw new BadRequestException(
                                "Confirmed quote amount (₹" + confirmedQuoteAmount + ") cannot be below the starting price (₹" + effectiveBase + ").");
                    }
                }
                if (confirmedQuoteAmount != null && confirmedQuoteAmount.compareTo(effectiveBase) >= 0) {
                    unitPrice = confirmedQuoteAmount.setScale(2, RoundingMode.HALF_UP);
                    resolvedConfirmedQuote = unitPrice;
                }
            }

            displayUnitPrice = unitPrice.setScale(2, RoundingMode.HALF_UP);
            BigDecimal unitWithExtra = displayUnitPrice.add(additionalDurationCharge).setScale(2, RoundingMode.HALF_UP);
            items.add(new ResolvedLineItem(defaultSub, qty, unitWithExtra, mins));
            baseAmount = unitWithExtra.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.HALF_UP);
            totalEstimatedMins += mins * qty;
        }

        BigDecimal baseSubtotal = baseAmount.setScale(2, RoundingMode.HALF_UP);
        List<ResolvedAddonItem> addonItems = new ArrayList<>();
        BigDecimal addonAmount = BigDecimal.ZERO;
        if (requestedAddons != null && addonRepository != null) {
            for (AddonRequestItem addReq : requestedAddons) {
                if (addReq == null || addReq.getAddonId() == null) continue;
                ServiceAddon addon = addonRepository.findById(addReq.getAddonId())
                        .orElseThrow(() -> new ResourceNotFoundException("Addon not found: " + addReq.getAddonId()));
                UUID addonServiceId = addon.getService() != null
                        ? addon.getService().getServiceId()
                        : (addon.getSubService() != null && addon.getSubService().getService() != null
                                ? addon.getSubService().getService().getServiceId()
                                : null);
                if (addonServiceId != null && !service.getServiceId().equals(addonServiceId)) {
                    throw new BadRequestException("Addon " + addReq.getAddonId() + " does not belong to service " + service.getServiceId());
                }
                if (Boolean.FALSE.equals(addon.getIsActive())) {
                    throw new BadRequestException("Selected addon '" + addon.getName() + "' is currently inactive.");
                }
                int qty = (addReq.getQuantity() != null && addReq.getQuantity() > 0) ? addReq.getQuantity() : 1;
                addonItems.add(new ResolvedAddonItem(addon, qty, addon.getPrice()));
                addonAmount = addonAmount.add(addon.getPrice().multiply(BigDecimal.valueOf(qty)));
            }
        }
        addonAmount = addonAmount.setScale(2, RoundingMode.HALF_UP);

        baseAmount = baseSubtotal.add(addonAmount).setScale(2, RoundingMode.HALF_UP);
        BigDecimal gstPercentage = service.getGstPercentage() != null
                ? service.getGstPercentage().setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        BigDecimal taxAmount = gstPercentage.compareTo(BigDecimal.ZERO) > 0
                ? baseAmount.multiply(gstPercentage).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

        BigDecimal discountAmount = BigDecimal.ZERO;
        Coupon appliedCoupon = null;
        String couponMessage = null;

        if (rawCouponCode != null && !rawCouponCode.isBlank() && couponRepository != null) {
            String normalizedCode = rawCouponCode.trim().toUpperCase(Locale.ROOT);
            Optional<Coupon> opt = couponRepository.findByCodeAndIsActiveTrue(normalizedCode);
            if (opt.isEmpty()) {
                couponMessage = "Invalid or inactive coupon code.";
            } else {
                Coupon c = opt.get();
                Instant now = Instant.now();
                boolean timeValid = (c.getValidFrom() == null || !now.isBefore(c.getValidFrom()))
                        && (c.getValidUntil() == null || !now.isAfter(c.getValidUntil()));
                boolean usageValid = (c.getUsageLimit() == null || c.getTimesUsed() == null || c.getTimesUsed() < c.getUsageLimit());
                boolean minOrderValid = (c.getMinOrderValue() == null || baseAmount.compareTo(c.getMinOrderValue()) >= 0);

                if (!timeValid) {
                    couponMessage = "Coupon has expired or is not yet active.";
                } else if (!usageValid) {
                    couponMessage = "Coupon usage limit has been reached.";
                } else if (!minOrderValid) {
                    couponMessage = "Minimum order value of ₹" + c.getMinOrderValue() + " required.";
                } else {
                    appliedCoupon = c;
                    if (c.getDiscountType() == DiscountModel.PERCENTAGE) {
                        BigDecimal pct = c.getDiscountVal() != null ? c.getDiscountVal() : BigDecimal.ZERO;
                        discountAmount = baseAmount.multiply(pct).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
                        if (c.getMaxDiscountAmount() != null && discountAmount.compareTo(c.getMaxDiscountAmount()) > 0) {
                            discountAmount = c.getMaxDiscountAmount();
                        }
                    } else {
                        discountAmount = c.getDiscountVal() != null ? c.getDiscountVal() : BigDecimal.ZERO;
                    }
                    if (discountAmount.compareTo(baseAmount) > 0) {
                        discountAmount = baseAmount;
                    }
                    if (incrementCouponUsage) {
                        c.setTimesUsed((c.getTimesUsed() != null ? c.getTimesUsed() : 0) + 1);
                        couponRepository.save(c);
                    }
                    couponMessage = "Coupon applied successfully.";
                }
            }
        }
        discountAmount = discountAmount.setScale(2, RoundingMode.HALF_UP);

        BigDecimal totalAmount = baseAmount.add(taxAmount).subtract(discountAmount);
        if (totalAmount.compareTo(BigDecimal.ZERO) < 0) {
            totalAmount = BigDecimal.ZERO;
        }
        totalAmount = totalAmount.setScale(2, RoundingMode.HALF_UP);

        // Enforce optimistic pricing version agreement before committing any booking
        if (expectedPricingVersion != null && !expectedPricingVersion.equals(currentPricingVersion)) {
            throw new StalePricingVersionException(
                    service.getServiceId(),
                    service.getName(),
                    expectedPricingVersion,
                    currentPricingVersion,
                    displayUnitPrice,
                    totalAmount);
        }

        // Compute authoritative worker payout & platform commission snapshot
        BigDecimal explicitOptionPayout = null;
        if (requestedSubServices == null || requestedSubServices.isEmpty()) {
            if (durationId != null && durationRepository != null) {
                explicitOptionPayout = durationRepository.findByDurationIdAndService_ServiceId(durationId, service.getServiceId())
                        .map(ServiceDuration::getWorkerPayout)
                        .orElse(null);
            } else if (requestedDurationMinutes != null && durationRepository != null) {
                explicitOptionPayout = durationRepository.findFirstByService_ServiceIdAndMinutesAndIsActiveTrue(service.getServiceId(), requestedDurationMinutes)
                        .map(ServiceDuration::getWorkerPayout)
                        .orElse(null);
            }
        }

        BigDecimal workerPayout;
        if (explicitOptionPayout != null && explicitOptionPayout.compareTo(BigDecimal.ZERO) >= 0) {
            int qty = (requestedQuantity != null && requestedQuantity > 0) ? requestedQuantity : 1;
            workerPayout = explicitOptionPayout.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.HALF_UP);
        } else if (service.getWorkerPayout() != null && service.getWorkerPayout().compareTo(BigDecimal.ZERO) >= 0) {
            if (effectiveBase.compareTo(BigDecimal.ZERO) > 0 && baseAmount.compareTo(effectiveBase) != 0) {
                workerPayout = service.getWorkerPayout()
                        .multiply(baseAmount)
                        .divide(effectiveBase, 2, RoundingMode.HALF_UP);
            } else {
                workerPayout = service.getWorkerPayout().setScale(2, RoundingMode.HALF_UP);
            }
        } else {
            workerPayout = baseAmount.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP);
        }
        if (workerPayout.compareTo(baseAmount) > 0) {
            workerPayout = baseAmount;
        }
        BigDecimal platformCommission = baseAmount.subtract(workerPayout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);

        return new ResolvedBookingPricing(
                firstSubServiceId,
                items,
                addonItems,
                displayUnitPrice,
                baseSubtotal,
                additionalDurationMinutes,
                additionalDurationCharge.setScale(2, RoundingMode.HALF_UP),
                addonAmount,
                baseAmount,
                gstPercentage,
                taxAmount,
                discountAmount,
                totalAmount,
                workerPayout,
                platformCommission,
                Math.max(1, totalEstimatedMins),
                currentPricingVersion,
                appliedCoupon,
                couponMessage,
                resolvedConfirmedQuote);
    }

    public BigDecimal resolveEffectiveBasePrice(ServiceEntity service) {
        if (service.getBasePrice() != null && service.getBasePrice().compareTo(BigDecimal.ZERO) > 0) {
            return service.getBasePrice();
        }
        if (service.getStartingPrice() != null && service.getStartingPrice().compareTo(BigDecimal.ZERO) > 0) {
            return service.getStartingPrice();
        }
        try {
            SubService def = resolveDefaultSubService(service);
            if (def.getBasePrice() != null) {
                return def.getBasePrice();
            }
        } catch (Exception ignored) {
        }
        return service.getBasePrice() != null ? service.getBasePrice() : BigDecimal.ZERO;
    }

    public int resolveEffectiveMinutes(ServiceEntity service) {
        if (service.getDefaultDurationMinutes() != null && service.getDefaultDurationMinutes() > 0) {
            return service.getDefaultDurationMinutes();
        }
        if (service.getMinDurationMinutes() != null && service.getMinDurationMinutes() > 0) {
            return service.getMinDurationMinutes();
        }
        if (service.getEstimatedMinutes() != null && service.getEstimatedMinutes() > 0) {
            return service.getEstimatedMinutes();
        }
        try {
            SubService def = resolveDefaultSubService(service);
            if (def.getEstimatedMins() != null && def.getEstimatedMins() > 0) {
                return def.getEstimatedMins();
            }
        } catch (Exception ignored) {
        }
        return 60;
    }

    public static String formatReadableDurationLabel(int totalMinutes) {
        int safe = Math.max(1, totalMinutes);
        int hours = safe / 60;
        int mins = safe % 60;
        if (hours == 0) {
            return mins + (mins == 1 ? " minute" : " minutes");
        }
        String hourPart = hours + (hours == 1 ? " hour" : " hours");
        if (mins == 0) {
            return hourPart;
        }
        return hourPart + " " + mins + (mins == 1 ? " minute" : " minutes");
    }

    public BigDecimal calculateExtraDurationCharge(ServiceEntity service, BigDecimal effectiveBase, int minDuration, int extraMinutes) {
        if (extraMinutes <= 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        PricingModel model = service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED;
        BigDecimal intervalPrice = service.getAdditionalIntervalPrice() != null
                ? service.getAdditionalIntervalPrice()
                : BigDecimal.ZERO;
        int intervalMins = (service.getAdditionalIntervalMinutes() != null && service.getAdditionalIntervalMinutes() > 0)
                ? service.getAdditionalIntervalMinutes()
                : ((service.getDurationIntervalMinutes() != null && service.getDurationIntervalMinutes() > 0)
                        ? service.getDurationIntervalMinutes()
                        : 30);

        if (intervalPrice.compareTo(BigDecimal.ZERO) > 0
                && (model == PricingModel.BASE_PLUS_ADDITIONAL || model == PricingModel.HOURLY)) {
            int intervals = (extraMinutes + intervalMins - 1) / intervalMins;
            return intervalPrice.multiply(BigDecimal.valueOf(intervals)).setScale(2, RoundingMode.HALF_UP);
        }
        if (model == PricingModel.HOURLY) {
            BigDecimal hourlyRate = (service.getHourlyPrice() != null && service.getHourlyPrice().compareTo(BigDecimal.ZERO) > 0)
                    ? service.getHourlyPrice()
                    : (minDuration > 0
                            ? effectiveBase.multiply(BigDecimal.valueOf(60)).divide(BigDecimal.valueOf(minDuration), 4, RoundingMode.HALF_UP)
                            : effectiveBase);
            return hourlyRate.multiply(BigDecimal.valueOf(extraMinutes))
                    .divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
        }
        if (intervalPrice.compareTo(BigDecimal.ZERO) > 0) {
            int intervals = (extraMinutes + intervalMins - 1) / intervalMins;
            return intervalPrice.multiply(BigDecimal.valueOf(intervals)).setScale(2, RoundingMode.HALF_UP);
        }
        return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    }

    public BigDecimal calculatePriceForMinutes(ServiceEntity service, int minutes) {
        BigDecimal base = resolveEffectiveBasePrice(service);
        int minDur = (service.getMinDurationMinutes() != null && service.getMinDurationMinutes() > 0)
                ? service.getMinDurationMinutes()
                : resolveEffectiveMinutes(service);
        PricingModel model = service.getPricingType() != null ? service.getPricingType() : PricingModel.FIXED;
        if (model == PricingModel.FIXED || minutes <= minDur) {
            if (model == PricingModel.HOURLY
                    && service.getHourlyPrice() != null
                    && service.getHourlyPrice().compareTo(BigDecimal.ZERO) > 0) {
                return service.getHourlyPrice()
                        .multiply(BigDecimal.valueOf(minutes))
                        .divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
            }
            return base.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal extra = calculateExtraDurationCharge(service, base, minDur, minutes - minDur);
        return base.add(extra).setScale(2, RoundingMode.HALF_UP);
    }
}
