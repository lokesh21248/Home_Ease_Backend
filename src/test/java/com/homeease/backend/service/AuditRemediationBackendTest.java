package com.homeease.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homeease.backend.controller.FileUploadController;
import com.homeease.backend.dto.ExploreServiceDto.ExploreServiceRequest;
import com.homeease.backend.dto.ExploreServiceDto.ExploreServiceResponse;
import com.homeease.backend.exception.BadRequestException;
import com.homeease.backend.model.entity.Booking;
import com.homeease.backend.model.entity.BookingCart;
import com.homeease.backend.model.entity.BookingCartItem;
import com.homeease.backend.model.entity.ExploreService;
import com.homeease.backend.model.entity.Payment;
import com.homeease.backend.model.entity.ServiceEntity;
import com.homeease.backend.model.entity.SubService;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.entity.WorkerServiceEligibility;
import com.homeease.backend.model.entity.WorkerServiceId;
import com.homeease.backend.model.entity.WorkerServiceLink;
import com.homeease.backend.model.enums.GenderPreference;
import com.homeease.backend.model.enums.PricingModel;
import com.homeease.backend.model.enums.TransactionState;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.model.enums.WorkerEligibilityApprovalStatus;
import com.homeease.backend.repository.BookingRepository;
import com.homeease.backend.repository.CouponRepository;
import com.homeease.backend.repository.ExploreServiceRepository;
import com.homeease.backend.repository.PaymentRepository;
import com.homeease.backend.repository.ReviewRepository;
import com.homeease.backend.repository.ServiceRepository;
import com.homeease.backend.repository.SubServiceRepository;
import com.homeease.backend.repository.UserRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.repository.WorkerServiceEligibilityRepository;
import com.homeease.backend.repository.WorkerServiceLinkRepository;
import com.homeease.backend.security.UserPrincipal;
import org.springframework.data.redis.core.RedisTemplate;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.s3.S3Client;

class AuditRemediationBackendTest {

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void billingEngine_excludesGstFromPlatformCommissionAndWorkerPayout_andUpsertsIdempotently() {
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        UUID bookingId = UUID.randomUUID();
        Booking booking = Booking.builder()
                .bookingId(bookingId)
                .baseAmount(new BigDecimal("1000.00"))
                .extraAmount(new BigDecimal("200.00"))
                .taxAmount(new BigDecimal("216.00"))     // 18% GST on 1200.00
                .totalAmount(new BigDecimal("1416.00"))  // 1200.00 + 216.00 GST
                .workerPayoutSnapshot(new BigDecimal("800.00"))
                .platformCommissionSnapshot(new BigDecimal("200.00"))
                .build();

        Payment existing = Payment.builder().paymentId(UUID.randomUUID()).booking(booking).build();
        when(paymentRepo.findByBooking_BookingId(bookingId)).thenReturn(Optional.of(existing));
        when(paymentRepo.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        BillingEngine billingEngine = new BillingEngine(paymentRepo);
        Payment settled = billingEngine.calculateAndPersistSettlement(booking);

        // Pre-tax revenue = 1000 + 200 = 1200.00; 80/20 split => worker 960.00, commission 240.00 (GST 216.00 NEVER in commission!)
        assertThat(settled.getPaymentId()).isEqualTo(existing.getPaymentId());
        assertThat(settled.getGrossAmount()).isEqualByComparingTo("1416.00");
        assertThat(settled.getWorkerPayoutAmount()).isEqualByComparingTo("960.00");
        assertThat(settled.getPlatformCommissionAmount()).isEqualByComparingTo("240.00");
        assertThat(settled.getWorkerPayoutAmount().add(settled.getPlatformCommissionAmount()))
                .as("worker payout + platform commission equals pre-tax revenue, excluding GST")
                .isEqualByComparingTo("1200.00");
        assertThat(settled.getStatus()).isEqualTo(TransactionState.SUCCESS);
    }

    @Test
    void pricingEngine_usesPerServiceGstWithoutDoublePlatformFee_forV29Services() {
        CouponRepository couponRepo = mock(CouponRepository.class);
        PricingEngineService pricingEngine = new PricingEngineService(couponRepo, new ObjectMapper());

        ServiceEntity svcA = ServiceEntity.builder()
                .serviceId(UUID.randomUUID())
                .name("AC Jet Service")
                .basePrice(new BigDecimal("500.00"))
                .gstPercentage(new BigDecimal("18.00"))
                .build();
        ServiceEntity svcB = ServiceEntity.builder()
                .serviceId(UUID.randomUUID())
                .name("Home Sanitization")
                .basePrice(new BigDecimal("1000.00"))
                .gstPercentage(new BigDecimal("5.00"))
                .build();

        BookingCart cart = BookingCart.builder().build();
        List<BookingCartItem> items = List.of(
                BookingCartItem.builder().cart(cart).service(svcA).quantity(1).unitPrice(new BigDecimal("500.00")).build(),
                BookingCartItem.builder().cart(cart).service(svcB).quantity(1).unitPrice(new BigDecimal("1000.00")).build()
        );

        var breakdown = pricingEngine.calculateCartPricing(items, null);
        assertThat(breakdown.getSubtotal()).isEqualByComparingTo("1500.00");
        assertThat(breakdown.getAdditionalCharges()).isEqualByComparingTo("0.00");
        // 18% of 500 = 90.00; 5% of 1000 = 50.00 => total GST = 140.00
        assertThat(breakdown.getTaxAmount()).isEqualByComparingTo("140.00");
        assertThat(breakdown.getFinalPayableAmount()).isEqualByComparingTo("1640.00");
    }

    @Test
    void serviceQualificationPolicy_validatesPrivacyGenderAdultDobAndRestrictedServices() {
        assertThat(ServiceQualificationPolicy.maskAadhaar("9876 5432 1098")).isEqualTo("XXXX-XXXX-1098");
        assertThat(ServiceQualificationPolicy.normalizeGender("female")).isEqualTo("FEMALE");
        assertThatThrownBy(() -> ServiceQualificationPolicy.normalizeGender("invalid"))
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> ServiceQualificationPolicy.validateAdultDob(LocalDate.now().minusYears(16)))
                .isInstanceOf(BadRequestException.class);
        assertThat(ServiceQualificationPolicy.validateAdultDob(LocalDate.now().minusYears(25))).isNotNull();
        assertThat(ServiceQualificationPolicy.normalizeExperienceYears(8)).isEqualTo(8);
        assertThatThrownBy(() -> ServiceQualificationPolicy.normalizeExperienceYears(-1))
                .isInstanceOf(BadRequestException.class);

        ServiceEntity restrictedByGender = ServiceEntity.builder()
                .genderPreference(GenderPreference.FEMALE)
                .eligibleSkillsJson("[]")
                .requireCompletionPhoto(false)
                .build();
        assertThat(ServiceQualificationPolicy.requiresExplicitApproval(restrictedByGender, false)).isTrue();
        assertThat(ServiceQualificationPolicy.matchesGenderPreference(
                Worker.builder().gender("FEMALE").build(), restrictedByGender)).isTrue();
        assertThat(ServiceQualificationPolicy.matchesGenderPreference(
                Worker.builder().gender("MALE").build(), restrictedByGender)).isFalse();
    }

    @SuppressWarnings("unchecked")
    @Test
    void workerService_missingEligibilityOnRestrictedService_createsPending_andPreservesApprovedSkills() {
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        UserRepository userRepo = mock(UserRepository.class);
        SubServiceRepository subRepo = mock(SubServiceRepository.class);
        WorkerServiceLinkRepository linkRepo = mock(WorkerServiceLinkRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        ReviewRepository reviewRepo = mock(ReviewRepository.class);
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        WorkerPresenceService presence = mock(WorkerPresenceService.class);
        ServiceRepository svcRepo = mock(ServiceRepository.class);
        ServiceDefaultResolutionService resSvc = mock(ServiceDefaultResolutionService.class);
        WorkerServiceEligibilityRepository eligRepo = mock(WorkerServiceEligibilityRepository.class);

        UUID userId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        User workerUser = User.builder().userId(userId).fullName("Raju").phoneNumber("+919876543210").role(UserRole.WORKER).build();
        Worker worker = Worker.builder().workerId(workerId).user(workerUser).isVerified(true).kycStatus("APPROVED").build();

        UUID approvedSvcId = UUID.randomUUID();
        UUID approvedSubId = UUID.randomUUID();
        ServiceEntity approvedSvc = ServiceEntity.builder()
                .serviceId(approvedSvcId)
                .name("Tap Repair")
                .genderPreference(GenderPreference.ANY)
                .eligibleSkillsJson("[]")
                .requireCompletionPhoto(false)
                .isActive(true)
                .build();
        SubService approvedSub = SubService.builder().subServiceId(approvedSubId).service(approvedSvc).name("Tap Repair").isActive(true).build();

        UUID restrictedSvcId = UUID.randomUUID();
        UUID restrictedSubId = UUID.randomUUID();
        ServiceEntity restrictedSvc = ServiceEntity.builder()
                .serviceId(restrictedSvcId)
                .name("Salon For Women")
                .genderPreference(GenderPreference.FEMALE)
                .eligibleSkillsJson("[\"BEAUTY_CERT\"]")
                .requireCompletionPhoto(true)
                .isActive(true)
                .build();
        SubService restrictedSub = SubService.builder().subServiceId(restrictedSubId).service(restrictedSvc).name("Salon For Women").isActive(true).build();

        WorkerServiceLink existingApprovedLink = WorkerServiceLink.builder()
                .id(new WorkerServiceId(workerId, approvedSubId))
                .worker(worker)
                .subService(approvedSub)
                .build();

        when(workerRepo.findByUser_UserId(userId)).thenReturn(Optional.of(worker));
        when(svcRepo.findById(restrictedSvcId)).thenReturn(Optional.of(restrictedSvc));
        when(resSvc.resolveDefaultSubService(approvedSvc)).thenReturn(approvedSub);
        when(resSvc.resolveDefaultSubService(restrictedSvc)).thenReturn(restrictedSub);
        when(eligRepo.findByWorker_WorkerIdAndService_ServiceId(workerId, restrictedSvcId)).thenReturn(Optional.empty());
        when(eligRepo.findByWorker_WorkerIdOrderByUpdatedAtDesc(workerId)).thenReturn(List.of(
                WorkerServiceEligibility.builder()
                        .worker(worker)
                        .service(approvedSvc)
                        .approvalStatus(WorkerEligibilityApprovalStatus.APPROVED)
                        .build()
        ));
        when(linkRepo.findById_WorkerId(workerId)).thenReturn(List.of(existingApprovedLink));
        when(reviewRepo.findByWorker_WorkerId(workerId)).thenReturn(List.of());
        when(paymentRepo.countByBooking_Worker_WorkerIdAndStatus(workerId, TransactionState.SUCCESS)).thenReturn(0L);

        WorkerService workerService = new WorkerService(
                workerRepo, userRepo, subRepo, linkRepo, paymentRepo, reviewRepo, redis, presence);
        ReflectionTestUtils.setField(workerService, "serviceRepository", svcRepo);
        ReflectionTestUtils.setField(workerService, "resolutionService", resSvc);
        ReflectionTestUtils.setField(workerService, "eligibilityRepository", eligRepo);
        ReflectionTestUtils.setField(workerService, "requireServiceApproval", false);

        // Worker requests ONLY the new restricted service while already holding an APPROVED skill:
        // must create PENDING eligibility for restrictedSvc, NEVER wipe approvedSub, and never link restrictedSub!
        var res = workerService.updateWorkerServices(userId, List.of(restrictedSvcId.toString()));

        verify(eligRepo).save(org.mockito.ArgumentMatchers.argThat(wse ->
                wse.getService() != null
                        && restrictedSvcId.equals(wse.getService().getServiceId())
                        && wse.getApprovalStatus() == WorkerEligibilityApprovalStatus.PENDING));
        verify(linkRepo, never()).save(org.mockito.ArgumentMatchers.argThat(link ->
                link.getId() != null && restrictedSubId.equals(link.getId().getSubServiceId())));
        assertThat(res.getServiceIds()).containsExactly(approvedSvcId.toString());
    }

    @Test
    void storageServiceAndUploadController_storePrivateKycDocs_enforceOwnerOrAdminAuth_andRefuseFakeUrlsInProd() throws Exception {
        S3Client s3 = mock(S3Client.class);
        Path tempVault = Files.createTempDirectory("kyc-vault-test");

        StorageService devStorage = new StorageService(s3);
        MockEnvironment devEnv = new MockEnvironment();
        devEnv.setActiveProfiles("dev");
        ReflectionTestUtils.setField(devStorage, "environment", devEnv);
        ReflectionTestUtils.setField(devStorage, "accessKey", "your-access-key");
        ReflectionTestUtils.setField(devStorage, "privateStorageDir", tempVault.toString());

        UUID ownerUserId = UUID.randomUUID();
        UUID otherUserId = UUID.randomUUID();
        UUID adminUserId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();

        Worker ownerWorker = Worker.builder()
                .workerId(workerId)
                .user(User.builder().userId(ownerUserId).role(UserRole.WORKER).build())
                .build();
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        when(workerRepo.findById(workerId)).thenReturn(Optional.of(ownerWorker));

        FileUploadController controller = new FileUploadController(devStorage, workerRepo, mock(BookingRepository.class));
        MockMultipartFile panFile = new MockMultipartFile(
                "file", "pan-card.jpg", "image/jpeg", "PRIVATE-PAN-BYTES".getBytes(StandardCharsets.UTF_8));

        try {
            // 1. Other worker / customer cannot upload or download ownerWorker's KYC document
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            UserPrincipal.builder()
                                    .userId(otherUserId)
                                    .role(UserRole.WORKER)
                                    .authorities(List.of(new SimpleGrantedAuthority("ROLE_WORKER")))
                                    .jwtVerified(true)
                                    .build(),
                            null,
                            List.of(new SimpleGrantedAuthority("ROLE_WORKER"))));
            assertThatThrownBy(() -> controller.uploadWorkerPan(workerId, panFile))
                    .isInstanceOf(AccessDeniedException.class);

            // 2. Owning worker uploads successfully -> gets private endpoint URL (never public S3 URL)
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            UserPrincipal.builder()
                                    .userId(ownerUserId)
                                    .role(UserRole.WORKER)
                                    .authorities(List.of(new SimpleGrantedAuthority("ROLE_WORKER")))
                                    .jwtVerified(true)
                                    .build(),
                            null,
                            List.of(new SimpleGrantedAuthority("ROLE_WORKER"))));
            var uploadRes = controller.uploadWorkerPan(workerId, panFile);
            String url = String.valueOf(uploadRes.getBody().get("url"));
            assertThat(url).startsWith("/api/v1/upload/worker-kyc/files/" + workerId + "/pan/");
            String storedFileName = url.substring(url.lastIndexOf('/') + 1);

            // 3. Unauthorized user gets 403 trying to read the uploaded file
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            UserPrincipal.builder()
                                    .userId(otherUserId)
                                    .role(UserRole.CUSTOMER)
                                    .authorities(List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER")))
                                    .jwtVerified(true)
                                    .build(),
                            null,
                            List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER"))));
            assertThatThrownBy(() -> controller.getPrivateWorkerKycDocument(workerId, "pan", storedFileName))
                    .isInstanceOf(AccessDeniedException.class);

            // 4. Admin can read the private KYC file with no-store headers
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            UserPrincipal.builder()
                                    .userId(adminUserId)
                                    .role(UserRole.ADMIN)
                                    .authorities(List.of(new SimpleGrantedAuthority("ROLE_ADMIN")))
                                    .jwtVerified(true)
                                    .build(),
                            null,
                            List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            ResponseEntity<byte[]> adminRead = controller.getPrivateWorkerKycDocument(workerId, "pan", storedFileName);
            assertThat(adminRead.getStatusCode().value()).isEqualTo(200);
            assertThat(new String(adminRead.getBody(), StandardCharsets.UTF_8)).isEqualTo("PRIVATE-PAN-BYTES");
            assertThat(adminRead.getHeaders().getCacheControl()).contains("no-store");
        } finally {
            SecurityContextHolder.clearContext();
        }

        // 5. In prod profile without real S3 credentials, StorageService fails closed instead of returning fake URLs
        StorageService prodStorage = new StorageService(s3);
        StandardEnvironment prodEnv = new StandardEnvironment();
        prodEnv.setActiveProfiles("prod");
        ReflectionTestUtils.setField(prodStorage, "environment", prodEnv);
        ReflectionTestUtils.setField(prodStorage, "accessKey", "your-access-key");
        assertThatThrownBy(() -> prodStorage.uploadWorkerPanDoc(workerId, panFile))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Private KYC object storage is not configured");
    }

    @Test
    void legacyExploreAdminApi_exposesAndSyncsGstMrpDurationAndWorkerPayout() {
        ExploreServiceRepository exploreRepo = mock(ExploreServiceRepository.class);
        ServiceRepository serviceRepo = mock(ServiceRepository.class);
        UUID svcId = UUID.randomUUID();
        ServiceEntity canonical = ServiceEntity.builder()
                .serviceId(svcId)
                .name("Deep Kitchen Clean")
                .basePrice(new BigDecimal("999.00"))
                .pricingVersion(1)
                .build();
        when(serviceRepo.findById(svcId)).thenReturn(Optional.of(canonical));
        when(serviceRepo.save(any(ServiceEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        when(exploreRepo.save(any(ExploreService.class))).thenAnswer(inv -> {
            ExploreService e = inv.getArgument(0);
            e.setId(UUID.randomUUID());
            return e;
        });

        ExploreServiceManager manager = new ExploreServiceManager(exploreRepo, serviceRepo);
        ExploreServiceResponse created = manager.create(ExploreServiceRequest.builder()
                .name("Deep Kitchen Clean")
                .canonicalServiceId(svcId)
                .imageUrl("https://cdn.homeease.in/kitchen.png")
                .price(new BigDecimal("1200.00"))
                .mrp(new BigDecimal("1599.00"))
                .gstPercentage(new BigDecimal("18.00"))
                .minDurationMinutes(90)
                .maxDurationMinutes(180)
                .workerPayout(new BigDecimal("960.00"))
                .pricingType(PricingModel.FIXED)
                .build());

        assertThat(created.getMrp()).isEqualByComparingTo("1599.00");
        assertThat(created.getOriginalPrice()).isEqualByComparingTo("1599.00");
        assertThat(created.getGstPercentage()).isEqualByComparingTo("18.00");
        assertThat(created.getMinDurationMinutes()).isEqualTo(90);
        assertThat(created.getWorkerPayout()).isEqualByComparingTo("960.00");
        assertThat(created.getPlatformCommission()).isEqualByComparingTo("240.00");
        assertThat(created.getPricingVersion()).isEqualTo(2);
    }
}
