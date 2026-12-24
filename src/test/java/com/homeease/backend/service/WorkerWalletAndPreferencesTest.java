package com.homeease.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homeease.backend.dto.WorkerDto.*;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.*;
import com.homeease.backend.repository.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class WorkerWalletAndPreferencesTest {

    @Test
    void walletSummary_computesRealAvailablePendingAndWithdrawn_withoutDummyValues() {
        UUID userId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        Worker worker = Worker.builder()
                .workerId(workerId)
                .user(User.builder().userId(userId).fullName("Ramesh").build())
                .bankAccountNo("123456789012")
                .bankIfsc("HDFC0001234")
                .build();

        WorkerRepository workerRepo = mock(WorkerRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);
        LedgerAccountRepository ledgerAccountRepo = mock(LedgerAccountRepository.class);
        WorkerPayoutBatchRepository payoutBatchRepo = mock(WorkerPayoutBatchRepository.class);
        LedgerService ledgerService = mock(LedgerService.class);
        NotificationRepository notificationRepo = mock(NotificationRepository.class);
        ReviewRepository reviewRepo = mock(ReviewRepository.class);
        WorkerSupportTicketRepository supportRepo = mock(WorkerSupportTicketRepository.class);

        when(workerRepo.findByUser_UserId(userId)).thenReturn(Optional.of(worker));
        when(paymentRepo.findByBooking_Worker_WorkerIdAndStatus(workerId, TransactionState.SUCCESS)).thenReturn(List.of(
                Payment.builder()
                        .paymentId(UUID.randomUUID())
                        .grossAmount(new BigDecimal("1180.00"))
                        .platformCommissionAmount(new BigDecimal("200.00"))
                        .workerPayoutAmount(new BigDecimal("800.00"))
                        .status(TransactionState.SUCCESS)
                        .createdAt(Instant.now())
                        .build()
        ));
        when(bookingRepo.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(eq(workerId), any())).thenReturn(List.of(
                Booking.builder()
                        .bookingId(UUID.randomUUID())
                        .status(BookingStage.IN_PROGRESS)
                        .workerPayoutSnapshot(new BigDecimal("450.00"))
                        .build()
        ));
        when(payoutBatchRepo.findByWorker_WorkerIdOrderByCreatedAtDesc(workerId)).thenReturn(List.of(
                WorkerPayoutBatch.builder()
                        .batchId(UUID.randomUUID())
                        .amount(new BigDecimal("300.00"))
                        .status(PayoutStatus.INITIATED)
                        .createdAt(Instant.now())
                        .build()
        ));
        when(ledgerAccountRepo.findByAccountTypeAndEntityId(LedgerAccountType.LIABILITY_WORKER_PAYABLE, workerId))
                .thenReturn(Optional.of(LedgerAccount.builder().balance(new BigDecimal("500.00")).build()));

        WorkerWalletAndSupportService service = new WorkerWalletAndSupportService(
                workerRepo, paymentRepo, bookingRepo, ledgerAccountRepo,
                payoutBatchRepo, ledgerService, notificationRepo, reviewRepo, supportRepo);

        WalletSummaryResponse summary = service.getWalletSummary(userId);
        assertThat(summary.getAvailableBalance()).isEqualByComparingTo("500.00");
        assertThat(summary.getPendingEarnings()).isEqualByComparingTo("450.00");
        assertThat(summary.getWithdrawnAmount()).isEqualByComparingTo("300.00");
        assertThat(summary.getTotalEarnings()).isEqualByComparingTo("1180.00");
        assertThat(summary.getCompletedBookingsCount()).isEqualTo(1);
        assertThat(summary.getPayoutsEnabled()).isFalse();
        assertThat(summary.getBankAccountNo()).isEqualTo("••••9012");
    }

    @Test
    void withdrawalReleaseLockRejectsBeforeAnyLedgerOrRepositoryAccess() {
        WorkerRepository workerRepo = mock(WorkerRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);
        LedgerAccountRepository ledgerAccountRepo = mock(LedgerAccountRepository.class);
        WorkerPayoutBatchRepository payoutBatchRepo = mock(WorkerPayoutBatchRepository.class);
        LedgerService ledgerService = mock(LedgerService.class);
        WorkerWalletAndSupportService service = new WorkerWalletAndSupportService(
                workerRepo, paymentRepo, bookingRepo, ledgerAccountRepo,
                payoutBatchRepo, ledgerService, mock(NotificationRepository.class),
                mock(ReviewRepository.class), mock(WorkerSupportTicketRepository.class));

        var req = WalletWithdrawRequest.builder()
                .amount(new BigDecimal("250.00")).idempotencyKey("withdraw-1").build();
        for (int retry = 0; retry < 2; retry++) {
            assertThatThrownBy(() -> service.requestWithdrawal(UUID.randomUUID(), req))
                    .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class,
                            e -> assertThat(e.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));
        }
        org.mockito.Mockito.verifyNoInteractions(workerRepo, paymentRepo, bookingRepo,
                ledgerAccountRepo, payoutBatchRepo, ledgerService);
    }

    @Test
    void preferencesAndEarnings_persistLanguageAndCompute7DayBreakdown() {
        UUID userId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        Worker worker = Worker.builder().workerId(workerId).preferredLanguage("en").build();

        WorkerRepository workerRepo = mock(WorkerRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);
        LedgerAccountRepository ledgerAccountRepo = mock(LedgerAccountRepository.class);
        WorkerPayoutBatchRepository payoutBatchRepo = mock(WorkerPayoutBatchRepository.class);
        LedgerService ledgerService = mock(LedgerService.class);
        NotificationRepository notificationRepo = mock(NotificationRepository.class);
        ReviewRepository reviewRepo = mock(ReviewRepository.class);
        WorkerSupportTicketRepository supportRepo = mock(WorkerSupportTicketRepository.class);

        when(workerRepo.findByUser_UserId(userId)).thenReturn(Optional.of(worker));

        WorkerWalletAndSupportService walletService = new WorkerWalletAndSupportService(
                workerRepo, paymentRepo, bookingRepo, ledgerAccountRepo,
                payoutBatchRepo, ledgerService, notificationRepo, reviewRepo, supportRepo);

        WorkerPreferencesDto updated = walletService.updatePreferences(userId, WorkerPreferencesDto.builder()
                .preferredLanguage("te")
                .soundAlertsEnabled(false)
                .build());
        assertThat(updated.getPreferredLanguage()).isEqualTo("te");
        assertThat(updated.getSoundAlertsEnabled()).isFalse();
        assertThat(worker.getPreferredLanguage()).isEqualTo("te");

        UserRepository userRepo = mock(UserRepository.class);
        SubServiceRepository subRepo = mock(SubServiceRepository.class);
        WorkerServiceLinkRepository linkRepo = mock(WorkerServiceLinkRepository.class);
        @SuppressWarnings("unchecked")
        RedisTemplate<String, String> redis = mock(RedisTemplate.class);
        WorkerPresenceService presence = mock(WorkerPresenceService.class);

        WorkerService workerService = new WorkerService(
                workerRepo, userRepo, subRepo, linkRepo, paymentRepo, reviewRepo, redis, presence);
        ReflectionTestUtils.setField(workerService, "bookingRepository", bookingRepo);
        ReflectionTestUtils.setField(workerService, "ledgerAccountRepository", ledgerAccountRepo);
        ReflectionTestUtils.setField(workerService, "payoutBatchRepository", payoutBatchRepo);

        when(paymentRepo.findByBooking_Worker_WorkerIdAndStatus(workerId, TransactionState.SUCCESS)).thenReturn(List.of(
                Payment.builder()
                        .grossAmount(new BigDecimal("1000.00"))
                        .platformCommissionAmount(new BigDecimal("200.00"))
                        .workerPayoutAmount(new BigDecimal("800.00"))
                        .status(TransactionState.SUCCESS)
                        .createdAt(Instant.now())
                        .build()
        ));
        when(bookingRepo.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(eq(workerId), any())).thenReturn(List.of());
        when(payoutBatchRepo.findByWorker_WorkerIdOrderByCreatedAtDesc(workerId)).thenReturn(List.of());
        when(ledgerAccountRepo.findByAccountTypeAndEntityId(LedgerAccountType.LIABILITY_WORKER_PAYABLE, workerId))
                .thenReturn(Optional.of(LedgerAccount.builder().balance(new BigDecimal("800.00")).build()));

        EarningsResponse earnings = workerService.getWorkerEarnings(userId);
        assertThat(earnings.getTodayNetPayout()).isEqualByComparingTo("800.00");
        assertThat(earnings.getTodayJobsCount()).isEqualTo(1);
        assertThat(earnings.getDailyBreakdown()).hasSize(7);
    }
}
