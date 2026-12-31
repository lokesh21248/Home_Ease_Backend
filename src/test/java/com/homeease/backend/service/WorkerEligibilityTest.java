package com.homeease.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.homeease.backend.exception.WorkerNotEligibleException;
import com.homeease.backend.model.entity.Worker;
import com.homeease.backend.model.entity.WorkerServiceLink;
import com.homeease.backend.repository.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;

/**
 * "Online" is the backend's decision. A partner is dispatch-eligible only when verified, not blocked, offering a
 * service, working in a PIN code and reporting a usable recent location - and the app is told exactly which of those
 * is missing.
 */
class WorkerEligibilityTest {

    private final Instant now = Instant.now();

    private Worker.WorkerBuilder eligibleWorker() {
        return Worker.builder().workerId(UUID.randomUUID()).isVerified(true).isOnline(false).kycStatus("APPROVED")
                .workingPincodes("500081,500032").currentLat(17.45).currentLng(78.38).lastLocationUpdatedAt(now);
    }

    private List<String> codes(WorkerEligibility e) {
        return e.missing().stream().map(WorkerEligibility.Requirement::code).toList();
    }

    @Test
    @DisplayName("a verified partner with services, pincodes and a fresh location is eligible")
    void everythingPresent_isEligible() {
        WorkerEligibility e = WorkerEligibility.evaluate(eligibleWorker().build(), true, true, now);
        assertThat(e.eligible()).isTrue();
        assertThat(e.missing()).isEmpty();
    }

    @Test
    @DisplayName("each missing requirement is reported on its own, with a message the partner can act on")
    void eachRequirement_isReportedExactly() {
        assertThat(codes(WorkerEligibility.evaluate(eligibleWorker().isVerified(false).kycStatus("PENDING").build(), true, true, now)))
                .containsExactly(WorkerEligibility.KYC_NOT_VERIFIED);
        assertThat(codes(WorkerEligibility.evaluate(eligibleWorker().build(), false, true, now)))
                .containsExactly(WorkerEligibility.NO_SERVICES);
        assertThat(codes(WorkerEligibility.evaluate(eligibleWorker().workingPincodes("  ").build(), true, true, now)))
                .containsExactly(WorkerEligibility.NO_WORKING_PINCODES);
        assertThat(codes(WorkerEligibility.evaluate(eligibleWorker().build(), true, false, now)))
                .containsExactly(WorkerEligibility.LOCATION_REQUIRED);
        assertThat(codes(WorkerEligibility.evaluate(eligibleWorker().blockedUntil(now.plusSeconds(3600)).build(), true, true, now)))
                .containsExactly(WorkerEligibility.ACCOUNT_BLOCKED);
        // a block that has expired no longer counts
        assertThat(WorkerEligibility.evaluate(eligibleWorker().blockedUntil(now.minusSeconds(5)).build(), true, true, now).eligible()).isTrue();
    }

    @Test
    @DisplayName("a brand-new account lists everything it still needs, KYC first")
    void newAccount_listsAllRequirements() {
        Worker fresh = Worker.builder().workerId(UUID.randomUUID()).isVerified(false).isOnline(false).kycStatus("NOT_UPLOADED").build();
        WorkerEligibility e = WorkerEligibility.evaluate(fresh, false, false, now);
        assertThat(e.eligible()).isFalse();
        assertThat(codes(e)).containsExactly(WorkerEligibility.KYC_NOT_VERIFIED, WorkerEligibility.NO_SERVICES,
                WorkerEligibility.NO_WORKING_PINCODES, WorkerEligibility.LOCATION_REQUIRED);
        assertThat(e.missing().get(0).message()).contains("KYC");
        assertThat(WorkerEligibility.evaluate(null, false, false, now).eligible()).isFalse();
    }

    // --------------------------------------------------------------------- the service applies it

    private WorkerRepository workers;
    private WorkerServiceLinkRepository links;
    private WorkerPresenceService presence;
    private WorkerService service;
    private final UUID userId = UUID.randomUUID();
    private Worker worker;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        workers = mock(WorkerRepository.class);
        links = mock(WorkerServiceLinkRepository.class);
        presence = mock(WorkerPresenceService.class);
        when(presence.isEnforced()).thenReturn(true);
        service = new WorkerService(workers, mock(UserRepository.class), mock(SubServiceRepository.class), links,
                mock(PaymentRepository.class), mock(ReviewRepository.class), mock(RedisTemplate.class), presence);
        worker = eligibleWorker().build();
        when(workers.findByUser_UserId(userId)).thenReturn(Optional.of(worker));
        when(workers.save(any(Worker.class))).thenAnswer(i -> i.getArgument(0));
    }

    @Test
    @DisplayName("going online is refused with the missing list when the partner offers no service or pincode, and they stay offline")
    void goingOnline_refusedWhenIneligible() {
        when(links.findById_WorkerId(worker.getWorkerId())).thenReturn(List.of());
        worker.setWorkingPincodes(null);

        assertThatThrownBy(() -> service.toggleOnlineStatus(userId, true, 17.45, 78.38))
                .isInstanceOfSatisfying(WorkerNotEligibleException.class, e ->
                        assertThat(codes(e.getEligibility()))
                                .containsExactly(WorkerEligibility.NO_SERVICES, WorkerEligibility.NO_WORKING_PINCODES));
        assertThat(worker.getIsOnline()).isFalse();
    }

    @Test
    @DisplayName("an eligible partner with a fresh fix goes online; going offline is always allowed")
    void goingOnline_andOffline() {
        when(links.findById_WorkerId(worker.getWorkerId())).thenReturn(List.of(WorkerServiceLink.builder().build()));
        service.toggleOnlineStatus(userId, true, 17.45, 78.38);
        assertThat(worker.getIsOnline()).isTrue();

        worker.setIsVerified(false); // even an unverified account can always switch itself off
        service.toggleOnlineStatus(userId, false, null, null);
        assertThat(worker.getIsOnline()).isFalse();
    }

    @Test
    @DisplayName("status: INELIGIBLE / OFFLINE / ONLINE_NOT_READY / ONLINE_READY follow the backend facts and the Redis heartbeat")
    void status_states() throws Exception {
        when(links.findById_WorkerId(worker.getWorkerId())).thenReturn(List.of(WorkerServiceLink.builder().build()));

        // eligible but offline
        assertThat(service.getEligibilityStatus(userId)).containsEntry("state", "OFFLINE").containsEntry("readyForBookings", false);

        // online, eligible, no heartbeat yet
        worker.setIsOnline(true);
        when(presence.isAlive(worker.getWorkerId())).thenReturn(false);
        assertThat(service.getEligibilityStatus(userId)).containsEntry("state", "ONLINE_NOT_READY").containsEntry("readyForBookings", false);

        // online with a live heartbeat: ready, and the remaining time is reported
        when(presence.isAlive(worker.getWorkerId())).thenReturn(true);
        when(presence.heartbeatRemainingSeconds(worker.getWorkerId())).thenReturn(22L);
        Map<String, Object> ready = service.getEligibilityStatus(userId);
        assertThat(ready).containsEntry("state", "ONLINE_READY").containsEntry("readyForBookings", true);
        assertThat((Map<String, Object>) ready.get("presence")).containsEntry("alive", true).containsEntry("ttlSeconds", 22L);

        // empty working pincodes now strictly block online eligibility
        worker.setWorkingPincodes("");
        Map<String, Object> missingPin = service.getEligibilityStatus(userId);
        assertThat(missingPin).containsEntry("state", "INELIGIBLE").containsEntry("readyForBookings", false);
        assertThat(missingPin.get("missingRequirements").toString()).contains(WorkerEligibility.NO_WORKING_PINCODES);

        // a stored "online" flag with a real missing requirement (no location) is NOT reported as ready
        worker.setCurrentLat(null);
        worker.setCurrentLng(null);
        worker.setLastLocationUpdatedAt(null);
        Map<String, Object> notReady = service.getEligibilityStatus(userId);
        assertThat(notReady).containsEntry("state", "INELIGIBLE").containsEntry("readyForBookings", false);
        assertThat(notReady.get("missingRequirements").toString()).contains(WorkerEligibility.LOCATION_REQUIRED);
    }

    @Test
    @DisplayName("status: an unknown account is INELIGIBLE and told to register")
    void status_unknownAccount() {
        when(workers.findByUser_UserId(UUID.fromString("00000000-0000-0000-0000-000000000009"))).thenReturn(Optional.empty());
        when(workers.findById(any())).thenReturn(Optional.empty());
        assertThat(service.getEligibilityStatus(UUID.fromString("00000000-0000-0000-0000-000000000009")))
                .containsEntry("state", "INELIGIBLE").containsEntry("online", false);
    }
}
