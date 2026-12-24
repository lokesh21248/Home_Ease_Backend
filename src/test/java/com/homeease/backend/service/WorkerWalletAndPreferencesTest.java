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
        assertThat(summary.getPayoutsEnabled()).isTrue();
        assertThat(summary.getBankAccountNo()).isEqualTo("••••9012");
    }

    @Test
    void requestWithdrawal_requiresBankDetailsAndRecordsIdempotentInitiatedBatch() {
        UUID userId = UUID.randomUUID();
        UUID workerId = UUID.randomUUID();
        Worker noBankWorker = Worker.builder().workerId(workerId).build();

        WorkerRepository workerRepo = mock(WorkerRepository.class);
        PaymentRepository paymentRepo = mock(PaymentRepository.class);
        BookingRepository bookingRepo = mock(BookingRepository.class);
        LedgerAccountRepository ledgerAccountRepo = mock(LedgerAccountRepository.class);
        WorkerPayoutBatchRepository payoutBatchRepo = mock(WorkerPayoutBatchRepository.class);
        LedgerService ledgerService = mock(LedgerService.class);
        NotificationRepository notificationRepo = mock(NotificationRepository.class);
        ReviewRepository reviewRepo = mock(ReviewRepository.class);
        WorkerSupportTicketRepository supportRepo = mock(WorkerSupportTicketRepository.class);

        WorkerWalletAndSupportService service = new WorkerWalletAndSupportService(
                workerRepo, paymentRepo, bookingRepo, ledgerAccountRepo,
                payoutBatchRepo, ledgerService, notificationRepo, reviewRepo, supportRepo);

        when(workerRepo.findByUser_UserId(userId)).thenReturn(Optional.of(noBankWorker));
        assertThatThrownBy(() -> service.requestWithdrawal(userId, WalletWithdrawRequest.builder()
                .amount(new BigDecimal("250.00")).idempotencyKey("k1").build()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BANK_DETAILS_REQUIRED");

        Worker verifiedWorker = Worker.builder()
                .workerId(workerId)
                .bankAccountNo("998877665544")
                .bankIfsc("SBIN0001122")
                .build();
        when(workerRepo.findByUser_UserId(userId)).thenReturn(Optional.of(verifiedWorker));
        when(payoutBatchRepo.findByIdempotencyKey("withdraw-1")).thenReturn(Optional.empty());
        when(payoutBatchRepo.save(any(WorkerPayoutBatch.class))).thenAnswer(inv -> {
            WorkerPayoutBatch b = inv.getArgument(0);
            b.setBatchId(UUID.randomUUID());
            return b;
        });
        when(ledgerAccountRepo.findByAccountTypeAndEntityId(LedgerAccountType.LIABILITY_WORKER_PAYABLE, workerId))
                .thenReturn(Optional.of(LedgerAccount.builder().balance(new BigDecimal("250.00")).build()));

        WalletWithdrawResponse resp = service.requestWithdrawal(userId, WalletWithdrawRequest.builder()
                .amount(new BigDecimal("250.00"))
                .idempotencyKey("withdraw-1")
                .build());

        verify(ledgerService).recordWorkerPayout(verifiedWorker, new BigDecimal("250.00"), "withdraw-1");
        assertThat(resp.getStatus()).isEqualTo("INITIATED");
        assertThat(resp.getAvailableBalanceAfter()).isEqualByComparingTo("250.00");
        assertThat(resp.getBankAccountNo()).isEqualTo("••••5544");

        WorkerPayoutBatch sameRequest = WorkerPayoutBatch.builder()
                .batchId(UUID.randomUUID()).worker(verifiedWorker).amount(new BigDecimal("250.00"))
                .status(PayoutStatus.INITIATED).bankAccountNo("998877665544").build();
        when(payoutBatchRepo.findByIdempotencyKey("withdraw-1")).thenReturn(Optional.of(sameRequest));
        assertThat(service.requestWithdrawal(userId, WalletWithdrawRequest.builder()
                .amount(new BigDecimal("250.00")).idempotencyKey("withdraw-1").build()).getStatus())
                .isEqualTo("INITIATED");
        assertThatThrownBy(() -> service.requestWithdrawal(userId, WalletWithdrawRequest.builder()
                .amount(new BigDecimal("251.00")).idempotencyKey("withdraw-1").build()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("conflicts");
        when(payoutBatchRepo.findByIdempotencyKey("withdraw-1")).thenReturn(Optional.of(
                WorkerPayoutBatch.builder().worker(Worker.builder().workerId(UUID.randomUUID()).build())
                        .amount(new BigDecimal("250.00")).status(PayoutStatus.INITIATED).build()));
        assertThatThrownBy(() -> service.requestWithdrawal(userId, WalletWithdrawRequest.builder()
                .amount(new BigDecimal("250.00")).idempotencyKey("withdraw-1").build()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("conflicts");
        assertThatThrownBy(() -> service.requestWithdrawal(userId, WalletWithdrawRequest.builder()
                .amount(new BigDecimal("250.00")).idempotencyKey("x".repeat(129)).build()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("too long");
        verify(ledgerService).recordWorkerPayout(verifiedWorker, new BigDecimal("250.00"), "withdraw-1");
        org.mockito.Mockito.verifyNoMoreInteractions(ledgerService);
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
