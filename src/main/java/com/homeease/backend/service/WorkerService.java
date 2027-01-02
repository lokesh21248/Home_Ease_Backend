package com.homeease.backend.service;

import com.homeease.backend.dto.WorkerDto.*;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.exception.UserNotFoundException;
import com.homeease.backend.exception.WorkerNotEligibleException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.TransactionState;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus;
import com.homeease.backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

@Service
public class WorkerService {

    private static final Logger logger = LoggerFactory.getLogger(WorkerService.class);

    private final WorkerRepository workerRepository;
    private final UserRepository userRepository;
    private final SubServiceRepository subServiceRepository;
    private final WorkerServiceLinkRepository workerServiceLinkRepository;
    private final PaymentRepository paymentRepository;
    private final ReviewRepository reviewRepository;
    private final RedisTemplate<String, String> redisTemplate;
    private final WorkerPresenceService presenceService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceRepository serviceRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceDefaultResolutionService resolutionService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkerServiceEligibilityRepository eligibilityRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BookingRepository bookingRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LedgerAccountRepository ledgerAccountRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkerPayoutBatchRepository payoutBatchRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private FraudDetectionService fraudDetectionService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ServiceAreaService serviceAreaService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkerAvailabilityService workerAvailabilityService;

    public void setServiceAreaService(ServiceAreaService serviceAreaService) {
        this.serviceAreaService = serviceAreaService;
    }

    public void setWorkerAvailabilityService(WorkerAvailabilityService workerAvailabilityService) {
        this.workerAvailabilityService = workerAvailabilityService;
    }

    public void setFraudDetectionService(FraudDetectionService fraudDetectionService) {
        this.fraudDetectionService = fraudDetectionService;
    }

    private String validateAndNormalizeWorkingPincodes(String raw) {
        List<String> validated = PincodeUtils.validateWorkingPincodeList(raw);
        if (serviceAreaService != null) {
            for (String pin : validated) {
                serviceAreaService.assertServiceable(pin);
            }
        }
        return PincodeUtils.formatWorkingPincodes(validated);
    }

    private void invalidateSlotAndCalendarCaches() {
        if (workerAvailabilityService != null) {
            workerAvailabilityService.invalidateCalendarCache();
        }
    }

    @Value("${homeease.worker.auto-verify:false}")
    private boolean autoVerifyWorker;

    @Value("${homeease.worker.require-service-approval:false}")
    private boolean requireServiceApproval;

    /** How recent a stored location must be to count as "valid GPS" when no fresh fix accompanies the request. */
    @Value("${homeease.worker.eligibility.location-max-age-seconds:120}")
    private long locationMaxAgeSeconds = 120;

    /** Maximum GPS age accepted by instant-booking dispatch before classifying coordinates as LOCATION_STALE. */
    @Value("${homeease.dispatch.location-max-age-minutes:30}")
    private long dispatchLocationMaxAgeMinutes = 30L;

    public WorkerService(WorkerRepository workerRepository,
                         UserRepository userRepository,
                         SubServiceRepository subServiceRepository,
                         WorkerServiceLinkRepository workerServiceLinkRepository,
                         PaymentRepository paymentRepository,
                         ReviewRepository reviewRepository,
                         RedisTemplate<String, String> redisTemplate,
                         WorkerPresenceService presenceService) {
        this.workerRepository = workerRepository;
        this.userRepository = userRepository;
        this.subServiceRepository = subServiceRepository;
        this.workerServiceLinkRepository = workerServiceLinkRepository;
        this.paymentRepository = paymentRepository;
        this.reviewRepository = reviewRepository;
        this.redisTemplate = redisTemplate;
        this.presenceService = presenceService;
    }

    @Transactional
    public KycSubmissionResponse registerKyc(UUID userId, KycRegisterRequest request) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new UserNotFoundException("USER_NOT_FOUND: User not found for ID: " + userId));

        if (user.getRole() != UserRole.WORKER) {
            user.setRole(UserRole.WORKER);
            userRepository.save(user);
        }
        if (request.getFullName() != null && !request.getFullName().isBlank()) {
            user.setFullName(request.getFullName().trim());
            userRepository.save(user);
        }

        Worker worker = workerRepository.findByUser_UserId(userId)
                .orElseGet(() -> Worker.builder()
                        .user(user)
                        .isVerified(autoVerifyWorker)
                        .isOnline(false)
                        .kycStatus("PENDING")
                        .build());

        if (request.getAddress() != null && !request.getAddress().isBlank()) {
            worker.setAddress(request.getAddress());
        }
        if (request.getPanNumber() != null && !request.getPanNumber().isBlank()) {
            worker.setPanNumber(request.getPanNumber());
        }
        if (request.getPanDocUrl() != null && !request.getPanDocUrl().isBlank()) {
            worker.setPanDocUrl(request.getPanDocUrl());
        }
        if (request.getAadhaarDocUrl() != null && !request.getAadhaarDocUrl().isBlank()) {
            worker.setAadhaarDocUrl(request.getAadhaarDocUrl());
        }
        if (request.getBankAccountNo() != null && !request.getBankAccountNo().isBlank()) {
            worker.setBankAccountNo(request.getBankAccountNo());
        }
        if (request.getBankIfsc() != null && !request.getBankIfsc().isBlank()) {
            worker.setBankIfsc(request.getBankIfsc());
        }

        if (request.getAadhaarNumber() != null && !request.getAadhaarNumber().isBlank()) {
            worker.setAadhaarNumber(request.getAadhaarNumber());
        }
        if (request.getAvatarUrl() != null && !request.getAvatarUrl().isBlank()) {
            worker.setAvatarUrl(request.getAvatarUrl());
        }
        if (request.getGender() != null && !request.getGender().isBlank()) {
            worker.setGender(ServiceQualificationPolicy.normalizeGender(request.getGender()));
        }
        if (request.getDob() != null) {
            worker.setDob(ServiceQualificationPolicy.validateAdultDob(request.getDob()));
        }
        if (request.getExperienceYears() != null) {
            worker.setExperienceYears(ServiceQualificationPolicy.normalizeExperienceYears(request.getExperienceYears()));
        }

        boolean hasDocs = (worker.getPanDocUrl() != null && !worker.getPanDocUrl().isBlank()) ||
                          (worker.getAadhaarDocUrl() != null && !worker.getAadhaarDocUrl().isBlank());
        if (hasDocs) {
            worker.setKycStatus(autoVerifyWorker ? "APPROVED" : "PENDING");
            worker.setIsVerified(autoVerifyWorker);
        } else {
            worker.setKycStatus("NOT_UPLOADED");
            worker.setIsVerified(false);
        }

        worker = workerRepository.save(worker);

        // Link canonical services (preferred) or legacy sub-services
        List<String> combinedIds = new ArrayList<>();
        if (request.getServiceIds() != null) {
            combinedIds.addAll(request.getServiceIds());
        }
        if (request.getSubServiceIds() != null) {
            combinedIds.addAll(request.getSubServiceIds());
        }
        if (!combinedIds.isEmpty()) {
            linkWorkerServicesInternal(worker, combinedIds);
        }

        return KycSubmissionResponse.builder()
                .workerId(worker.getWorkerId())
                .isVerified(worker.getIsVerified())
                .kycStatus(worker.getKycStatus())
                .build();
    }

    @Transactional(readOnly = true)
    public WorkerProfileResponse getWorkerProfile(UUID userId) {
        Optional<Worker> workerOpt = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId));

        if (workerOpt.isPresent()) {
            return mapToProfileResponse(workerOpt.get());
        }

        // Check if User exists but has not completed KYC yet
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new UserNotFoundException("USER_NOT_FOUND: User profile not found for ID: " + userId));

        // Return empty/initial profile for new worker
        return WorkerProfileResponse.builder()
                .workerId(null)
                .userId(user.getUserId())
                .fullName(user.getFullName())
                .phoneNumber(user.getPhoneNumber())
                .email(user.getEmail())
                .isOnline(false)
                .isVerified(false)
                .kycStatus("NOT_UPLOADED")
                .rating(5.0)
                .jobsCompleted(0)
                .subServiceIds(List.of())
                .build();
    }

    private String resolvePresenceZone(Worker worker) {
        if (worker == null || worker.getWorkingPincodes() == null || worker.getWorkingPincodes().isBlank()) {
            return null;
        }
        for (String token : worker.getWorkingPincodes().split("[,;|\\s]+")) {
            String digits = token.replaceAll("\\D", "");
            if (digits.length() == 6) {
                return digits;
            }
        }
        return null;
    }

    @Transactional
    public WorkerProfileResponse toggleOnlineStatus(UUID userId, Boolean isOnline) {
        return toggleOnlineStatus(userId, isOnline, null, null);
    }

    @Transactional
    public WorkerProfileResponse toggleOnlineStatus(UUID userId, Boolean isOnline, Double lat, Double lng) {
        Worker worker = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId))
                .orElseThrow(() -> new ResourceNotFoundException("Worker profile not found. Please complete KYC registration."));

        if (!Boolean.TRUE.equals(worker.getIsVerified()) && autoVerifyWorker) {
            worker.setIsVerified(true);
        }

        // Going ONLINE is the backend's decision, never the app's: refuse with the exact list of what is missing
        // (verification, services, working PIN codes, a usable location, a pause on the account). The partner stays
        // offline. Going offline is always allowed.
        if (Boolean.TRUE.equals(isOnline)) {
            WorkerEligibility eligibility = evaluateEligibility(worker, WorkerPresenceService.isUsableCoordinate(lat, lng));
            if (!eligibility.eligible()) {
                throw new WorkerNotEligibleException(eligibility);
            }
        }

        worker.setIsOnline(isOnline);
        // A worker is only (re)discoverable from a FRESH fix supplied with this request. Previously, going
        // online without coordinates re-stamped the stored (possibly days-old) position as "just updated".
        final boolean freshFix = WorkerPresenceService.isUsableCoordinate(lat, lng);
        if (freshFix) {
            worker.setCurrentLat(lat);
            worker.setCurrentLng(lng);
            worker.setLastLocationUpdatedAt(Instant.now());
        } else if (!presenceService.isEnforced()
                && Boolean.TRUE.equals(isOnline) && worker.getCurrentLat() != null) {
            worker.setLastLocationUpdatedAt(Instant.now()); // legacy behaviour, only with WORKER_PRESENCE_ENFORCE=false
        }
        worker = workerRepository.save(worker);

        if (!Boolean.TRUE.equals(isOnline) && worker.getWorkerId() != null) {
            // Going OFFLINE: leave every GEO set and drop the heartbeat (explicit, immediate)
            try {
                presenceService.markOffline(worker.getWorkerId());
                logger.info("[WorkerService] Worker {} removed from GEO sets and heartbeat cleared (OFFLINE)", worker.getWorkerId());
            } catch (Exception e) {
                logger.warn("[WorkerService] Redis offline cleanup failed for worker {} ({}); dispatch is still blocked by is_online=false and heartbeat TTL",
                        worker.getWorkerId(), e.getClass().getSimpleName());
            }
        } else if (Boolean.TRUE.equals(isOnline) && worker.getWorkerId() != null && Boolean.TRUE.equals(worker.getIsVerified())) {
            boolean legacyStoredFix = !presenceService.isEnforced()
                    && WorkerPresenceService.isUsableCoordinate(worker.getCurrentLat(), worker.getCurrentLng());
            if (freshFix || legacyStoredFix) {
                if (freshFix && fraudDetectionService != null) {
                    fraudDetectionService.seedConfirmedLocation(
                            worker.getWorkerId(), worker.getCurrentLat(), worker.getCurrentLng(), System.currentTimeMillis());
                }
                try {
                    presenceService.registerPresence(worker.getWorkerId(),
                            worker.getCurrentLat(), worker.getCurrentLng(), resolvePresenceZone(worker), "ALIVE");
                    logger.info("[WorkerService] Worker {} registered as present (ONLINE)", worker.getWorkerId());
                } catch (Exception e) {
                    logger.warn("[WorkerService] Failed to register presence for worker {} on ONLINE toggle: {}",
                            worker.getWorkerId(), e.getClass().getSimpleName());
                    if (presenceService.isEnforced()) {
                        throw new com.homeease.backend.exception.TrackingApiException(
                                com.homeease.backend.exception.TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE,
                                "Unable to sync your live availability with dispatch right now. Please try going online again.");
                    }
                }
            } else {
                logger.warn("[WorkerService] Worker {} is ONLINE but sent no fresh GPS fix. It becomes discoverable on its first valid location ping.",
                        worker.getWorkerId());
            }
        }

        return mapToProfileResponse(worker);
    }

    /** Can this partner receive bookings right now? The one place that decides. */
    public WorkerEligibility evaluateEligibility(Worker worker, boolean freshFixSupplied) {
        boolean hasServices = false;
        if (worker != null && worker.getWorkerId() != null) {
            try {
                hasServices = hasAtLeastOneQualifiedService(worker);
            } catch (Exception e) {
                logger.warn("Could not load services for eligibility of worker {}: {}", worker.getWorkerId(), e.getMessage());
            }
        }
        return evaluateEligibility(worker, hasServices, freshFixSupplied);
    }

    private boolean hasAtLeastOneQualifiedService(Worker worker) {
        if (worker == null || worker.getWorkerId() == null) {
            return false;
        }
        if (eligibilityRepository != null) {
            List<WorkerServiceEligibility> approved = eligibilityRepository
                    .findByWorker_WorkerIdOrderByUpdatedAtDesc(worker.getWorkerId())
                    .stream()
                    .filter(e -> e.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED)
                    .toList();
            if (!approved.isEmpty()) {
                return true;
            }
        }
        List<WorkerServiceLink> links = workerServiceLinkRepository.findById_WorkerId(worker.getWorkerId());
        for (WorkerServiceLink link : links) {
            SubService ss = link != null ? link.getSubService() : null;
            ServiceEntity svc = ss != null ? ss.getService() : null;
            if (svc == null || svc.getServiceId() == null) {
                if (link != null) {
                    return true;
                }
                continue;
            }
            if (isWorkerCurrentlyQualifiedForService(worker.getWorkerId(), svc)) {
                return true;
            }
        }
        return false;
    }

    private boolean isWorkerCurrentlyQualifiedForService(UUID workerId, ServiceEntity svc) {
        if (svc == null || svc.getServiceId() == null) {
            return true;
        }
        boolean restricted = ServiceQualificationPolicy.requiresExplicitApproval(svc, requireServiceApproval);
        if (eligibilityRepository == null || workerId == null) {
            return !restricted;
        }
        return eligibilityRepository.findByWorker_WorkerIdAndService_ServiceId(workerId, svc.getServiceId())
                .map(wse -> wse.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED)
                .orElse(!restricted);
    }

    WorkerEligibility evaluateEligibility(Worker worker, boolean hasServices, boolean freshFixSupplied) {
        Instant now = Instant.now();
        boolean hasUsableStoredLocation = worker != null
                && WorkerPresenceService.isUsableCoordinate(worker.getCurrentLat(), worker.getCurrentLng());
        boolean storedLocationFresh = hasUsableStoredLocation
                && worker.getLastLocationUpdatedAt() != null
                && worker.getLastLocationUpdatedAt().isAfter(now.minusSeconds(locationMaxAgeSeconds));
        // WORKER_PRESENCE_ENFORCE=false is the legacy mode in which a stored position is enough.
        boolean legacyStoredLocationAccepted = !presenceService.isEnforced() && hasUsableStoredLocation;
        return WorkerEligibility.evaluate(worker, hasServices,
                freshFixSupplied || storedLocationFresh || legacyStoredLocationAccepted, now);
    }

    /**
     * Read-only status for the partner app: whether the backend considers this partner able to receive bookings,
     * what is missing, and whether a live presence heartbeat exists in Redis (with its remaining time).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getEligibilityStatus(UUID userId) {
        Worker worker = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId))
                .orElse(null);

        Map<String, Object> out = new LinkedHashMap<>();
        if (worker == null) {
            WorkerEligibility none = WorkerEligibility.evaluate(null, false, false, Instant.now());
            out.put("state", "INELIGIBLE");
            out.put("online", false);
            out.put("eligible", false);
            out.put("readyForBookings", false);
            out.put("missingRequirements", none.missing());
            out.put("presence", Map.of("checked", false));
            return out;
        }

        WorkerEligibility eligibility = evaluateEligibility(worker, false);
        boolean online = Boolean.TRUE.equals(worker.getIsOnline());

        Map<String, Object> presence = new LinkedHashMap<>();
        boolean heartbeatAlive = false;
        boolean presenceChecked = false;
        try {
            heartbeatAlive = presenceService.isAlive(worker.getWorkerId());
            presenceChecked = true;
            presence.put("checked", true);
            presence.put("alive", heartbeatAlive);
            Long ttl = presenceService.heartbeatRemainingSeconds(worker.getWorkerId());
            if (ttl != null) presence.put("ttlSeconds", ttl);
            if (online && !heartbeatAlive) {
                presence.put("reasonCode", "REDIS_PRESENCE_MISSING");
            }
        } catch (Exception redisUnavailable) {
            presence.put("checked", false);
            presence.put("reasonCode", "REDIS_PRESENCE_UNAVAILABLE");
            logger.warn("Presence check unavailable for worker {}: {}", worker.getWorkerId(), redisUnavailable.getClass().getSimpleName());
        }

        // OFFLINE: not receiving. INELIGIBLE: wants to work but something is missing. ONLINE_NOT_READY: eligible and
        // online but no live heartbeat or dispatch-fresh GPS fix yet. ONLINE_READY: dispatchable now.
        Instant now = Instant.now();
        boolean hasUsableLoc = WorkerPresenceService.isUsableCoordinate(worker.getCurrentLat(), worker.getCurrentLng());
        boolean dispatchLocationFresh = hasUsableLoc
                && (worker.getLastLocationUpdatedAt() == null
                    || worker.getLastLocationUpdatedAt().isAfter(now.minusSeconds(Math.max(60L, dispatchLocationMaxAgeMinutes * 60L))));
        if (online && !heartbeatAlive && !dispatchLocationFresh) {
            presence.put("reasonCode", "LOCATION_STALE");
        }

        String state;
        if (!online) {
            state = eligibility.eligible() ? "OFFLINE" : "INELIGIBLE";
        } else if (!eligibility.eligible()) {
            state = "INELIGIBLE";
        } else if (presenceService.isEnforced()) {
            state = (presenceChecked && heartbeatAlive) ? "ONLINE_READY" : "ONLINE_NOT_READY";
        } else {
            state = ((presenceChecked && heartbeatAlive) || dispatchLocationFresh) ? "ONLINE_READY" : "ONLINE_NOT_READY";
        }
        out.put("state", state);
        out.put("online", online);
        out.put("eligible", eligibility.eligible());
        out.put("readyForBookings", "ONLINE_READY".equals(state));
        out.put("missingRequirements", eligibility.missing());
        out.put("presence", presence);
        return out;
    }

    /**
     * Returns the {@link Worker} profile for {@code userId}, creating an initial unverified
     * worker record if {@code userId} belongs to an existing {@link User} that has not
     * completed KYC yet. Throws {@link UserNotFoundException} when no {@link User} exists.
     */
    @Transactional
    public Worker ensureWorkerProfileExists(UUID userId) {
        Optional<Worker> existing = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId));
        if (existing.isPresent()) {
            return existing.get();
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new UserNotFoundException("USER_NOT_FOUND: User profile not found for ID: " + userId));

        if (user.getRole() == null || user.getRole() == UserRole.CUSTOMER) {
            user.setRole(UserRole.WORKER);
            userRepository.save(user);
        }

        Worker initialized = Worker.builder()
                .user(user)
                .isVerified(false)
                .isOnline(false)
                .kycStatus("NOT_UPLOADED")
                .build();
        Worker saved = workerRepository.save(initialized);
        logger.info("[WorkerService] Initialized Worker profile {} for existing user {}", saved.getWorkerId(), user.getUserId());
        return saved;
    }

    @Transactional
    public WorkerProfileResponse updateWorkerProfile(UUID userId, UpdateWorkerProfileRequest request) {
        Worker worker = ensureWorkerProfileExists(userId);
        User user = worker.getUser();
        if (request != null) {
            if (user != null) {
                boolean userDirty = false;
                if (request.getFullName() != null && !request.getFullName().isBlank()) {
                    user.setFullName(request.getFullName().trim());
                    userDirty = true;
                }
                if (request.getEmail() != null && !request.getEmail().isBlank()) {
                    user.setEmail(request.getEmail().trim());
                    userDirty = true;
                }
                if (userDirty) {
                    userRepository.save(user);
                }
            }
            if (request.getAddress() != null && !request.getAddress().isBlank()) {
                worker.setAddress(request.getAddress().trim());
            }
            if (request.getAvatarUrl() != null && !request.getAvatarUrl().isBlank()) {
                worker.setAvatarUrl(request.getAvatarUrl().trim());
            }
            if (request.getGender() != null && !request.getGender().isBlank()) {
                worker.setGender(ServiceQualificationPolicy.normalizeGender(request.getGender()));
            }
            if (request.getDob() != null) {
                worker.setDob(ServiceQualificationPolicy.validateAdultDob(request.getDob()));
            }
            if (request.getExperienceYears() != null) {
                worker.setExperienceYears(ServiceQualificationPolicy.normalizeExperienceYears(request.getExperienceYears()));
            }
            if (request.getPanNumber() != null && !request.getPanNumber().isBlank()) {
                worker.setPanNumber(request.getPanNumber().trim().toUpperCase());
            }
            if (request.getPanDocUrl() != null && !request.getPanDocUrl().isBlank()) {
                worker.setPanDocUrl(request.getPanDocUrl().trim());
            }
            if (request.getAadhaarDocUrl() != null && !request.getAadhaarDocUrl().isBlank()) {
                worker.setAadhaarDocUrl(request.getAadhaarDocUrl().trim());
            }
            if (request.getWorkingPincodes() != null) {
                worker.setWorkingPincodes(validateAndNormalizeWorkingPincodes(request.getWorkingPincodes()));
            }
            worker = workerRepository.save(worker);
            if (request.getWorkingPincodes() != null) {
                invalidateSlotAndCalendarCaches();
            }
        }
        return mapToProfileResponse(worker);
    }

    @Transactional
    public WorkerProfileResponse updateBankDetails(UUID userId, UpdateBankDetailsRequest request) {
        Worker worker = ensureWorkerProfileExists(userId);
        if (request != null) {
            String acct = request.getBankAccountNo() != null && !request.getBankAccountNo().isBlank()
                    ? request.getBankAccountNo().trim()
                    : (request.getAccountNumber() != null ? request.getAccountNumber().trim() : null);
            String ifsc = request.getBankIfsc() != null && !request.getBankIfsc().isBlank()
                    ? request.getBankIfsc().trim().toUpperCase()
                    : (request.getIfscCode() != null ? request.getIfscCode().trim().toUpperCase() : null);
            if (acct != null && !acct.isEmpty()) {
                worker.setBankAccountNo(acct);
            }
            if (ifsc != null && !ifsc.isEmpty()) {
                worker.setBankIfsc(ifsc);
            }
            worker = workerRepository.save(worker);
        }
        return mapToProfileResponse(worker);
    }

    @Transactional
    public WorkerProfileResponse updateWorkerServices(UUID userId, List<String> serviceOrSubServiceIds) {
        return updateWorkerServices(userId, serviceOrSubServiceIds, null);
    }

    @Transactional
    public WorkerProfileResponse updateWorkerServices(UUID userId, List<String> serviceOrSubServiceIds, String workingPincodes) {
        Worker worker = ensureWorkerProfileExists(userId);

        if (workingPincodes != null) {
            worker.setWorkingPincodes(validateAndNormalizeWorkingPincodes(workingPincodes));
            workerRepository.save(worker);
        }

        if (serviceOrSubServiceIds != null && !serviceOrSubServiceIds.isEmpty()) {
            linkWorkerServicesInternal(worker, serviceOrSubServiceIds);
        }
        if (workingPincodes != null || (serviceOrSubServiceIds != null && !serviceOrSubServiceIds.isEmpty())) {
            invalidateSlotAndCalendarCaches();
        }
        return mapToProfileResponse(worker);
    }

    private void linkWorkerServicesInternal(Worker worker, List<String> serviceOrSubServiceIds) {
        Set<SubService> resolvedSubs = new LinkedHashSet<>();
        boolean blockedByApproval = false;

        for (String idStr : serviceOrSubServiceIds) {
            if (idStr == null || idStr.isBlank()) continue;
            UUID id;
            try {
                id = UUID.fromString(idStr.trim());
            } catch (IllegalArgumentException ex) {
                logger.warn("Could not parse service/sub-service UUID during skill link: {}", idStr);
                continue;
            }

            // 1. Direct SubService UUID (preserves legacy callers & existing unit test mocks)
            Optional<SubService> directSub = subServiceRepository.findById(id);
            if (directSub.isPresent()) {
                SubService ss = directSub.get();
                UUID parentSvcId = ss.getService() != null ? ss.getService().getServiceId() : null;
                if (isWorkerSelfLinkAllowed(worker, parentSvcId)) {
                    resolvedSubs.add(ss);
                } else {
                    blockedByApproval = true;
                }
                continue;
            }

            // 2. Canonical Service UUID -> resolve deterministic default internal sub-service
            if (!isWorkerSelfLinkAllowed(worker, id)) {
                blockedByApproval = true;
                continue;
            }
            ServiceEntity serviceEntity = serviceRepository != null ? serviceRepository.findById(id).orElse(null) : null;
            if (serviceEntity != null) {
                if (resolutionService != null) {
                    try {
                        resolvedSubs.add(resolutionService.resolveDefaultSubService(serviceEntity));
                        continue;
                    } catch (Exception ex) {
                        logger.warn("Default resolution fallback for service {}: {}", id, ex.getMessage());
                    }
                }
                if (serviceEntity.getDefaultSubServiceId() != null) {
                    Optional<SubService> defSub = subServiceRepository.findById(serviceEntity.getDefaultSubServiceId());
                    if (defSub.isPresent()) {
                        resolvedSubs.add(defSub.get());
                        continue;
                    }
                }
            }

            Optional<SubService> flagDefault = subServiceRepository.findByService_ServiceIdAndIsDefaultTrue(id);
            if (flagDefault.isPresent()) {
                resolvedSubs.add(flagDefault.get());
                continue;
            }
            List<SubService> orderedSubs = subServiceRepository.findByService_ServiceIdOrderByIsDefaultDescIsActiveDescCreatedAtAsc(id);
            if (!orderedSubs.isEmpty()) {
                resolvedSubs.add(orderedSubs.get(0));
                continue;
            }
            List<SubService> activeSubs = subServiceRepository.findByService_ServiceIdAndIsActiveTrue(id);
            if (!activeSubs.isEmpty()) {
                resolvedSubs.add(activeSubs.get(0));
            }
        }

        // Preserve existing approved worker skills when new pending/restricted requests are submitted,
        // and always retain admin-APPROVED WorkerServiceEligibility links.
        if (worker.getWorkerId() != null) {
            if (eligibilityRepository != null) {
                for (WorkerServiceEligibility wse : eligibilityRepository.findByWorker_WorkerIdOrderByUpdatedAtDesc(worker.getWorkerId())) {
                    if (wse.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED && wse.getService() != null) {
                        resolveDefaultSubForApprovedService(wse.getService()).ifPresent(resolvedSubs::add);
                    }
                }
            }
            if (blockedByApproval) {
                for (WorkerServiceLink existingLink : workerServiceLinkRepository.findById_WorkerId(worker.getWorkerId())) {
                    SubService existingSub = existingLink != null ? existingLink.getSubService() : null;
                    if (existingSub != null && isWorkerCurrentlyQualifiedForService(worker.getWorkerId(), existingSub.getService())) {
                        resolvedSubs.add(existingSub);
                    }
                }
            }
        }

        // Never wipe a worker's existing approved links when every submitted selection is PENDING/REJECTED.
        if (resolvedSubs.isEmpty() && blockedByApproval) {
            logger.info("Preserving existing approved links for worker {} because submitted services require approval or are rejected",
                    worker.getWorkerId());
            return;
        }

        workerServiceLinkRepository.deleteByWorkerId(worker.getWorkerId());

        Set<UUID> savedSubIds = new HashSet<>();
        for (SubService ss : resolvedSubs) {
            if (ss != null && ss.getSubServiceId() != null && savedSubIds.add(ss.getSubServiceId())) {
                WorkerServiceId linkId = WorkerServiceId.builder()
                        .workerId(worker.getWorkerId())
                        .subServiceId(ss.getSubServiceId())
                        .build();
                WorkerServiceLink link = WorkerServiceLink.builder()
                        .id(linkId)
                        .worker(worker)
                        .subService(ss)
                        .build();
                workerServiceLinkRepository.save(link);
            }
        }
    }

    private Optional<SubService> resolveDefaultSubForApprovedService(ServiceEntity serviceEntity) {
        if (serviceEntity == null || serviceEntity.getServiceId() == null) {
            return Optional.empty();
        }
        if (resolutionService != null) {
            try {
                return Optional.ofNullable(resolutionService.resolveDefaultSubService(serviceEntity));
            } catch (Exception ignored) {
            }
        }
        if (serviceEntity.getDefaultSubServiceId() != null) {
            Optional<SubService> byId = subServiceRepository.findById(serviceEntity.getDefaultSubServiceId());
            if (byId.isPresent()) return byId;
        }
        return subServiceRepository.findByService_ServiceIdAndIsDefaultTrue(serviceEntity.getServiceId());
    }

    private boolean isWorkerSelfLinkAllowed(Worker worker, UUID serviceId) {
        UUID workerId = worker != null ? worker.getWorkerId() : null;
        ServiceEntity targetSvc = (serviceRepository != null && serviceId != null)
                ? serviceRepository.findById(serviceId).orElse(null)
                : null;
        boolean restricted = ServiceQualificationPolicy.requiresExplicitApproval(targetSvc, requireServiceApproval);

        if (eligibilityRepository == null || workerId == null || serviceId == null) {
            return !restricted;
        }
        Optional<WorkerServiceEligibility> existingOpt =
                eligibilityRepository.findByWorker_WorkerIdAndService_ServiceId(workerId, serviceId);
        if (existingOpt.isPresent()) {
            WorkerEligibilityApprovalStatus status = existingOpt.get().getApprovalStatus();
            if (status == WorkerEligibilityApprovalStatus.REJECTED) {
                logger.warn("Worker {} blocked from self-selecting REJECTED service {}", workerId, serviceId);
                return false;
            }
            return status == WorkerEligibilityApprovalStatus.APPROVED;
        }
        if (restricted) {
            if (targetSvc != null) {
                WorkerServiceEligibility pending = WorkerServiceEligibility.builder()
                        .worker(worker)
                        .service(targetSvc)
                        .approvalStatus(WorkerEligibilityApprovalStatus.PENDING)
                        .requestedBy("WORKER_SELF_SELECT")
                        .build();
                eligibilityRepository.save(pending);
            }
            return false;
        }
        return true;
    }

    @Transactional
    public WorkerServicesResponse requestServiceApproval(UUID userId, WorkerRequestServiceApprovalRequest request) {
        if (eligibilityRepository == null || serviceRepository == null) {
            throw new IllegalStateException("Service eligibility workflow is not configured.");
        }
        Worker worker = ensureWorkerProfileExists(userId);
        List<UUID> requestedIds = new ArrayList<>();
        if (request != null && request.getServiceId() != null) {
            requestedIds.add(request.getServiceId());
        }
        if (request != null && request.getServiceIds() != null) {
            for (UUID id : request.getServiceIds()) {
                if (id != null && !requestedIds.contains(id)) {
                    requestedIds.add(id);
                }
            }
        }
        if (requestedIds.isEmpty()) {
            throw new IllegalArgumentException("At least one serviceId must be provided.");
        }

        String notes = request != null && request.getNotes() != null && !request.getNotes().isBlank()
                ? request.getNotes().trim() : null;

        for (UUID serviceId : requestedIds) {
            ServiceEntity svc = serviceRepository.findById(serviceId)
                    .orElseThrow(() -> new ResourceNotFoundException("Service not found: " + serviceId));
            Optional<WorkerServiceEligibility> existingOpt =
                    eligibilityRepository.findByWorker_WorkerIdAndService_ServiceId(worker.getWorkerId(), serviceId);
            if (existingOpt.isPresent()) {
                WorkerServiceEligibility existing = existingOpt.get();
                if (existing.getApprovalStatus() == WorkerEligibilityApprovalStatus.REJECTED) {
                    throw new IllegalStateException("Eligibility for service '" + svc.getName() + "' was rejected by admin.");
                }
                if (existing.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED) {
                    continue;
                }
                if (notes != null) {
                    existing.setNotes(notes);
                    eligibilityRepository.save(existing);
                }
            } else {
                WorkerServiceEligibility created = WorkerServiceEligibility.builder()
                        .worker(worker)
                        .service(svc)
                        .approvalStatus(WorkerEligibilityApprovalStatus.PENDING)
                        .requestedBy("WORKER")
                        .notes(notes)
                        .build();
                eligibilityRepository.save(created);
            }
        }

        return getWorkerServices(userId);
    }

    @Transactional(readOnly = true)
    public WorkerServicesResponse getWorkerServices(UUID userId) {
        Worker worker = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId))
                .orElseThrow(() -> new UserNotFoundException("USER_NOT_FOUND: Worker not found for user ID: " + userId));

        Map<UUID, String> approvedServicesMap = new LinkedHashMap<>();
        Map<UUID, String> subServicesMap = new LinkedHashMap<>();
        Map<UUID, WorkerServiceEligibilityItem> itemMap = new LinkedHashMap<>();

        if (eligibilityRepository != null) {
            for (WorkerServiceEligibility wse : eligibilityRepository.findByWorker_WorkerIdOrderByUpdatedAtDesc(worker.getWorkerId())) {
                ServiceEntity svc = wse.getService();
                if (svc == null || svc.getServiceId() == null) continue;
                itemMap.put(svc.getServiceId(), toWorkerEligibilityItem(svc, wse));
                if (wse.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED) {
                    approvedServicesMap.putIfAbsent(svc.getServiceId(), svc.getName());
                }
            }
        }

        List<WorkerServiceLink> links = workerServiceLinkRepository.findById_WorkerId(worker.getWorkerId());
        for (WorkerServiceLink link : links) {
            SubService ss = link.getSubService();
            if (ss == null) continue;
            if (ss.getSubServiceId() != null) {
                subServicesMap.putIfAbsent(ss.getSubServiceId(), ss.getName());
            }
            ServiceEntity svc = ss.getService();
            if (svc != null && svc.getServiceId() != null) {
                if (!itemMap.containsKey(svc.getServiceId())) {
                    if (isWorkerCurrentlyQualifiedForService(worker.getWorkerId(), svc)) {
                        approvedServicesMap.putIfAbsent(svc.getServiceId(), svc.getName());
                        itemMap.put(svc.getServiceId(), toWorkerEligibilityItem(svc, null));
                    }
                }
            }
        }

        return WorkerServicesResponse.builder()
                .workerId(worker.getWorkerId())
                .serviceIds(new ArrayList<>(approvedServicesMap.keySet()))
                .serviceNames(new ArrayList<>(approvedServicesMap.values()))
                .subServiceIds(new ArrayList<>(subServicesMap.keySet()))
                .subServiceNames(new ArrayList<>(subServicesMap.values()))
                .services(new ArrayList<>(itemMap.values()))
                .build();
    }

    private WorkerServiceEligibilityItem toWorkerEligibilityItem(ServiceEntity svc, WorkerServiceEligibility wse) {
        List<String> included = resolutionService != null
                ? resolutionService.parseStringListJson(svc.getIncludedTasksJson())
                : List.of();
        List<String> excluded = resolutionService != null
                ? resolutionService.parseStringListJson(svc.getExcludedTasksJson())
                : List.of();
        return WorkerServiceEligibilityItem.builder()
                .serviceId(svc.getServiceId())
                .serviceCode(svc.getServiceCode())
                .name(svc.getName())
                .imageUrl(svc.getImageUrl())
                .basePrice(svc.getBasePrice())
                .workerPayout(svc.getWorkerPayout())
                .estimatedMinutes(svc.getEstimatedMinutes())
                .minDurationMinutes(svc.getMinDurationMinutes())
                .maxDurationMinutes(svc.getMaxDurationMinutes())
                .pricingType(svc.getPricingType() != null ? svc.getPricingType().name() : "FIXED")
                .approvalStatus(wse != null && wse.getApprovalStatus() != null
                        ? wse.getApprovalStatus().name()
                        : WorkerEligibilityApprovalStatus.APPROVED.name())
                .requestedBy(wse != null ? wse.getRequestedBy() : "LEGACY_LINK")
                .notes(wse != null ? wse.getNotes() : null)
                .includedTasks(included)
                .excludedTasks(excluded)
                .equipmentRequirements(svc.getEquipmentRequirements())
                .requireCompletionPhoto(svc.getRequireCompletionPhoto())
                .requireStartPin(svc.getRequireStartPin())
                .genderPreference(svc.getGenderPreference() != null ? svc.getGenderPreference().name() : "ANY")
                .pricingVersion(svc.getPricingVersion())
                .build();
    }

    // Deliberately NOT @Transactional (see WorkerStreamService.recordWorkerPing): the Redis presence call below must not
    // run while a database connection is held. The read and the save are each their own short repository transaction.
    public void updateLiveLocation(UUID userId, Double lat, Double lng) {
        if (!WorkerPresenceService.isUsableCoordinate(lat, lng)) {
            throw new com.homeease.backend.exception.BadRequestException(
                    "Valid non-zero GPS coordinates within [-90..90, -180..180] are required.");
        }

        Worker worker = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId))
                .orElseThrow(() -> new ResourceNotFoundException("Worker profile not found for user ID: " + userId));

        worker.setCurrentLat(lat);
        worker.setCurrentLng(lng);
        worker.setLastLocationUpdatedAt(Instant.now());

        workerRepository.save(worker);

        if (fraudDetectionService != null && worker.getWorkerId() != null) {
            fraudDetectionService.seedConfirmedLocation(worker.getWorkerId(), lat, lng, System.currentTimeMillis());
        }

        // Every accepted location update refreshes the heartbeat (and GEO position), but only for a worker who
        // is explicitly online and verified; an offline worker's stray update must not make it discoverable.
        boolean online = Boolean.TRUE.equals(worker.getIsOnline()) && Boolean.TRUE.equals(worker.getIsVerified());
        if (online) {
            try {
                presenceService.registerPresence(worker.getWorkerId(), lat, lng, resolvePresenceZone(worker), "ALIVE");
            } catch (Exception e) {
                logger.warn("[WorkerService] Presence refresh failed for worker {}: {}", worker.getWorkerId(), e.getClass().getSimpleName());
                if (presenceService.isEnforced()) {
                    throw new com.homeease.backend.exception.TrackingApiException(
                            com.homeease.backend.exception.TrackingApiException.Code.TRACKING_PERSISTENCE_UNAVAILABLE,
                            "Unable to sync your live location with dispatch right now. Please retry.");
                }
            }
        } else if (!presenceService.isEnforced()) {
            try { // legacy behaviour (WORKER_PRESENCE_ENFORCE=false)
                redisTemplate.opsForValue().set("worker:last_location_time:" + worker.getWorkerId(),
                        String.valueOf(Instant.now().toEpochMilli()), presenceService.heartbeatTtl());
                redisTemplate.opsForValue().set("worker:heartbeat:" + worker.getWorkerId(), "ALIVE", presenceService.heartbeatTtl());
            } catch (Exception e) {
                logger.warn("[WorkerService] Legacy heartbeat write failed for worker {}: {}", worker.getWorkerId(), e.getClass().getSimpleName());
            }
        }
    }

    @Transactional(readOnly = true)
    public EarningsResponse getWorkerEarnings(UUID userId) {
        Worker worker = workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId))
                .orElseThrow(() -> new ResourceNotFoundException("Worker profile not found"));

        List<Payment> payments = paymentRepository
                .findByBooking_Worker_WorkerIdAndStatus(worker.getWorkerId(), TransactionState.SUCCESS);

        java.time.ZoneId ist = java.time.ZoneId.of("Asia/Kolkata");
        java.time.LocalDate todayIst = java.time.LocalDate.now(ist);
        java.time.LocalDate weekStartIst = todayIst.minusDays(6);
        java.time.LocalDate monthStartIst = todayIst.withDayOfMonth(1);

        BigDecimal gross = BigDecimal.ZERO;
        BigDecimal commission = BigDecimal.ZERO;
        BigDecimal netPayout = BigDecimal.ZERO;
        BigDecimal todayGross = BigDecimal.ZERO;
        BigDecimal todayNet = BigDecimal.ZERO;
        int todayJobs = 0;
        BigDecimal weeklyGross = BigDecimal.ZERO;
        BigDecimal weeklyNet = BigDecimal.ZERO;
        int weeklyJobs = 0;
        BigDecimal monthlyGross = BigDecimal.ZERO;
        BigDecimal monthlyNet = BigDecimal.ZERO;
        int monthlyJobs = 0;

        Map<java.time.LocalDate, BigDecimal> dayGrossMap = new LinkedHashMap<>();
        Map<java.time.LocalDate, BigDecimal> dayNetMap = new LinkedHashMap<>();
        Map<java.time.LocalDate, Integer> dayJobsMap = new LinkedHashMap<>();
        for (int i = 6; i >= 0; i--) {
            java.time.LocalDate d = todayIst.minusDays(i);
            dayGrossMap.put(d, BigDecimal.ZERO);
            dayNetMap.put(d, BigDecimal.ZERO);
            dayJobsMap.put(d, 0);
        }

        for (Payment p : payments) {
            BigDecimal g = p.getGrossAmount() != null ? p.getGrossAmount() : BigDecimal.ZERO;
            BigDecimal c = p.getPlatformCommissionAmount() != null ? p.getPlatformCommissionAmount() : BigDecimal.ZERO;
            BigDecimal n = p.getWorkerPayoutAmount() != null ? p.getWorkerPayoutAmount() : BigDecimal.ZERO;
            gross = gross.add(g);
            commission = commission.add(c);
            netPayout = netPayout.add(n);

            Instant ts = p.getCreatedAt();
            if (ts != null) {
                java.time.LocalDate pDate = ts.atZone(ist).toLocalDate();
                if (pDate.equals(todayIst)) {
                    todayGross = todayGross.add(g);
                    todayNet = todayNet.add(n);
                    todayJobs++;
                }
                if (!pDate.isBefore(weekStartIst) && !pDate.isAfter(todayIst)) {
                    weeklyGross = weeklyGross.add(g);
                    weeklyNet = weeklyNet.add(n);
                    weeklyJobs++;
                }
                if (!pDate.isBefore(monthStartIst) && !pDate.isAfter(todayIst)) {
                    monthlyGross = monthlyGross.add(g);
                    monthlyNet = monthlyNet.add(n);
                    monthlyJobs++;
                }
                if (dayGrossMap.containsKey(pDate)) {
                    dayGrossMap.put(pDate, dayGrossMap.get(pDate).add(g));
                    dayNetMap.put(pDate, dayNetMap.get(pDate).add(n));
                    dayJobsMap.put(pDate, dayJobsMap.get(pDate) + 1);
                }
            }
        }

        BigDecimal pendingEarnings = BigDecimal.ZERO;
        if (bookingRepository != null) {
            List<com.homeease.backend.model.entity.Booking> activeBookings = bookingRepository
                    .findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(
                            worker.getWorkerId(),
                            java.util.List.of(
                                    com.homeease.backend.model.enums.BookingStage.ACCEPTED,
                                    com.homeease.backend.model.enums.BookingStage.ON_THE_WAY,
                                    com.homeease.backend.model.enums.BookingStage.ARRIVED,
                                    com.homeease.backend.model.enums.BookingStage.IN_PROGRESS
                            ));
            for (com.homeease.backend.model.entity.Booking b : activeBookings) {
                if (b.getWorkerPayoutSnapshot() != null) {
                    pendingEarnings = pendingEarnings.add(b.getWorkerPayoutSnapshot());
                } else if (b.getTotalAmount() != null) {
                    pendingEarnings = pendingEarnings.add(b.getTotalAmount().multiply(new BigDecimal("0.80")));
                }
            }
        }

        BigDecimal withdrawnAmount = BigDecimal.ZERO;
        if (payoutBatchRepository != null) {
            for (WorkerPayoutBatch batch : payoutBatchRepository.findByWorker_WorkerIdOrderByCreatedAtDesc(worker.getWorkerId())) {
                if (batch.getStatus() != com.homeease.backend.model.enums.PayoutStatus.FAILED
                        && batch.getStatus() != com.homeease.backend.model.enums.PayoutStatus.REVERSED
                        && batch.getAmount() != null) {
                    withdrawnAmount = withdrawnAmount.add(batch.getAmount());
                }
            }
        }

        BigDecimal availableBalance = null;
        if (ledgerAccountRepository != null) {
            availableBalance = ledgerAccountRepository
                    .findByAccountTypeAndEntityId(com.homeease.backend.model.enums.LedgerAccountType.LIABILITY_WORKER_PAYABLE, worker.getWorkerId())
                    .map(LedgerAccount::getBalance)
                    .orElse(null);
        }
        if (availableBalance == null) {
            availableBalance = netPayout.subtract(withdrawnAmount).max(BigDecimal.ZERO);
        }

        java.time.format.DateTimeFormatter labelFmt = java.time.format.DateTimeFormatter.ofPattern("EEE", Locale.ENGLISH);
        List<DailyEarningPoint> breakdown = new ArrayList<>();
        for (Map.Entry<java.time.LocalDate, BigDecimal> entry : dayNetMap.entrySet()) {
            java.time.LocalDate d = entry.getKey();
            breakdown.add(DailyEarningPoint.builder()
                    .date(d.toString())
                    .label(d.format(labelFmt))
                    .gross(dayGrossMap.getOrDefault(d, BigDecimal.ZERO))
                    .netPayout(entry.getValue())
                    .jobs(dayJobsMap.getOrDefault(d, 0))
                    .build());
        }

        return EarningsResponse.builder()
                .totalEarnings(gross)
                .totalCommissionPaid(commission)
                .netPayout(netPayout)
                .completedBookingsCount(payments.size())
                .todayGross(todayGross)
                .todayNetPayout(todayNet)
                .todayJobsCount(todayJobs)
                .weeklyGross(weeklyGross)
                .weeklyNetPayout(weeklyNet)
                .weeklyJobsCount(weeklyJobs)
                .monthlyGross(monthlyGross)
                .monthlyNetPayout(monthlyNet)
                .monthlyJobsCount(monthlyJobs)
                .availableBalance(availableBalance.setScale(2, java.math.RoundingMode.HALF_UP))
                .pendingEarnings(pendingEarnings.setScale(2, java.math.RoundingMode.HALF_UP))
                .withdrawnAmount(withdrawnAmount.setScale(2, java.math.RoundingMode.HALF_UP))
                .dailyBreakdown(breakdown)
                .build();
    }

    public WorkerProfileResponse mapToProfileResponse(Worker worker) {
        User u = worker.getUser();
        Map<String, Object> userMap = new LinkedHashMap<>();
        if (u != null) {
            userMap.put("userId", u.getUserId());
            userMap.put("fullName", u.getFullName());
            userMap.put("phoneNumber", u.getPhoneNumber());
            userMap.put("email", u.getEmail());
            userMap.put("role", u.getRole() != null ? u.getRole().name() : "WORKER");
        }

        List<Review> reviews = worker.getWorkerId() != null
                ? reviewRepository.findByWorker_WorkerId(worker.getWorkerId())
                : List.of();
        double rating = reviews.isEmpty()
                ? 5.0
                : reviews.stream().mapToInt(Review::getRating).average().orElse(5.0);

        long jobsCompleted = 0;
        if (worker.getWorkerId() != null) {
            jobsCompleted = paymentRepository
                    .countByBooking_Worker_WorkerIdAndStatus(worker.getWorkerId(), TransactionState.SUCCESS);
        }

        Set<String> serviceIdSet = new LinkedHashSet<>();
        List<String> subServiceIds = new ArrayList<>();
        if (worker.getWorkerId() != null) {
            try {
                if (eligibilityRepository != null) {
                    for (WorkerServiceEligibility wse : eligibilityRepository.findByWorker_WorkerIdOrderByUpdatedAtDesc(worker.getWorkerId())) {
                        if (wse.getApprovalStatus() == WorkerEligibilityApprovalStatus.APPROVED
                                && wse.getService() != null && wse.getService().getServiceId() != null) {
                            serviceIdSet.add(wse.getService().getServiceId().toString());
                        }
                    }
                }
                List<WorkerServiceLink> links = workerServiceLinkRepository.findById_WorkerId(worker.getWorkerId());
                for (WorkerServiceLink link : links) {
                    if (link.getSubService() != null && link.getSubService().getSubServiceId() != null) {
                        ServiceEntity parentSvc = link.getSubService().getService();
                        if (parentSvc == null || isWorkerCurrentlyQualifiedForService(worker.getWorkerId(), parentSvc)) {
                            subServiceIds.add(link.getSubService().getSubServiceId().toString());
                            if (parentSvc != null && parentSvc.getServiceId() != null) {
                                serviceIdSet.add(parentSvc.getServiceId().toString());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                logger.warn("Could not load sub-service IDs for worker: {}", e.getMessage());
            }
        }

        // The backend's verdict travels with the profile so the app never has to infer it from cached fields.
        WorkerEligibility eligibility = evaluateEligibility(worker, !subServiceIds.isEmpty() || !serviceIdSet.isEmpty(), false);

        return WorkerProfileResponse.builder()
                .dispatchEligible(eligibility.eligible())
                .missingRequirements(eligibility.missing())
                .workerId(worker.getWorkerId())
                .userId(u != null ? u.getUserId() : null)
                .user(userMap)
                .fullName(u != null ? u.getFullName() : "")
                .phoneNumber(u != null ? u.getPhoneNumber() : "")
                .email(u != null ? u.getEmail() : "")
                .address(worker.getAddress())
                .avatarUrl(worker.getAvatarUrl())
                .panNumber(worker.getPanNumber())
                .panDocUrl(worker.getPanDocUrl())
                .aadhaarNumber(ServiceQualificationPolicy.maskAadhaar(worker.getAadhaarNumber()))
                .aadhaarDocUrl(worker.getAadhaarDocUrl())
                .bankAccountNo(worker.getBankAccountNo())
                .bankIfsc(worker.getBankIfsc())
                .isOnline(worker.getIsOnline())
                .isVerified(worker.getIsVerified())
                .kycStatus(worker.getKycStatus() != null ? worker.getKycStatus() : "NOT_UPLOADED")
                .gender(worker.getGender())
                .dob(worker.getDob())
                .experienceYears(worker.getExperienceYears())
                .serviceIds(new ArrayList<>(serviceIdSet))
                .subServiceIds(subServiceIds)
                .currentLat(worker.getCurrentLat())
                .currentLng(worker.getCurrentLng())
                .workingPincodes(worker.getWorkingPincodes())
                .rating(Math.round(rating * 10.0) / 10.0)
                .jobsCompleted((int) jobsCompleted)
                .build();
    }
}
