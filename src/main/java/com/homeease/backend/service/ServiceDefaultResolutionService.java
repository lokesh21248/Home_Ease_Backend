package com.homeease.backend.service;

import com.homeease.backend.dto.BookingDto.AddonRequestItem;
import com.homeease.backend.dto.BookingDto.SubServiceRequestItem;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.BookingType;
import com.homeease.backend.model.enums.DiscountModel;
import com.homeease.backend.model.enums.PricingModel;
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

    public ServiceDefaultResolutionService(ServiceRepository serviceRepository,
                                           SubServiceRepository subServiceRepository) {
        this(serviceRepository, subServiceRepository, null, null, null, null);
    }

    @Autowired
    public ServiceDefaultResolutionService(ServiceRepository serviceRepository,
                                           SubServiceRepository subServiceRepository,
                                           ServiceDurationRepository durationRepository,
                                           ServicePackageRepository packageRepository,
                                           ServiceAddonRepository addonRepository,
                                           CouponRepository couponRepository) {
        this.serviceRepository = serviceRepository;
        this.subServiceRepository = subServiceRepository;
        this.durationRepository = durationRepository;
        this.packageRepository = packageRepository;
        this.addonRepository = addonRepository;
        this.couponRepository = couponRepository;
    }

    public record ResolvedLineItem(SubService subService, int quantity, BigDecimal unitPrice, int estimatedMins) { }

    public record ResolvedAddonItem(ServiceAddon addon, int quantity, BigDecimal unitPrice) { }

    public record ResolvedBookingPricing(
            UUID firstSubServiceId,
            List<ResolvedLineItem> items,
            List<ResolvedAddonItem> addons,
            BigDecimal baseAmount,
            BigDecimal discountAmount,
            BigDecimal totalAmount,
            int totalEstimatedMins,
            Coupon appliedCoupon) { }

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
        if (bookingType != null) {
            List<String> supported = parseBookingTypes(service.getBookingTypes());
            if (!supported.contains(bookingType.name())) {
                throw new BadRequestException("Service '" + service.getName() + "' does not support " + bookingType.name() + " booking.");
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
        assertSupportsBookingType(service, bookingType);

        List<ResolvedLineItem> items = new ArrayList<>();
        BigDecimal baseAmount = BigDecimal.ZERO;
        int totalEstimatedMins = 0;
        UUID firstSubServiceId = null;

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
                BigDecimal unitPrice = sub.getBasePrice() != null ? sub.getBasePrice() : resolveEffectiveBasePrice(service);
                int mins = (sub.getEstimatedMins() != null && sub.getEstimatedMins() > 0)
                        ? sub.getEstimatedMins()
                        : resolveEffectiveMinutes(service);
                if (firstSubServiceId == null) {
                    firstSubServiceId = sub.getSubServiceId();
                }
                items.add(new ResolvedLineItem(sub, qty, unitPrice, mins));
                baseAmount = baseAmount.add(unitPrice.multiply(BigDecimal.valueOf(qty)));
                totalEstimatedMins += mins * qty;
            }
        } else {
            SubService defaultSub = resolveDefaultSubService(service);
            firstSubServiceId = defaultSub.getSubServiceId();
            int qty = (requestedQuantity != null && requestedQuantity > 0) ? requestedQuantity : 1;
            BigDecimal unitPrice = resolveEffectiveBasePrice(service);
            int mins = resolveEffectiveMinutes(service);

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
            }

            items.add(new ResolvedLineItem(defaultSub, qty, unitPrice, mins));
            baseAmount = baseAmount.add(unitPrice.multiply(BigDecimal.valueOf(qty)));
            totalEstimatedMins += mins * qty;
        }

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

        baseAmount = baseAmount.add(addonAmount).setScale(2, RoundingMode.HALF_UP);
        BigDecimal discountAmount = BigDecimal.ZERO;
        Coupon appliedCoupon = null;

        if (rawCouponCode != null && !rawCouponCode.isBlank() && couponRepository != null) {
            String normalizedCode = rawCouponCode.trim().toUpperCase(Locale.ROOT);
            Optional<Coupon> opt = couponRepository.findByCodeAndIsActiveTrue(normalizedCode);
            if (opt.isPresent()) {
                Coupon c = opt.get();
                Instant now = Instant.now();
                boolean timeValid = (c.getValidFrom() == null || !now.isBefore(c.getValidFrom()))
                        && (c.getValidUntil() == null || !now.isAfter(c.getValidUntil()));
                boolean usageValid = (c.getUsageLimit() == null || c.getTimesUsed() == null || c.getTimesUsed() < c.getUsageLimit());
                boolean minOrderValid = (c.getMinOrderValue() == null || baseAmount.compareTo(c.getMinOrderValue()) >= 0);

                if (timeValid && usageValid && minOrderValid) {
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
                    c.setTimesUsed((c.getTimesUsed() != null ? c.getTimesUsed() : 0) + 1);
                    couponRepository.save(c);
                }
            }
        }
        discountAmount = discountAmount.setScale(2, RoundingMode.HALF_UP);

        BigDecimal totalAmount = baseAmount.subtract(discountAmount);
        if (totalAmount.compareTo(BigDecimal.ZERO) < 0) {
            totalAmount = BigDecimal.ZERO;
        }
        totalAmount = totalAmount.setScale(2, RoundingMode.HALF_UP);

        return new ResolvedBookingPricing(
                firstSubServiceId,
                items,
                addonItems,
                baseAmount,
                discountAmount,
                totalAmount,
                Math.max(1, totalEstimatedMins),
                appliedCoupon);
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
}
