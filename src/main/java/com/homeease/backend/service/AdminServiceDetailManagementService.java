package com.homeease.backend.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.dto.AdminServiceManagementDto.*;
import com.homeease.backend.dto.ServiceDetailDto.*;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.GenderPreference;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.model.enums.ServiceStatus;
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

@Service
@Transactional
public class AdminServiceDetailManagementService {

    private static final Logger log = LoggerFactory.getLogger(AdminServiceDetailManagementService.class);

    private final ServiceRepository serviceRepository;
    private final ServiceDurationRepository durationRepository;
    private final ServicePackageRepository packageRepository;
    private final ServiceFeatureRepository featureRepository;
    private final ServiceHowItWorksRepository howItWorksRepository;
    private final ServiceInstructionRepository instructionRepository;
    private final ServiceImageRepository imageRepository;
    private final ObjectMapper objectMapper;
    private final ServiceDefaultResolutionService resolutionService;

    @Autowired(required = false)
    private ServiceCatalogSyncService serviceCatalogSyncService;

    public AdminServiceDetailManagementService(
            ServiceRepository serviceRepository,
            ServiceDurationRepository durationRepository,
            ServicePackageRepository packageRepository,
            ServiceFeatureRepository featureRepository,
            ServiceHowItWorksRepository howItWorksRepository,
            ServiceInstructionRepository instructionRepository,
            ServiceImageRepository imageRepository,
            ObjectMapper objectMapper) {
        this(serviceRepository, durationRepository, packageRepository, featureRepository,
                howItWorksRepository, instructionRepository, imageRepository, objectMapper, null);
    }

    @Autowired
    public AdminServiceDetailManagementService(
            ServiceRepository serviceRepository,
            ServiceDurationRepository durationRepository,
            ServicePackageRepository packageRepository,
            ServiceFeatureRepository featureRepository,
            ServiceHowItWorksRepository howItWorksRepository,
            ServiceInstructionRepository instructionRepository,
            ServiceImageRepository imageRepository,
            ObjectMapper objectMapper,
            ServiceDefaultResolutionService resolutionService) {
        this.serviceRepository = serviceRepository;
        this.durationRepository = durationRepository;
        this.packageRepository = packageRepository;
        this.featureRepository = featureRepository;
        this.howItWorksRepository = howItWorksRepository;
        this.instructionRepository = instructionRepository;
        this.imageRepository = imageRepository;
        this.objectMapper = objectMapper;
        this.resolutionService = resolutionService;
    }

    /**
     * Create new service master and sync its deterministic default sub-service atomically
     */
    public ServiceEntity createService(CreateServiceRequest req) {
        String cleanName = req.getName().trim();
        String slug = resolutionService != null
                ? resolutionService.normalizeSlug(req.getSlug(), cleanName)
                : cleanName.toLowerCase().replaceAll("[^a-z0-9]+", "-");
        if (resolutionService != null) {
            resolutionService.validateUniqueSlug(slug, null);
        }
        BigDecimal price = req.getBasePrice() != null
                ? req.getBasePrice()
                : (req.getStartingPrice() != null ? req.getStartingPrice() : new BigDecimal("99.00"));
        int mins = (req.getEstimatedMinutes() != null && req.getEstimatedMinutes() > 0)
                ? req.getEstimatedMinutes()
                : 60;
        String bookingTypesCsv = resolutionService != null
                ? resolutionService.formatAndValidateBookingTypes(req.getBookingTypesList(), req.getBookingTypes())
                : (req.getBookingTypes() != null ? req.getBookingTypes() : "INSTANT,SCHEDULED");

        int minDur = (req.getMinDurationMinutes() != null && req.getMinDurationMinutes() > 0)
                ? req.getMinDurationMinutes()
                : mins;
        int maxDur = (req.getMaxDurationMinutes() != null && req.getMaxDurationMinutes() >= minDur)
                ? req.getMaxDurationMinutes()
                : Math.max(minDur, 240);
        int intervalMins = (req.getAdditionalIntervalMinutes() != null && req.getAdditionalIntervalMinutes() > 0)
                ? req.getAdditionalIntervalMinutes()
                : 30;
        BigDecimal intervalPrice = req.getAdditionalIntervalPrice() != null
                ? req.getAdditionalIntervalPrice().setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        BigDecimal workerPayout = req.getWorkerPayout() != null
                ? req.getWorkerPayout().min(price).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)
                : price.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP);
        BigDecimal commission = price.subtract(workerPayout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        PricingModel model = req.getPricingType() != null ? req.getPricingType() : PricingModel.FIXED;
        ServiceStatus status = req.getStatus() != null
                ? req.getStatus()
                : (Boolean.FALSE.equals(req.getIsActive()) ? ServiceStatus.ARCHIVED : ServiceStatus.PUBLISHED);
        boolean active = status == ServiceStatus.PUBLISHED && (req.getIsActive() == null || Boolean.TRUE.equals(req.getIsActive()));
        boolean instantEnabled = req.getInstantBookingEnabled() != null
                ? req.getInstantBookingEnabled()
                : (bookingTypesCsv == null || bookingTypesCsv.contains("INSTANT"));
        boolean scheduledEnabled = req.getScheduledBookingEnabled() != null
                ? req.getScheduledBookingEnabled()
                : (bookingTypesCsv == null || bookingTypesCsv.contains("SCHEDULED"));

        ServiceEntity service = ServiceEntity.builder()
                .serviceCode(req.getServiceCode() != null && !req.getServiceCode().isBlank() ? req.getServiceCode().trim().toUpperCase() : null)
                .status(status)
                .name(cleanName)
                .slug(slug)
                .subtitle(req.getShortDescription() != null ? req.getShortDescription() : req.getSubtitle())
                .description(req.getDescription())
                .imageUrl(req.getImageUrl())
                .bannerImage(req.getBannerImage() != null ? req.getBannerImage() : req.getImageUrl())
                .rating(req.getRating() != null ? req.getRating() : new BigDecimal("4.8"))
                .totalReviews(req.getTotalReviews() != null ? req.getTotalReviews() : 0)
                .basePrice(price)
                .startingPrice(req.getStartingPrice() != null ? req.getStartingPrice() : price)
                .mrp(req.getMrp() != null ? req.getMrp().setScale(2, RoundingMode.HALF_UP) : null)
                .estimatedMinutes(minDur)
                .minDurationMinutes(minDur)
                .maxDurationMinutes(maxDur)
                .additionalIntervalMinutes(intervalMins)
                .additionalIntervalPrice(intervalPrice)
                .gstPercentage(req.getGstPercentage() != null ? req.getGstPercentage().setScale(2, RoundingMode.HALF_UP) : null)
                .workerPayout(workerPayout)
                .platformCommission(commission)
                .pricingType(model)
                .requireConfirmedQuote(req.getRequireConfirmedQuote() != null
                        ? req.getRequireConfirmedQuote()
                        : model == PricingModel.STARTING_FROM)
                .cancellationPolicy(req.getCancellationPolicy() != null
                        ? req.getCancellationPolicy()
                        : "Free cancellation up to 2 hours before scheduled slot.")
                .bookingTypes(bookingTypesCsv)
                .instantBookingEnabled(instantEnabled)
                .scheduledBookingEnabled(scheduledEnabled)
                .advanceBookingDays(req.getAdvanceBookingDays() != null ? req.getAdvanceBookingDays() : 14)
                .minNoticeMinutes(req.getMinNoticeMinutes() != null ? req.getMinNoticeMinutes() : 30)
                .bufferDurationMinutes(req.getBufferDurationMinutes() != null ? req.getBufferDurationMinutes() : 15)
                .genderPreference(req.getGenderPreference() != null ? req.getGenderPreference() : GenderPreference.ANY)
                .equipmentRequirements(req.getEquipmentRequirements())
                .requireCompletionPhoto(req.getRequireCompletionPhoto() != null ? req.getRequireCompletionPhoto() : false)
                .requireStartPin(req.getRequireStartPin() != null ? req.getRequireStartPin() : true)
                .allPincodesEnabled(req.getAllPincodesEnabled() != null ? req.getAllPincodesEnabled() : true)
                .includedTasksJson(resolutionService != null && req.getIncludedTasks() != null
                        ? resolutionService.toStringListJson(req.getIncludedTasks()) : "[]")
                .excludedTasksJson(resolutionService != null && req.getExcludedTasks() != null
                        ? resolutionService.toStringListJson(req.getExcludedTasks()) : "[]")
                .eligibleSkillsJson(resolutionService != null && req.getEligibleSkills() != null
                        ? resolutionService.toStringListJson(req.getEligibleSkills()) : "[]")
                .isActive(active)
                .publishedAt(status == ServiceStatus.PUBLISHED ? Instant.now() : null)
                .isFeatured(req.getIsFeatured() != null ? req.getIsFeatured() : false)
                .displayOrder(req.getDisplayOrder() != null ? req.getDisplayOrder() : 0)
                .build();
        ServiceEntity saved = serviceRepository.save(service);
        if (resolutionService != null) {
            resolutionService.ensureAndSyncDefaultSubService(saved);
        }
        syncOutbox(saved, "SERVICE_CREATED");
        return saved;
    }

    /**
     * Update service master and sync its deterministic default sub-service
     */
    public ServiceEntity updateService(UUID serviceId, CreateServiceRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));

        boolean pricingChanged = req.getBasePrice() != null
                || req.getStartingPrice() != null
                || req.getMrp() != null
                || req.getEstimatedMinutes() != null
                || req.getMinDurationMinutes() != null
                || req.getMaxDurationMinutes() != null
                || req.getAdditionalIntervalMinutes() != null
                || req.getAdditionalIntervalPrice() != null
                || req.getGstPercentage() != null
                || req.getWorkerPayout() != null
                || req.getRequireConfirmedQuote() != null
                || req.getPricingType() != null;

        if (req.getName() != null) service.setName(req.getName().trim());
        if (req.getServiceCode() != null && !req.getServiceCode().isBlank()) {
            service.setServiceCode(req.getServiceCode().trim().toUpperCase());
        }
        if (req.getSlug() != null && !req.getSlug().isBlank() && resolutionService != null) {
            String normalizedSlug = resolutionService.normalizeSlug(req.getSlug(), service.getName());
            resolutionService.validateUniqueSlug(normalizedSlug, serviceId);
            service.setSlug(normalizedSlug);
        }
        if (req.getShortDescription() != null) {
            service.setSubtitle(req.getShortDescription());
        } else if (req.getSubtitle() != null) {
            service.setSubtitle(req.getSubtitle());
        }
        if (req.getDescription() != null) service.setDescription(req.getDescription());
        if (req.getImageUrl() != null) service.setImageUrl(req.getImageUrl());
        if (req.getBannerImage() != null) service.setBannerImage(req.getBannerImage());
        if (req.getRating() != null) service.setRating(req.getRating());
        if (req.getTotalReviews() != null) service.setTotalReviews(req.getTotalReviews());
        if (req.getBasePrice() != null) {
            service.setBasePrice(req.getBasePrice().setScale(2, RoundingMode.HALF_UP));
            service.setStartingPrice(req.getBasePrice().setScale(2, RoundingMode.HALF_UP));
        } else if (req.getStartingPrice() != null) {
            service.setStartingPrice(req.getStartingPrice().setScale(2, RoundingMode.HALF_UP));
            service.setBasePrice(req.getStartingPrice().setScale(2, RoundingMode.HALF_UP));
        }
        if (req.getMrp() != null) service.setMrp(req.getMrp().setScale(2, RoundingMode.HALF_UP));
        if (req.getMinDurationMinutes() != null && req.getMinDurationMinutes() > 0) {
            service.setMinDurationMinutes(req.getMinDurationMinutes());
            service.setEstimatedMinutes(req.getMinDurationMinutes());
        } else if (req.getEstimatedMinutes() != null && req.getEstimatedMinutes() > 0) {
            service.setEstimatedMinutes(req.getEstimatedMinutes());
            service.setMinDurationMinutes(req.getEstimatedMinutes());
        }
        if (req.getMaxDurationMinutes() != null && req.getMaxDurationMinutes() > 0) {
            service.setMaxDurationMinutes(req.getMaxDurationMinutes());
        }
        if (req.getAdditionalIntervalMinutes() != null && req.getAdditionalIntervalMinutes() > 0) {
            service.setAdditionalIntervalMinutes(req.getAdditionalIntervalMinutes());
        }
        if (req.getAdditionalIntervalPrice() != null) {
            service.setAdditionalIntervalPrice(req.getAdditionalIntervalPrice().setScale(2, RoundingMode.HALF_UP));
        }
        if (req.getGstPercentage() != null) {
            service.setGstPercentage(req.getGstPercentage().setScale(2, RoundingMode.HALF_UP));
        }
        if (req.getWorkerPayout() != null || req.getBasePrice() != null || req.getStartingPrice() != null) {
            BigDecimal currentBase = service.getBasePrice() != null ? service.getBasePrice() : BigDecimal.ZERO;
            BigDecimal payout = req.getWorkerPayout() != null
                    ? req.getWorkerPayout().min(currentBase).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)
                    : (service.getWorkerPayout() != null && req.getBasePrice() == null
                        ? service.getWorkerPayout().min(currentBase).max(BigDecimal.ZERO)
                        : currentBase.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP));
            service.setWorkerPayout(payout);
            service.setPlatformCommission(currentBase.subtract(payout).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP));
        }
        if (req.getPricingType() != null) {
            service.setPricingType(req.getPricingType());
        }
        if (req.getRequireConfirmedQuote() != null) {
            service.setRequireConfirmedQuote(req.getRequireConfirmedQuote());
        } else if (service.getPricingType() == PricingModel.STARTING_FROM) {
            service.setRequireConfirmedQuote(true);
        }
        if (req.getCancellationPolicy() != null) service.setCancellationPolicy(req.getCancellationPolicy());
        if (req.getBookingTypesList() != null && resolutionService != null) {
            service.setBookingTypes(resolutionService.formatAndValidateBookingTypes(
                    req.getBookingTypesList(), service.getBookingTypes()));
        } else if (req.getBookingTypes() != null) {
            service.setBookingTypes(req.getBookingTypes());
        }
        if (req.getInstantBookingEnabled() != null) service.setInstantBookingEnabled(req.getInstantBookingEnabled());
        if (req.getScheduledBookingEnabled() != null) service.setScheduledBookingEnabled(req.getScheduledBookingEnabled());
        if (req.getAdvanceBookingDays() != null) service.setAdvanceBookingDays(req.getAdvanceBookingDays());
        if (req.getMinNoticeMinutes() != null) service.setMinNoticeMinutes(req.getMinNoticeMinutes());
        if (req.getBufferDurationMinutes() != null) service.setBufferDurationMinutes(req.getBufferDurationMinutes());
        if (req.getGenderPreference() != null) service.setGenderPreference(req.getGenderPreference());
        if (req.getEquipmentRequirements() != null) service.setEquipmentRequirements(req.getEquipmentRequirements());
        if (req.getRequireCompletionPhoto() != null) service.setRequireCompletionPhoto(req.getRequireCompletionPhoto());
        if (req.getRequireStartPin() != null) service.setRequireStartPin(req.getRequireStartPin());
        if (req.getAllPincodesEnabled() != null) service.setAllPincodesEnabled(req.getAllPincodesEnabled());
        if (resolutionService != null && req.getIncludedTasks() != null) {
            service.setIncludedTasksJson(resolutionService.toStringListJson(req.getIncludedTasks()));
        }
        if (resolutionService != null && req.getExcludedTasks() != null) {
            service.setExcludedTasksJson(resolutionService.toStringListJson(req.getExcludedTasks()));
        }
        if (resolutionService != null && req.getEligibleSkills() != null) {
            service.setEligibleSkillsJson(resolutionService.toStringListJson(req.getEligibleSkills()));
        }
        if (req.getStatus() != null) {
            service.setStatus(req.getStatus());
            if (req.getStatus() == ServiceStatus.DRAFT || req.getStatus() == ServiceStatus.ARCHIVED) {
                service.setIsActive(false);
            } else if (req.getStatus() == ServiceStatus.PUBLISHED && req.getIsActive() == null) {
                service.setIsActive(true);
            }
        }
        if (req.getIsActive() != null) service.setIsActive(req.getIsActive());
        if (req.getIsFeatured() != null) service.setIsFeatured(req.getIsFeatured());
        if (req.getDisplayOrder() != null) service.setDisplayOrder(req.getDisplayOrder());
        if (pricingChanged) {
            service.setPricingVersion((service.getPricingVersion() != null ? service.getPricingVersion() : 1) + 1);
        }

        ServiceEntity saved = serviceRepository.save(service);
        if (resolutionService != null) {
            resolutionService.ensureAndSyncDefaultSubService(saved);
        }
        syncOutbox(saved, "SERVICE_UPDATED");
        return saved;
    }

    /**
     * Toggle service status
     */
    public ServiceEntity toggleStatus(UUID serviceId, Boolean isActive) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        service.setIsActive(isActive);
        service.setStatus(Boolean.TRUE.equals(isActive)
                ? com.homeease.backend.model.enums.ServiceStatus.PUBLISHED
                : com.homeease.backend.model.enums.ServiceStatus.ARCHIVED);
        ServiceEntity saved = serviceRepository.save(service);
        if (resolutionService != null) {
            resolutionService.ensureAndSyncDefaultSubService(saved);
        }
        syncOutbox(saved, Boolean.TRUE.equals(isActive) ? "SERVICE_PUBLISHED" : "SERVICE_DEACTIVATED");
        return saved;
    }

    // --- Durations ---

    @Transactional(readOnly = true)
    public List<DurationDto> getDurationsForAdmin(UUID serviceId) {
        if (!serviceRepository.existsById(serviceId)) {
            throw new ResourceNotFoundException("Service not found: " + serviceId);
        }
        return durationRepository.findByService_ServiceIdOrderByDisplayOrderAscMinutesAsc(serviceId)
                .stream()
                .map(this::toDurationDto)
                .toList();
    }

    public DurationDto addDuration(UUID serviceId, CreateDurationRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        validateDurationOptionInputs(service, req.getMinutes(), req.getPrice(), req.getOriginalPrice(), req.getWorkerPayout(), null);
        includeDurationInBounds(service, req.getMinutes());

        boolean makeDefault = Boolean.TRUE.equals(req.getIsDefault());
        List<ServiceDuration> existing = durationRepository.findByService_ServiceIdOrderByDisplayOrderAscMinutesAsc(serviceId);
        if (makeDefault) {
            for (ServiceDuration item : existing) {
                if (Boolean.TRUE.equals(item.getIsDefault())) {
                    item.setIsDefault(false);
                    durationRepository.save(item);
                }
            }
        } else if (existing.isEmpty() && (req.getIsActive() == null || Boolean.TRUE.equals(req.getIsActive()))) {
            makeDefault = true;
        }

        BigDecimal payout = resolveOptionPayout(service, req.getPrice(), req.getWorkerPayout());
        ServiceDuration d = ServiceDuration.builder()
                .service(service)
                .minutes(req.getMinutes())
                .label(req.getLabel() != null && !req.getLabel().isBlank()
                        ? req.getLabel().trim()
                        : ServiceDefaultResolutionService.formatReadableDurationLabel(req.getMinutes()))
                .price(req.getPrice().setScale(2, RoundingMode.HALF_UP))
                .originalPrice(req.getOriginalPrice() != null ? req.getOriginalPrice().setScale(2, RoundingMode.HALF_UP) : null)
                .workerPayout(payout)
                .isDefault(makeDefault)
                .pricingMode(req.getPricingMode() != null && !req.getPricingMode().isBlank() ? req.getPricingMode().trim().toUpperCase() : "MANUAL")
                .isPopular(req.getIsPopular() != null ? req.getIsPopular() : makeDefault)
                .isActive(req.getIsActive() != null ? req.getIsActive() : true)
                .displayOrder(req.getDisplayOrder() != null ? req.getDisplayOrder() : existing.size())
                .build();
        d = durationRepository.save(d);
        if (makeDefault) {
            service.setDefaultDurationMinutes(d.getMinutes());
            service.setEstimatedMinutes(d.getMinutes());
        }
        ensureSingleActiveDefault(service);
        bumpPricingAndSync(service, "SERVICE_PRICING_UPDATED");

        return toDurationDto(d);
    }

    public DurationDto updateDuration(UUID durationId, CreateDurationRequest req) {
        ServiceDuration d = durationRepository.findById(durationId)
                .orElseThrow(() -> new ResourceNotFoundException("Duration not found: " + durationId));
        ServiceEntity service = d.getService();

        Integer nextMinutes = req.getMinutes() != null ? req.getMinutes() : d.getMinutes();
        BigDecimal nextPrice = req.getPrice() != null ? req.getPrice() : d.getPrice();
        BigDecimal nextOriginal = req.getOriginalPrice() != null ? req.getOriginalPrice() : d.getOriginalPrice();
        BigDecimal nextPayout = req.getWorkerPayout() != null ? req.getWorkerPayout() : d.getWorkerPayout();
        validateDurationOptionInputs(service, nextMinutes, nextPrice, nextOriginal, nextPayout, durationId);
        includeDurationInBounds(service, nextMinutes);

        if (req.getMinutes() != null) d.setMinutes(req.getMinutes());
        if (req.getLabel() != null && !req.getLabel().isBlank()) {
            d.setLabel(req.getLabel().trim());
        } else if (req.getMinutes() != null) {
            d.setLabel(ServiceDefaultResolutionService.formatReadableDurationLabel(req.getMinutes()));
        }
        if (req.getPrice() != null) d.setPrice(req.getPrice().setScale(2, RoundingMode.HALF_UP));
        if (req.getOriginalPrice() != null) d.setOriginalPrice(req.getOriginalPrice().setScale(2, RoundingMode.HALF_UP));
        if (req.getWorkerPayout() != null) d.setWorkerPayout(resolveOptionPayout(service, nextPrice, req.getWorkerPayout()));
        if (req.getPricingMode() != null && !req.getPricingMode().isBlank()) d.setPricingMode(req.getPricingMode().trim().toUpperCase());
        if (req.getIsPopular() != null) d.setIsPopular(req.getIsPopular());
        if (req.getIsActive() != null) d.setIsActive(req.getIsActive());
        if (req.getDisplayOrder() != null) d.setDisplayOrder(req.getDisplayOrder());

        if (Boolean.TRUE.equals(req.getIsDefault())) {
            if (Boolean.FALSE.equals(d.getIsActive())) {
                throw new BadRequestException("Default duration option must be active.");
            }
            for (ServiceDuration other : durationRepository.findByService_ServiceIdOrderByDisplayOrderAscMinutesAsc(service.getServiceId())) {
                if (!other.getDurationId().equals(durationId) && Boolean.TRUE.equals(other.getIsDefault())) {
                    other.setIsDefault(false);
                    durationRepository.save(other);
                }
            }
            d.setIsDefault(true);
            service.setDefaultDurationMinutes(d.getMinutes());
        } else if (Boolean.FALSE.equals(req.getIsDefault())) {
            d.setIsDefault(false);
        }

        d = durationRepository.save(d);
        ensureSingleActiveDefault(service);
        bumpPricingAndSync(service, "SERVICE_PRICING_UPDATED");

        return toDurationDto(d);
    }

    public List<DurationDto> saveDurationsBulk(UUID serviceId, BulkDurationOptionsRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));

        if (req.getPricingType() != null) {
            service.setPricingType(req.getPricingType());
        }
        if (req.getDurationUnit() != null && !req.getDurationUnit().isBlank()) {
            String unit = req.getDurationUnit().trim().toUpperCase();
            if (!"MINUTES".equals(unit) && !"HOURS".equals(unit)) {
                throw new BadRequestException("durationUnit must be MINUTES or HOURS.");
            }
            service.setDurationUnit(unit);
        }
        if (req.getMinDurationMinutes() != null) {
            if (req.getMinDurationMinutes() < 1) {
                throw new BadRequestException("minDurationMinutes must be positive.");
            }
            service.setMinDurationMinutes(req.getMinDurationMinutes());
        }
        if (req.getMaxDurationMinutes() != null) {
            int effectiveMin = service.getMinDurationMinutes() != null ? service.getMinDurationMinutes() : 15;
            if (req.getMaxDurationMinutes() < effectiveMin) {
                throw new BadRequestException("maxDurationMinutes cannot be less than minDurationMinutes.");
            }
            service.setMaxDurationMinutes(req.getMaxDurationMinutes());
        }
        if (req.getDurationIntervalMinutes() != null) {
            if (req.getDurationIntervalMinutes() < 1) {
                throw new BadRequestException("durationIntervalMinutes must be a positive integer.");
            }
            service.setDurationIntervalMinutes(req.getDurationIntervalMinutes());
        }
        if (req.getDefaultDurationMinutes() != null && req.getDefaultDurationMinutes() > 0) {
            service.setDefaultDurationMinutes(req.getDefaultDurationMinutes());
        }
        if (req.getBasePrice() != null) {
            service.setBasePrice(req.getBasePrice().setScale(2, RoundingMode.HALF_UP));
        }
        if (req.getHourlyPrice() != null) {
            service.setHourlyPrice(req.getHourlyPrice().setScale(2, RoundingMode.HALF_UP));
        }
        if (req.getAdditionalIntervalMinutes() != null && req.getAdditionalIntervalMinutes() > 0) {
            service.setAdditionalIntervalMinutes(req.getAdditionalIntervalMinutes());
        }
        if (req.getAdditionalIntervalPrice() != null) {
            service.setAdditionalIntervalPrice(req.getAdditionalIntervalPrice().setScale(2, RoundingMode.HALF_UP));
        }
        if (req.getWorkerPayout() != null) {
            service.setWorkerPayout(req.getWorkerPayout().setScale(2, RoundingMode.HALF_UP));
        }
        if (req.getAllowAdditionalTime() != null) {
            service.setAllowAdditionalTime(req.getAllowAdditionalTime());
        }
        if (req.getMaxExtensionMinutes() != null) {
            if (req.getMaxExtensionMinutes() < 0) {
                throw new BadRequestException("maxExtensionMinutes cannot be negative.");
            }
            service.setMaxExtensionMinutes(req.getMaxExtensionMinutes());
        }
        if (req.getWorkerBufferMinutes() != null) {
            if (req.getWorkerBufferMinutes() < 0) {
                throw new BadRequestException("workerBufferMinutes cannot be negative.");
            }
            service.setBufferDurationMinutes(req.getWorkerBufferMinutes());
        }
        service = serviceRepository.save(service);

        List<DurationOptionPayload> payloads = Boolean.TRUE.equals(req.getAutoGenerate())
                ? generateAutoDurationPayloads(
                        service,
                        req.getMinDurationMinutes(),
                        req.getMaxDurationMinutes(),
                        req.getDurationIntervalMinutes(),
                        req.getDefaultDurationMinutes())
                : (req.getOptions() != null ? req.getOptions() : Collections.emptyList());

        List<DurationDto> saved = replaceServiceDurationsInternal(service, payloads);
        bumpPricingAndSync(service, "SERVICE_PRICING_UPDATED");
        return saved;
    }

    public List<DurationDto> reorderDurations(UUID serviceId, ReorderDurationsRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
        List<ServiceDuration> existing = durationRepository.findByService_ServiceIdOrderByDisplayOrderAscMinutesAsc(serviceId);
        Map<UUID, ServiceDuration> byId = new LinkedHashMap<>();
        for (ServiceDuration d : existing) {
            byId.put(d.getDurationId(), d);
        }
        int order = 0;
        Set<UUID> seen = new HashSet<>();
        if (req.getDurationIds() != null) {
            for (UUID id : req.getDurationIds()) {
                ServiceDuration d = byId.get(id);
                if (d == null) {
                    throw new BadRequestException("Duration " + id + " does not belong to service " + serviceId);
                }
                d.setDisplayOrder(order++);
                seen.add(id);
                durationRepository.save(d);
            }
        }
        for (ServiceDuration d : existing) {
            if (!seen.contains(d.getDurationId())) {
                d.setDisplayOrder(order++);
                durationRepository.save(d);
            }
        }
        bumpPricingAndSync(service, "SERVICE_PRICING_UPDATED");
        return getDurationsForAdmin(serviceId);
    }

    public void deleteDuration(UUID durationId) {
        ServiceDuration d = durationRepository.findById(durationId)
                .orElseThrow(() -> new ResourceNotFoundException("Duration not found: " + durationId));
        ServiceEntity svc = d.getService();
        durationRepository.deleteById(durationId);
        durationRepository.flush();
        ensureSingleActiveDefault(svc);
        bumpPricingAndSync(svc, "SERVICE_PRICING_UPDATED");
    }

    public List<DurationDto> replaceServiceDurationsInternal(ServiceEntity service, List<DurationOptionPayload> payloads) {
        UUID serviceId = service.getServiceId();
        if (payloads == null || payloads.isEmpty()) {
            durationRepository.deleteByService_ServiceId(serviceId);
            durationRepository.flush();
            return Collections.emptyList();
        }

        Set<Integer> seenMinutes = new HashSet<>();
        int defaultCount = 0;


        for (DurationOptionPayload p : payloads) {
            if (p.getMinutes() == null || p.getMinutes() < 1) {
                throw new BadRequestException("Duration minutes must be a positive integer.");
            }
            if (!seenMinutes.add(p.getMinutes())) {
                throw new BadRequestException("Duplicate duration option detected: " + p.getMinutes() + " minutes.");
            }
            if (p.getPrice() == null || p.getPrice().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BadRequestException("Price for " + p.getMinutes() + " minutes must be strictly positive.");
            }
            if (p.getOriginalPrice() != null && p.getOriginalPrice().compareTo(p.getPrice()) < 0) {
                throw new BadRequestException("MRP/originalPrice for " + p.getMinutes() + " minutes cannot be below selling price.");
            }
            if (p.getWorkerPayout() != null && p.getWorkerPayout().compareTo(p.getPrice()) > 0) {
                throw new BadRequestException("Worker payout for " + p.getMinutes() + " minutes cannot exceed option price.");
            }
            boolean isActive = p.getActive() != null ? p.getActive() : (p.getIsActive() == null || p.getIsActive());
            if (Boolean.TRUE.equals(p.getIsDefault())) {
                if (!isActive) {
                    throw new BadRequestException("Default duration option (" + p.getMinutes() + " mins) cannot be disabled.");
                }
                defaultCount++;
            }
        }
        if (defaultCount > 1) {
            throw new BadRequestException("Only one duration option can be marked as default.");
        }

        // Explicit minute options may extend the generation range. All validation is
        // complete before changing any service bounds.
        for (DurationOptionPayload p : payloads) {
            includeDurationInBounds(service, p.getMinutes());
        }

        // Preserve durationIds for matched minutes when existing bookings/cart items reference them
        List<ServiceDuration> existing = durationRepository.findByService_ServiceIdOrderByDisplayOrderAscMinutesAsc(serviceId);
        Map<Integer, ServiceDuration> byMinutes = new LinkedHashMap<>();
        for (ServiceDuration ex : existing) {
            byMinutes.put(ex.getMinutes(), ex);
        }
        Set<Integer> keepMinutes = seenMinutes;
        for (ServiceDuration ex : existing) {
            if (!keepMinutes.contains(ex.getMinutes())) {
                durationRepository.delete(ex);
            }
        }
        durationRepository.flush();

        boolean autoAssignDefault = defaultCount == 0;
        List<ServiceDuration> savedList = new ArrayList<>();
        int idx = 0;
        for (DurationOptionPayload p : payloads) {
            boolean isActive = p.getActive() != null ? p.getActive() : (p.getIsActive() == null || p.getIsActive());
            boolean isDef = Boolean.TRUE.equals(p.getIsDefault()) || (autoAssignDefault && isActive && savedList.stream().noneMatch(s -> Boolean.TRUE.equals(s.getIsDefault())));
            if (autoAssignDefault && isActive && service.getDefaultDurationMinutes() != null && p.getMinutes().equals(service.getDefaultDurationMinutes())) {
                // Prefer matching service.defaultDurationMinutes
                for (ServiceDuration prev : savedList) prev.setIsDefault(false);
                isDef = true;
            }
            ServiceDuration entity = byMinutes.getOrDefault(p.getMinutes(), ServiceDuration.builder().service(service).build());
            entity.setService(service);
            entity.setMinutes(p.getMinutes());
            entity.setLabel(p.getLabel() != null && !p.getLabel().isBlank()
                    ? p.getLabel().trim()
                    : ServiceDefaultResolutionService.formatReadableDurationLabel(p.getMinutes()));
            entity.setPrice(p.getPrice().setScale(2, RoundingMode.HALF_UP));
            entity.setOriginalPrice(p.getOriginalPrice() != null ? p.getOriginalPrice().setScale(2, RoundingMode.HALF_UP) : null);
            entity.setWorkerPayout(resolveOptionPayout(service, p.getPrice(), p.getWorkerPayout()));
            entity.setIsDefault(isDef);
            entity.setIsPopular(Boolean.TRUE.equals(p.getIsPopular()));
            entity.setIsActive(isActive);
            entity.setDisplayOrder(p.getDisplayOrder() != null ? p.getDisplayOrder() : idx);
            entity.setPricingMode(p.getPricingMode() != null && !p.getPricingMode().isBlank() ? p.getPricingMode().trim().toUpperCase() : "MANUAL");
            savedList.add(durationRepository.save(entity));
            idx++;
        }

        ensureSingleActiveDefault(service);
        return getDurationsForAdmin(serviceId);
    }

    public List<DurationOptionPayload> generateAutoDurationPayloads(
            ServiceEntity service,
            Integer minOverride,
            Integer maxOverride,
            Integer intervalOverride,
            Integer defaultOverride) {
        int minDur = (minOverride != null && minOverride > 0) ? minOverride : (service.getMinDurationMinutes() != null ? service.getMinDurationMinutes() : 60);
        int maxDur = (maxOverride != null && maxOverride >= minDur) ? maxOverride : Math.max(minDur, service.getMaxDurationMinutes() != null ? service.getMaxDurationMinutes() : minDur);
        int step = (intervalOverride != null && intervalOverride >= 1) ? intervalOverride : (service.getDurationIntervalMinutes() != null && service.getDurationIntervalMinutes() >= 1 ? service.getDurationIntervalMinutes() : 30);
        int defDur = (defaultOverride != null && defaultOverride > 0) ? defaultOverride : (service.getDefaultDurationMinutes() != null ? service.getDefaultDurationMinutes() : minDur);

        long optionCount = ((long) maxDur - minDur) / step + 1;
        if (optionCount > 1000) {
            throw new BadRequestException("Auto-generation exceeds 1000 options. Use manual durations or a larger interval.");
        }
        List<DurationOptionPayload> generated = new ArrayList<>();
        int order = 0;
        for (long value = minDur; value <= maxDur; value += step) {
            int m = (int) value;
            BigDecimal calcPrice = resolutionService != null
                    ? resolutionService.calculatePriceForMinutes(service, m)
                    : (service.getBasePrice() != null ? service.getBasePrice() : BigDecimal.ZERO);
            BigDecimal calcPayout = resolveOptionPayout(service, calcPrice, null);
            generated.add(DurationOptionPayload.builder()
                    .minutes(m)
                    .label(ServiceDefaultResolutionService.formatReadableDurationLabel(m))
                    .price(calcPrice)
                    .workerPayout(calcPayout)
                    .isDefault(m == defDur)
                    .isPopular(m == defDur)
                    .active(true)
                    .displayOrder(order++)
                    .pricingMode("AUTO")
                    .build());
        }
        if (generated.stream().noneMatch(o -> Boolean.TRUE.equals(o.getIsDefault())) && !generated.isEmpty()) {
            generated.get(0).setIsDefault(true);
            generated.get(0).setIsPopular(true);
        }
        return generated;
    }

    private void includeDurationInBounds(ServiceEntity service, int minutes) {
        int min = service.getMinDurationMinutes() != null && service.getMinDurationMinutes() > 0
                ? service.getMinDurationMinutes() : minutes;
        int max = service.getMaxDurationMinutes() != null
                ? Math.max(min, service.getMaxDurationMinutes()) : min;
        service.setMinDurationMinutes(Math.min(min, minutes));
        service.setMaxDurationMinutes(Math.max(max, minutes));
    }

    private void validateDurationOptionInputs(
            ServiceEntity service,
            Integer minutes,
            BigDecimal price,
            BigDecimal originalPrice,
            BigDecimal workerPayout,
            UUID excludeDurationId) {
        if (minutes == null || minutes < 1) {
            throw new BadRequestException("Duration minutes must be a positive integer.");
        }
        if (price == null || price.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BadRequestException("Duration price must be greater than zero.");
        }
        if (originalPrice != null && originalPrice.compareTo(price) < 0) {
            throw new BadRequestException("Original price/MRP cannot be less than option price.");
        }
        if (workerPayout != null && workerPayout.compareTo(price) > 0) {
            throw new BadRequestException("Worker payout cannot exceed duration option price.");
        }
        durationRepository.findByService_ServiceIdAndMinutes(service.getServiceId(), minutes)
                .ifPresent(dup -> {
                    if (excludeDurationId == null || !dup.getDurationId().equals(excludeDurationId)) {
                        throw new BadRequestException("Duplicate duration option: " + minutes + " minutes already exists.");
                    }
                });
    }

    private BigDecimal resolveOptionPayout(ServiceEntity service, BigDecimal optionPrice, BigDecimal explicitPayout) {
        BigDecimal safePrice = optionPrice != null ? optionPrice.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        if (explicitPayout != null && explicitPayout.compareTo(BigDecimal.ZERO) >= 0) {
            return explicitPayout.min(safePrice).setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal svcBase = service.getBasePrice() != null ? service.getBasePrice() : BigDecimal.ZERO;
        BigDecimal svcPayout = service.getWorkerPayout();
        if (svcBase.compareTo(BigDecimal.ZERO) > 0 && svcPayout != null && svcPayout.compareTo(BigDecimal.ZERO) >= 0) {
            return safePrice.multiply(svcPayout).divide(svcBase, 2, RoundingMode.HALF_UP).min(safePrice);
        }
        return safePrice.multiply(new BigDecimal("0.80")).setScale(2, RoundingMode.HALF_UP);
    }

    private void ensureSingleActiveDefault(ServiceEntity service) {
        if (service == null || service.getServiceId() == null) return;
        List<ServiceDuration> active = durationRepository.findByService_ServiceIdAndIsActiveTrueOrderByDisplayOrderAscMinutesAsc(service.getServiceId());
        if (active.isEmpty()) return;
        List<ServiceDuration> defaults = active.stream().filter(d -> Boolean.TRUE.equals(d.getIsDefault())).toList();
        if (defaults.isEmpty()) {
            ServiceDuration chosen = active.get(0);
            chosen.setIsDefault(true);
            durationRepository.save(chosen);
            service.setDefaultDurationMinutes(chosen.getMinutes());
        } else if (defaults.size() > 1) {
            for (int i = 1; i < defaults.size(); i++) {
                defaults.get(i).setIsDefault(false);
                durationRepository.save(defaults.get(i));
            }
            service.setDefaultDurationMinutes(defaults.get(0).getMinutes());
        } else {
            service.setDefaultDurationMinutes(defaults.get(0).getMinutes());
        }
        service.setEstimatedMinutes(service.getDefaultDurationMinutes());
    }

    private DurationDto toDurationDto(ServiceDuration d) {
        return DurationDto.builder()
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
                .build();
    }

    // --- Packages ---

    public PackageDto addPackage(UUID serviceId, CreatePackageRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));

        String inclusionsJson = "[]";
        if (req.getInclusions() != null && !req.getInclusions().isEmpty()) {
            try {
                inclusionsJson = objectMapper.writeValueAsString(req.getInclusions());
            } catch (JsonProcessingException e) {
                log.error("Failed to serialize inclusions JSON", e);
            }
        }

        ServicePackage p = ServicePackage.builder()
                .service(service)
                .name(req.getName())
                .description(req.getDescription())
                .price(req.getPrice())
                .originalPrice(req.getOriginalPrice())
                .durationMins(req.getDurationMins() != null ? req.getDurationMins() : 60)
                .inclusions(inclusionsJson)
                .isActive(req.getIsActive() != null ? req.getIsActive() : true)
                .displayOrder(req.getDisplayOrder() != null ? req.getDisplayOrder() : 0)
                .build();
        p = packageRepository.save(p);
        bumpPricingAndSync(service, "SERVICE_PRICING_UPDATED");

        return PackageDto.builder()
                .packageId(p.getPackageId())
                .name(p.getName())
                .description(p.getDescription())
                .price(p.getPrice())
                .originalPrice(p.getOriginalPrice())
                .durationMins(p.getDurationMins())
                .inclusions(req.getInclusions() != null ? req.getInclusions() : Collections.emptyList())
                .active(p.getIsActive())
                .displayOrder(p.getDisplayOrder())
                .build();
    }

    public void deletePackage(UUID packageId) {
        ServicePackage p = packageRepository.findById(packageId)
                .orElseThrow(() -> new ResourceNotFoundException("Package not found: " + packageId));
        ServiceEntity svc = p.getService();
        packageRepository.deleteById(packageId);
        bumpPricingAndSync(svc, "SERVICE_PRICING_UPDATED");
    }

    // --- Features ---

    public FeatureDto addFeature(UUID serviceId, CreateFeatureRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));

        ServiceFeature f = ServiceFeature.builder()
                .service(service)
                .title(req.getTitle())
                .description(req.getDescription())
                .iconUrl(req.getIconUrl())
                .isIncluded(req.getIsIncluded() != null ? req.getIsIncluded() : true)
                .displayOrder(req.getDisplayOrder() != null ? req.getDisplayOrder() : 0)
                .build();
        f = featureRepository.save(f);
        syncOutbox(service, "SERVICE_UPDATED");

        return FeatureDto.builder()
                .featureId(f.getFeatureId())
                .title(f.getTitle())
                .description(f.getDescription())
                .iconUrl(f.getIconUrl())
                .isIncluded(f.getIsIncluded())
                .displayOrder(f.getDisplayOrder())
                .build();
    }

    public void deleteFeature(UUID featureId) {
        ServiceFeature f = featureRepository.findById(featureId)
                .orElseThrow(() -> new ResourceNotFoundException("Feature not found: " + featureId));
        ServiceEntity svc = f.getService();
        featureRepository.deleteById(featureId);
        syncOutbox(svc, "SERVICE_UPDATED");
    }

    // --- How It Works ---

    public HowItWorksDto addHowItWorks(UUID serviceId, CreateHowItWorksRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));

        ServiceHowItWorks h = ServiceHowItWorks.builder()
                .service(service)
                .stepNumber(req.getStepNumber())
                .title(req.getTitle())
                .description(req.getDescription())
                .iconUrl(req.getIconUrl())
                .build();
        h = howItWorksRepository.save(h);
        syncOutbox(service, "SERVICE_UPDATED");

        return HowItWorksDto.builder()
                .stepId(h.getStepId())
                .stepNumber(h.getStepNumber())
                .title(h.getTitle())
                .description(h.getDescription())
                .iconUrl(h.getIconUrl())
                .build();
    }

    public void deleteHowItWorks(UUID stepId) {
        ServiceHowItWorks h = howItWorksRepository.findById(stepId)
                .orElseThrow(() -> new ResourceNotFoundException("HowItWorks step not found: " + stepId));
        ServiceEntity svc = h.getService();
        howItWorksRepository.deleteById(stepId);
        syncOutbox(svc, "SERVICE_UPDATED");
    }

    // --- Instructions ---

    public InstructionDto addInstruction(UUID serviceId, CreateInstructionRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));

        ServiceInstruction i = ServiceInstruction.builder()
                .service(service)
                .title(req.getTitle())
                .description(req.getDescription())
                .displayOrder(req.getDisplayOrder() != null ? req.getDisplayOrder() : 0)
                .build();
        i = instructionRepository.save(i);
        syncOutbox(service, "SERVICE_UPDATED");

        return InstructionDto.builder()
                .instructionId(i.getInstructionId())
                .title(i.getTitle())
                .description(i.getDescription())
                .displayOrder(i.getDisplayOrder())
                .build();
    }

    public void deleteInstruction(UUID instructionId) {
        ServiceInstruction i = instructionRepository.findById(instructionId)
                .orElseThrow(() -> new ResourceNotFoundException("Instruction not found: " + instructionId));
        ServiceEntity svc = i.getService();
        instructionRepository.deleteById(instructionId);
        syncOutbox(svc, "SERVICE_UPDATED");
    }

    // --- Images ---

    public ImageDto addImage(UUID serviceId, CreateImageRequest req) {
        ServiceEntity service = serviceRepository.findById(serviceId)
                .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));

        ServiceImage img = ServiceImage.builder()
                .service(service)
                .imageUrl(req.getImageUrl())
                .caption(req.getCaption())
                .isBanner(req.getIsBanner() != null ? req.getIsBanner() : false)
                .displayOrder(req.getDisplayOrder() != null ? req.getDisplayOrder() : 0)
                .build();
        img = imageRepository.save(img);
        syncOutbox(service, "SERVICE_UPDATED");

        return ImageDto.builder()
                .imageId(img.getImageId())
                .imageUrl(img.getImageUrl())
                .caption(img.getCaption())
                .isBanner(img.getIsBanner())
                .displayOrder(img.getDisplayOrder())
                .build();
    }

    public void deleteImage(UUID imageId) {
        ServiceImage img = imageRepository.findById(imageId)
                .orElseThrow(() -> new ResourceNotFoundException("Image not found: " + imageId));
        ServiceEntity svc = img.getService();
        imageRepository.deleteById(imageId);
        syncOutbox(svc, "SERVICE_UPDATED");
    }

    private void bumpPricingAndSync(ServiceEntity service, String eventType) {
        if (service == null) return;
        service.setPricingVersion((service.getPricingVersion() != null ? service.getPricingVersion() : 1) + 1);
        ServiceEntity saved = serviceRepository.save(service);
        if (resolutionService != null) {
            resolutionService.ensureAndSyncDefaultSubService(saved);
        }
        syncOutbox(saved, eventType);
    }

    private void syncOutbox(ServiceEntity service, String eventType) {
        if (serviceCatalogSyncService != null && service != null && service.getServiceId() != null) {
            serviceCatalogSyncService.recordServiceEvent(service, eventType);
        }
    }
}

