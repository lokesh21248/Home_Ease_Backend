package com.homeease.backend.service;

import com.homeease.backend.dto.ExploreServiceDto.*;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.ExploreService;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.repository.ExploreServiceRepository;
import com.homeease.backend.repository.ServiceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@Transactional
public class ExploreServiceManager {

    private static final Logger log = LoggerFactory.getLogger(ExploreServiceManager.class);

    private final ExploreServiceRepository exploreServiceRepository;
    private final ServiceRepository serviceRepository;

    @Autowired(required = false)
    private ServiceCatalogSyncService serviceCatalogSyncService;

    public ExploreServiceManager(
            ExploreServiceRepository exploreServiceRepository,
            ServiceRepository serviceRepository) {
        this.exploreServiceRepository = exploreServiceRepository;
        this.serviceRepository = serviceRepository;
    }

    /**
     * Admin: Retrieve all explore services (active and inactive, excluding
     * soft-deleted)
     */
    @Transactional(readOnly = true)
    public List<ExploreServiceResponse> getAllForAdmin() {
        return exploreServiceRepository.findByDeletedAtIsNullOrderByDisplayOrderAscCreatedAtDesc()
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    /**
     * Customer: Retrieve active explore services sorted by display_order ASC
     * Optionally filtered by categoryId
     */
    @Transactional(readOnly = true)
    public List<ExploreServiceResponse> getActiveForCustomer(UUID categoryId) {
        List<ExploreService> list;
        if (categoryId != null) {
            list = exploreServiceRepository
                    .findByCategory_ServiceIdAndIsActiveTrueAndDeletedAtIsNullOrderByDisplayOrderAscCreatedAtDesc(
                            categoryId);
        } else {
            list = exploreServiceRepository.findByIsActiveTrueAndDeletedAtIsNullOrderByDisplayOrderAscCreatedAtDesc();
        }
        return list.stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    /**
     * Get explore service by ID
     */
    @Transactional(readOnly = true)
    public ExploreServiceResponse getById(UUID id) {
        ExploreService entity = exploreServiceRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new ResourceNotFoundException("ExploreService not found with id: " + id));
        return toResponse(entity);
    }

    /**
     * Create new Explore Service
     */
    public ExploreServiceResponse create(ExploreServiceRequest request) {
        String slug = generateUniqueSlug(request.getName(), request.getSlug(), null);

        ServiceEntity category = null;
        if (request.getCategoryId() != null) {
            category = serviceRepository.findById(request.getCategoryId())
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "Category not found with id: " + request.getCategoryId()));
        }

        final UUID fallbackCatId = category != null ? category.getServiceId() : null;
        final UUID requestedCanonical = request.getCanonicalServiceId();
        UUID canonicalServiceId;
        if (requestedCanonical != null) {
            serviceRepository.findById(requestedCanonical)
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "Canonical service not found with id: " + requestedCanonical));
            canonicalServiceId = requestedCanonical;
        } else {
            canonicalServiceId = serviceRepository.findFirstByNameIgnoreCase(request.getName().trim())
                    .map(ServiceEntity::getServiceId)
                    .orElse(fallbackCatId);
        }

        BigDecimal effectiveOriginalPrice = request.getMrp() != null ? request.getMrp() : request.getOriginalPrice();

        ExploreService entity = ExploreService.builder()
                .name(request.getName().trim())
                .slug(slug)
                .description(request.getDescription())
                .category(category)
                .canonicalServiceId(canonicalServiceId)
                .imageUrl(request.getImageUrl())
                .price(request.getPrice())
                .originalPrice(effectiveOriginalPrice)
                .rating(request.getRating() != null ? request.getRating() : new BigDecimal("4.8"))
                .reviewCount(request.getReviewCount() != null ? request.getReviewCount() : 0)
                .displayOrder(request.getDisplayOrder() != null ? request.getDisplayOrder() : 0)
                .isActive(request.getIsActive() != null ? request.getIsActive() : true)
                .isFeatured(request.getIsFeatured() != null ? request.getIsFeatured() : false)
                .build();

        ExploreService saved = exploreServiceRepository.save(entity);
        syncCanonicalServiceFields(saved.getCanonicalServiceId(), request, effectiveOriginalPrice);
        log.info("Created explore service: id={}, name='{}', slug='{}'", saved.getId(), saved.getName(),
                saved.getSlug());
        return toResponse(saved);
    }

    /**
     * Update existing Explore Service
     */
    public ExploreServiceResponse update(UUID id, ExploreServiceRequest request) {
        ExploreService entity = exploreServiceRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new ResourceNotFoundException("ExploreService not found with id: " + id));

        String slug = generateUniqueSlug(request.getName(), request.getSlug(), id);

        ServiceEntity category = null;
        if (request.getCategoryId() != null) {
            category = serviceRepository.findById(request.getCategoryId())
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "Category not found with id: " + request.getCategoryId()));
        }

        entity.setName(request.getName().trim());
        entity.setSlug(slug);
        entity.setDescription(request.getDescription());
        entity.setCategory(category);
        final UUID fallbackUpdateCatId = category != null ? category.getServiceId() : null;
        if (request.getCanonicalServiceId() != null) {
            serviceRepository.findById(request.getCanonicalServiceId())
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "Canonical service not found with id: " + request.getCanonicalServiceId()));
            entity.setCanonicalServiceId(request.getCanonicalServiceId());
        } else if (entity.getCanonicalServiceId() == null) {
            entity.setCanonicalServiceId(
                    serviceRepository.findFirstByNameIgnoreCase(request.getName().trim())
                            .map(ServiceEntity::getServiceId)
                            .orElse(fallbackUpdateCatId));
        }
        BigDecimal effectiveUpdateMrp = request.getMrp() != null ? request.getMrp() : request.getOriginalPrice();
        entity.setImageUrl(request.getImageUrl());
        entity.setPrice(request.getPrice());
        entity.setOriginalPrice(effectiveUpdateMrp);
        if (request.getRating() != null) {
            entity.setRating(request.getRating());
        }
        if (request.getReviewCount() != null) {
            entity.setReviewCount(request.getReviewCount());
        }
        if (request.getDisplayOrder() != null) {
            entity.setDisplayOrder(request.getDisplayOrder());
        }
        if (request.getIsActive() != null) {
            entity.setIsActive(request.getIsActive());
        }
        if (request.getIsFeatured() != null) {
            entity.setIsFeatured(request.getIsFeatured());
        }

        ExploreService saved = exploreServiceRepository.save(entity);
        syncCanonicalServiceFields(saved.getCanonicalServiceId(), request, effectiveUpdateMrp);
        log.info("Updated explore service: id={}, name='{}'", saved.getId(), saved.getName());
        return toResponse(saved);
    }

    /**
     * Toggle Active Status
     */
    public ExploreServiceResponse toggleActive(UUID id, boolean isActive) {
        ExploreService entity = exploreServiceRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new ResourceNotFoundException("ExploreService not found with id: " + id));
        entity.setIsActive(isActive);
        ExploreService saved = exploreServiceRepository.save(entity);
        log.info("Toggled active status for explore service id={}: isActive={}", id, isActive);
        return toResponse(saved);
    }

    /**
     * Reorder Explore Services in batch
     */
    public void reorder(List<ReorderExploreServicesRequest.OrderItem> items) {
        if (items == null || items.isEmpty())
            return;

        for (ReorderExploreServicesRequest.OrderItem item : items) {
            exploreServiceRepository.findByIdAndDeletedAtIsNull(item.getId()).ifPresent(service -> {
                service.setDisplayOrder(item.getDisplayOrder());
                exploreServiceRepository.save(service);
            });
        }
        log.info("Reordered {} explore services", items.size());
    }

    /**
     * Delete explore service (soft delete by default, hard delete optional)
     */
    public void delete(UUID id, boolean hardDelete) {
        ExploreService entity = exploreServiceRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("ExploreService not found with id: " + id));

        if (hardDelete) {
            exploreServiceRepository.delete(entity);
            log.info("Hard deleted explore service id={}", id);
        } else {
            entity.setIsActive(false);
            entity.setDeletedAt(Instant.now());
            exploreServiceRepository.save(entity);
            log.info("Soft deleted explore service id={}", id);
        }
    }

    // --- Helper: Generate unique slug ---
    private String generateUniqueSlug(String name, String proposedSlug, UUID existingId) {
        String base = (proposedSlug != null && !proposedSlug.trim().isEmpty())
                ? proposedSlug.trim()
                : name;

        String normalized = base.toLowerCase(Locale.ENGLISH)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("(^-|-$)", "");

        if (normalized.isEmpty()) {
            normalized = "service";
        }

        String candidate = normalized;
        int counter = 1;

        while (isSlugTaken(candidate, existingId)) {
            candidate = normalized + "-" + counter;
            counter++;
        }

        return candidate;
    }

    private boolean isSlugTaken(String slug, UUID existingId) {
        if (existingId == null) {
            return exploreServiceRepository.existsBySlugAndDeletedAtIsNull(slug);
        } else {
            return exploreServiceRepository.existsBySlugAndIdNot(slug, existingId);
        }
    }

    private void syncCanonicalServiceFields(UUID canonicalServiceId, ExploreServiceRequest request, BigDecimal effectiveMrp) {
        if (canonicalServiceId == null || request == null) {
            return;
        }
        boolean hasExtendedPricing = request.getGstPercentage() != null
                || effectiveMrp != null
                || request.getEstimatedMinutes() != null
                || request.getMinDurationMinutes() != null
                || request.getMaxDurationMinutes() != null
                || request.getWorkerPayout() != null
                || request.getPricingType() != null;
        if (!hasExtendedPricing) {
            return;
        }
        serviceRepository.findById(canonicalServiceId).ifPresent(svc -> {
            if (request.getPrice() != null) {
                BigDecimal base = request.getPrice().setScale(2, RoundingMode.HALF_UP);
                svc.setBasePrice(base);
                svc.setStartingPrice(base);
            }
            if (effectiveMrp != null) {
                svc.setMrp(effectiveMrp.setScale(2, RoundingMode.HALF_UP));
            }
            if (request.getGstPercentage() != null) {
                svc.setGstPercentage(request.getGstPercentage().setScale(2, RoundingMode.HALF_UP));
            }
            Integer minDur = request.getMinDurationMinutes() != null
                    ? request.getMinDurationMinutes()
                    : request.getEstimatedMinutes();
            if (minDur != null && minDur > 0) {
                svc.setMinDurationMinutes(minDur);
                svc.setEstimatedMinutes(minDur);
            }
            if (request.getMaxDurationMinutes() != null && request.getMaxDurationMinutes() > 0) {
                int floor = svc.getMinDurationMinutes() != null ? svc.getMinDurationMinutes() : 60;
                svc.setMaxDurationMinutes(Math.max(floor, request.getMaxDurationMinutes()));
            }
            if (request.getPricingType() != null) {
                svc.setPricingType(request.getPricingType());
                if (request.getPricingType() == PricingModel.STARTING_FROM) {
                    svc.setRequireConfirmedQuote(true);
                }
            }
            BigDecimal baseForPayout = svc.getBasePrice() != null ? svc.getBasePrice() : BigDecimal.ZERO;
            if (request.getWorkerPayout() != null) {
                BigDecimal payout = request.getWorkerPayout().min(baseForPayout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
                svc.setWorkerPayout(payout);
                svc.setPlatformCommission(baseForPayout.subtract(payout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP));
            } else if (svc.getWorkerPayout() == null) {
                BigDecimal payout = baseForPayout.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP);
                svc.setWorkerPayout(payout);
                svc.setPlatformCommission(baseForPayout.subtract(payout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP));
            }
            svc.setPricingVersion((svc.getPricingVersion() != null ? svc.getPricingVersion() : 1) + 1);
            ServiceEntity savedSvc = serviceRepository.save(svc);
            if (serviceCatalogSyncService != null) {
                serviceCatalogSyncService.recordServiceEvent(savedSvc, "SERVICE_PRICING_UPDATED");
            }
        });
    }

    // --- Helper: Entity to Response DTO ---
    private ExploreServiceResponse toResponse(ExploreService entity) {
        UUID resolvedCanonicalId = entity.getCanonicalServiceId() != null
                ? entity.getCanonicalServiceId()
                : (entity.getCategory() != null ? entity.getCategory().getServiceId() : null);
        ServiceEntity canonical = resolvedCanonicalId != null
                ? serviceRepository.findById(resolvedCanonicalId).orElse(entity.getCategory())
                : entity.getCategory();
        BigDecimal effectivePrice = entity.getPrice() != null
                ? entity.getPrice()
                : (canonical != null ? canonical.getBasePrice() : BigDecimal.ZERO);
        BigDecimal effectiveMrp = entity.getOriginalPrice() != null
                ? entity.getOriginalPrice()
                : (canonical != null ? canonical.getMrp() : null);
        BigDecimal workerPayout = canonical != null && canonical.getWorkerPayout() != null
                ? canonical.getWorkerPayout()
                : (effectivePrice != null ? effectivePrice.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP) : null);
        BigDecimal platformCommission = canonical != null && canonical.getPlatformCommission() != null
                ? canonical.getPlatformCommission()
                : (effectivePrice != null && workerPayout != null
                    ? effectivePrice.subtract(workerPayout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)
                    : null);
        Integer minDur = canonical != null && canonical.getMinDurationMinutes() != null
                ? canonical.getMinDurationMinutes()
                : (canonical != null && canonical.getEstimatedMinutes() != null ? canonical.getEstimatedMinutes() : 60);
        Integer maxDur = canonical != null && canonical.getMaxDurationMinutes() != null
                ? canonical.getMaxDurationMinutes()
                : Math.max(minDur, 240);

        return ExploreServiceResponse.builder()
                .id(entity.getId())
                .name(entity.getName())
                .slug(entity.getSlug())
                .description(entity.getDescription())
                .categoryId(entity.getCategory() != null ? entity.getCategory().getServiceId() : null)
                .canonicalServiceId(resolvedCanonicalId)
                .categoryName(entity.getCategory() != null ? entity.getCategory().getName() : null)
                .imageUrl(entity.getImageUrl())
                .price(effectivePrice)
                .originalPrice(effectiveMrp)
                .mrp(effectiveMrp)
                .gstPercentage(canonical != null && canonical.getGstPercentage() != null
                        ? canonical.getGstPercentage()
                        : new BigDecimal("18.00"))
                .estimatedMinutes(minDur)
                .minDurationMinutes(minDur)
                .maxDurationMinutes(maxDur)
                .workerPayout(workerPayout)
                .platformCommission(platformCommission)
                .pricingType(canonical != null && canonical.getPricingType() != null
                        ? canonical.getPricingType()
                        : PricingModel.FIXED)
                .pricingVersion(canonical != null && canonical.getPricingVersion() != null
                        ? canonical.getPricingVersion()
                        : 1)
                .rating(entity.getRating())
                .reviewCount(entity.getReviewCount())
                .displayOrder(entity.getDisplayOrder())
                .isActive(entity.getIsActive())
                .isFeatured(entity.getIsFeatured())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }
}
