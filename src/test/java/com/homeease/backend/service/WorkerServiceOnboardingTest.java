package com.homeease.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homeease.backend.dto.WorkerDto.WorkerProfileResponse;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.exception.UserNotFoundException;
import com.homeease.backend.model.entity.SubService;
import com.homeease.backend.model.entity.User;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.enums.UserRole;
import com.homeease.backend.repository.PaymentRepository;
import com.homeease.backend.repository.ReviewRepository;
import com.homeease.backend.repository.SubServiceRepository;
import com.homeease.backend.repository.UserRepository;
import com.homeease.backend.repository.WorkerRepository;
import com.homeease.backend.repository.WorkerServiceLinkRepository;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class WorkerServiceOnboardingTest {

    private WorkerRepository workerRepository;
    private UserRepository userRepository;
    private SubServiceRepository subServiceRepository;
    private WorkerServiceLinkRepository workerServiceLinkRepository;
    private WorkerPresenceService presenceService;
    private WorkerService workerService;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        workerRepository = mock(WorkerRepository.class);
        userRepository = mock(UserRepository.class);
        subServiceRepository = mock(SubServiceRepository.class);
        workerServiceLinkRepository = mock(WorkerServiceLinkRepository.class);
        presenceService = mock(WorkerPresenceService.class);
        when(presenceService.isEnforced()).thenReturn(true);
        when(presenceService.heartbeatTtl()).thenReturn(Duration.ofSeconds(60));

        PaymentRepository paymentRepository = mock(PaymentRepository.class);
        when(paymentRepository.findAll()).thenReturn(List.of());
        ReviewRepository reviewRepository = mock(ReviewRepository.class);
        when(reviewRepository.findByWorker_WorkerId(any(UUID.class))).thenReturn(List.of());

        workerService = new WorkerService(
                workerRepository,
                userRepository,
                subServiceRepository,
                workerServiceLinkRepository,
                paymentRepository,
                reviewRepository,
                mock(RedisTemplate.class),
                presenceService
        );
    }

    @Test
    void updateWorkerServices_initializesMissingWorkerProfileForExistingUserAndSavesPincodesAndServices() {
        UUID userId = UUID.randomUUID();
        UUID subServiceId = UUID.randomUUID();
        UUID generatedWorkerId = UUID.randomUUID();

        User user = User.builder()
                .userId(userId)
                .fullName("Ramesh Sharma")
                .phoneNumber("+919876543210")
                .role(UserRole.CUSTOMER)
                .build();

        SubService subService = mock(SubService.class);
        when(subService.getSubServiceId()).thenReturn(subServiceId);

        AtomicReference<Worker> savedWorker = new AtomicReference<>();
        when(workerRepository.findByUser_UserId(userId)).thenReturn(Optional.empty());
        when(workerRepository.findById(userId)).thenReturn(Optional.empty());
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(workerRepository.save(any(Worker.class))).thenAnswer(inv -> {
            Worker w = inv.getArgument(0);
            if (w.getWorkerId() == null) {
                w.setWorkerId(generatedWorkerId);
            }
            savedWorker.set(w);
            return w;
        });

        when(subServiceRepository.existsById(subServiceId)).thenReturn(true);
        when(subServiceRepository.findById(subServiceId)).thenReturn(Optional.of(subService));
        when(workerServiceLinkRepository.findById_WorkerId(generatedWorkerId)).thenReturn(List.of());

        WorkerProfileResponse response = workerService.updateWorkerServices(
                userId,
                List.of(subServiceId.toString()),
                "560001,560002"
        );

        assertThat(response.getWorkerId()).isEqualTo(generatedWorkerId);
        assertThat(response.getWorkingPincodes()).isEqualTo("560001, 560002");
        assertThat(user.getRole()).isEqualTo(UserRole.WORKER);
        assertThat(savedWorker.get()).isNotNull();
        verify(workerServiceLinkRepository).deleteByWorkerId(generatedWorkerId);
        verify(workerServiceLinkRepository).save(any());
    }

    @Test
    void updateWorkerServices_unknownUserThrowsUserNotFoundException() {
        UUID missingUserId = UUID.randomUUID();
        when(workerRepository.findByUser_UserId(missingUserId)).thenReturn(Optional.empty());
        when(workerRepository.findById(missingUserId)).thenReturn(Optional.empty());
        when(userRepository.findById(missingUserId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> workerService.updateWorkerServices(missingUserId, List.of(), "560001"))
                .isInstanceOf(UserNotFoundException.class);
    }

    @Test
    void toggleOnlineStatus_whenWorkerMissing_throwsKycRequiredResourceNotFound() {
        UUID userId = UUID.randomUUID();
        when(workerRepository.findByUser_UserId(userId)).thenReturn(Optional.empty());
        when(workerRepository.findById(userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> workerService.toggleOnlineStatus(userId, true, 12.97, 77.59))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessage("Worker profile not found. Please complete KYC registration.");
    }

    @Test
    void toggleOnlineStatus_whenWorkerExistsAndAutoVerifyEnabled_verifiesAndGoesOnline() {
        UUID userId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        ReflectionTestUtils.setField(workerService, "autoVerifyWorker", true);

        Worker worker = Worker.builder()
                .workerId(workerId)
                .user(User.builder().userId(userId).role(UserRole.WORKER).build())
                .isVerified(false)
                .isOnline(false)
                .workingPincodes("560001")
                .build();

        when(workerRepository.findByUser_UserId(userId)).thenReturn(Optional.of(worker));
        when(workerRepository.save(any(Worker.class))).thenAnswer(inv -> inv.getArgument(0));
        when(workerServiceLinkRepository.findById_WorkerId(workerId)).thenReturn(List.of(com.homeease.backend.model.entity.WorkerServiceLink.builder().build())); // an eligible partner offers a service

        WorkerProfileResponse response = workerService.toggleOnlineStatus(userId, true, 12.9716, 77.5946);

        assertThat(worker.getIsVerified()).isTrue();
        assertThat(worker.getIsOnline()).isTrue();
        assertThat(response.getIsOnline()).isTrue();
        verify(presenceService).registerPresence(workerId, 12.9716, 77.5946, "560001", "ALIVE");
    }

    @Test
    void ensureWorkerProfileExists_preservesAdminRoleWhenInitializingWorkerProfile() {
        UUID adminUserId = UUID.randomUUID();
        User admin = User.builder()
                .userId(adminUserId)
                .role(UserRole.ADMIN)
                .build();

        when(workerRepository.findByUser_UserId(adminUserId)).thenReturn(Optional.empty());
        when(workerRepository.findById(adminUserId)).thenReturn(Optional.empty());
        when(userRepository.findById(adminUserId)).thenReturn(Optional.of(admin));
        when(workerRepository.save(any(Worker.class))).thenAnswer(inv -> {
            Worker w = inv.getArgument(0);
            w.setWorkerId(UUID.randomUUID());
            return w;
        });

        Worker created = workerService.ensureWorkerProfileExists(adminUserId);

        assertThat(created.getWorkerId()).isNotNull();
        assertThat(admin.getRole()).isEqualTo(UserRole.ADMIN);
    }
}
