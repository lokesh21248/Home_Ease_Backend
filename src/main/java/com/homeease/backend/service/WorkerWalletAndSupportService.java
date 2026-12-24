package com.homeease.backend.service;

import com.homeease.backend.dto.WorkerDto.*;
import com.homeease.backend.exception.ResourceNotFoundException;
import com.homeease.backend.model.entity.*;
import com.homeease.backend.model.enums.LedgerAccountType;
import com.homeease.backend.model.enums.PayoutStatus;
import com.homeease.backend.model.enums.TransactionState;
import com.homeease.backend.repository.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

@Service
public class WorkerWalletAndSupportService {

    private static final Logger logger = LoggerFactory.getLogger(WorkerWalletAndSupportService.class);
    private static final BigDecimal MIN_WITHDRAWAL_AMOUNT = new BigDecimal("100.00");

    private final WorkerRepository workerRepository;
    private final PaymentRepository paymentRepository;
    private final BookingRepository bookingRepository;
    private final LedgerAccountRepository ledgerAccountRepository;
    private final WorkerPayoutBatchRepository payoutBatchRepository;
    private final LedgerService ledgerService;
    private final NotificationRepository notificationRepository;
    private final ReviewRepository reviewRepository;
    private final WorkerSupportTicketRepository supportTicketRepository;

    public WorkerWalletAndSupportService(
            WorkerRepository workerRepository,
            PaymentRepository paymentRepository,
            BookingRepository bookingRepository,
            LedgerAccountRepository ledgerAccountRepository,
            WorkerPayoutBatchRepository payoutBatchRepository,
            LedgerService ledgerService,
            NotificationRepository notificationRepository,
            ReviewRepository reviewRepository,
            WorkerSupportTicketRepository supportTicketRepository) {
        this.workerRepository = workerRepository;
        this.paymentRepository = paymentRepository;
        this.bookingRepository = bookingRepository;
        this.ledgerAccountRepository = ledgerAccountRepository;
        this.payoutBatchRepository = payoutBatchRepository;
        this.ledgerService = ledgerService;
        this.notificationRepository = notificationRepository;
        this.reviewRepository = reviewRepository;
        this.supportTicketRepository = supportTicketRepository;
    }

    private Worker resolveWorker(UUID userId) {
        return workerRepository.findByUser_UserId(userId)
                .or(() -> workerRepository.findById(userId))
                .orElseThrow(() -> new ResourceNotFoundException("Worker profile not found"));
    }

    @Transactional(readOnly = true)
    public WalletSummaryResponse getWalletSummary(UUID userId) {
        Worker worker = resolveWorker(userId);
        List<Payment> payments = paymentRepository
                .findByBooking_Worker_WorkerIdAndStatus(worker.getWorkerId(), TransactionState.SUCCESS);

        BigDecimal totalGross = BigDecimal.ZERO;
        BigDecimal totalCommission = BigDecimal.ZERO;
        for (Payment p : payments) {
            if (p.getGrossAmount() != null) totalGross = totalGross.add(p.getGrossAmount());
            if (p.getPlatformCommissionAmount() != null) totalCommission = totalCommission.add(p.getPlatformCommissionAmount());
        }

        BigDecimal pendingEarnings = computePendingEarnings(worker.getWorkerId());
        BigDecimal withdrawnAmount = computeWithdrawnAmount(worker.getWorkerId());
        BigDecimal availableBalance = ledgerAccountRepository
                .findByAccountTypeAndEntityId(LedgerAccountType.LIABILITY_WORKER_PAYABLE, worker.getWorkerId())
                .map(LedgerAccount::getBalance)
                .orElse(BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP);

        boolean payoutsEnabled = worker.getBankAccountNo() != null && !worker.getBankAccountNo().isBlank()
                && worker.getBankIfsc() != null && !worker.getBankIfsc().isBlank();

        return WalletSummaryResponse.builder()
                .workerId(worker.getWorkerId())
                .availableBalance(availableBalance)
                .pendingEarnings(pendingEarnings.setScale(2, RoundingMode.HALF_UP))
                .withdrawnAmount(withdrawnAmount.setScale(2, RoundingMode.HALF_UP))
                .totalEarnings(totalGross.setScale(2, RoundingMode.HALF_UP))
                .totalCommissionPaid(totalCommission.setScale(2, RoundingMode.HALF_UP))
                .completedBookingsCount(payments.size())
                .currency("INR")
                .bankAccountNo(maskBankAccount(worker.getBankAccountNo()))
                .bankIfsc(worker.getBankIfsc())
                .payoutsEnabled(payoutsEnabled)
                .minWithdrawalAmount(MIN_WITHDRAWAL_AMOUNT)
                .build();
    }

    @Transactional(readOnly = true)
    public List<WalletTransactionItem> getWalletTransactions(UUID userId) {
        Worker worker = resolveWorker(userId);
        List<WalletTransactionItem> items = new ArrayList<>();

        List<Payment> payments = paymentRepository
                .findByWorkerAndStatusWithDetails(worker.getWorkerId(), TransactionState.SUCCESS);
        for (Payment p : payments) {
            Booking b = p.getBooking();
            String serviceName = (b != null && b.getService() != null && b.getService().getName() != null)
                    ? b.getService().getName()
                    : "Service Booking";
            items.add(WalletTransactionItem.builder()
                    .id("pay-" + p.getPaymentId())
                    .title(serviceName + " Payout")
                    .description(b != null && b.getServicePincode() != null ? "Pincode " + b.getServicePincode() : "Settled booking earnings")
                    .amount(p.getWorkerPayoutAmount() != null ? p.getWorkerPayoutAmount() : BigDecimal.ZERO)
                    .grossAmount(p.getGrossAmount())
                    .commissionAmount(p.getPlatformCommissionAmount())
                    .type("credit")
                    .status("COMPLETED")
                    .referenceId(p.getTransactionRef())
                    .bookingId(b != null ? b.getBookingId() : null)
                    .paymentMethod(b != null && b.getPaymentMethod() != null ? b.getPaymentMethod().name() : "ONLINE")
                    .timestamp(p.getCreatedAt())
                    .build());
        }

        List<WorkerPayoutBatch> payouts = payoutBatchRepository.findByWorker_WorkerIdOrderByCreatedAtDesc(worker.getWorkerId());
        for (WorkerPayoutBatch batch : payouts) {
            String maskedAcct = maskBankAccount(batch.getBankAccountNo() != null ? batch.getBankAccountNo() : worker.getBankAccountNo());
            items.add(WalletTransactionItem.builder()
                    .id("payout-" + batch.getBatchId())
                    .title(maskedAcct != null ? "Bank Transfer (" + maskedAcct + ")" : "Bank Withdrawal")
                    .description("Status: " + batch.getStatus().name())
                    .amount(batch.getAmount())
                    .type("payout")
                    .status(batch.getStatus().name())
                    .referenceId(batch.getRazorpayPayoutId() != null ? batch.getRazorpayPayoutId() : batch.getBatchId().toString())
                    .batchId(batch.getBatchId())
                    .paymentMethod(batch.getPayoutMethod() != null ? batch.getPayoutMethod() : "IMPS")
                    .failureReason(batch.getFailureReason())
                    .timestamp(batch.getCreatedAt())
                    .build());
        }

        items.sort((a, b) -> {
            if (a.getTimestamp() == null && b.getTimestamp() == null) return 0;
            if (a.getTimestamp() == null) return 1;
            if (b.getTimestamp() == null) return -1;
            return b.getTimestamp().compareTo(a.getTimestamp());
        });
        return items;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WalletWithdrawResponse requestWithdrawal(UUID userId, WalletWithdrawRequest req) {
        Worker worker = resolveWorker(userId);
        if (worker.getBankAccountNo() == null || worker.getBankAccountNo().isBlank()
                || worker.getBankIfsc() == null || worker.getBankIfsc().isBlank()) {
            throw new IllegalStateException("BANK_DETAILS_REQUIRED: Add your bank account and IFSC code before requesting a withdrawal.");
        }

        if (req == null || req.getAmount() == null) {
            throw new IllegalArgumentException("Withdrawal amount is required.");
        }
        BigDecimal amount = req.getAmount().setScale(2, RoundingMode.HALF_UP);
        if (amount.compareTo(MIN_WITHDRAWAL_AMOUNT) < 0) {
            throw new IllegalArgumentException("Minimum withdrawal amount is Rs. " + MIN_WITHDRAWAL_AMOUNT);
        }

        String idempotencyKey = (req.getIdempotencyKey() != null && !req.getIdempotencyKey().isBlank())
                ? req.getIdempotencyKey().trim()
                : "worker-withdraw-" + worker.getWorkerId() + "-" + UUID.randomUUID();

        if (idempotencyKey.length() > 128) {
            throw new IllegalArgumentException("Withdrawal idempotency key is too long.");
        }
        Optional<WorkerPayoutBatch> existing = payoutBatchRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            WorkerPayoutBatch batch = existing.get();
            // A retry must identify the same worker and exact normalized amount.
            // Do not expose another worker's payout or debit the ledger again.
            if (batch.getWorker() == null || !worker.getWorkerId().equals(batch.getWorker().getWorkerId())
                    || batch.getAmount() == null || amount.compareTo(batch.getAmount()) != 0) {
                throw new IllegalArgumentException("Withdrawal idempotency key conflicts with an existing request.");
            }
            BigDecimal currentBal = ledgerAccountRepository
                    .findByAccountTypeAndEntityId(LedgerAccountType.LIABILITY_WORKER_PAYABLE, worker.getWorkerId())
                    .map(LedgerAccount::getBalance)
                    .orElse(BigDecimal.ZERO)
                    .setScale(2, RoundingMode.HALF_UP);
            return buildWithdrawResponse(batch, currentBal, "Withdrawal request already recorded.");
        }

        ledgerService.recordWorkerPayout(worker, amount, idempotencyKey);

        WorkerPayoutBatch batch = payoutBatchRepository.save(WorkerPayoutBatch.builder()
                .idempotencyKey(idempotencyKey)
                .worker(worker)
                .amount(amount)
                .status(PayoutStatus.INITIATED)
                .bankAccountNo(worker.getBankAccountNo())
                .bankIfsc(worker.getBankIfsc())
                .payoutMethod("IMPS")
                .requestedByUserId(userId)
                .build());

        BigDecimal remainingBal = ledgerAccountRepository
                .findByAccountTypeAndEntityId(LedgerAccountType.LIABILITY_WORKER_PAYABLE, worker.getWorkerId())
                .map(LedgerAccount::getBalance)
                .orElse(BigDecimal.ZERO)
                .setScale(2, RoundingMode.HALF_UP);

        logger.info("[Wallet] Worker {} initiated withdrawal batch {} for INR {}", worker.getWorkerId(), batch.getBatchId(), amount);
        return buildWithdrawResponse(batch, remainingBal, "Withdrawal request submitted and queued for bank transfer.");
    }

    @Transactional(readOnly = true)
    public List<WorkerNotificationDto> getWorkerNotifications(UUID userId) {
        Worker worker = resolveWorker(userId);
        UUID ownerUserId = worker.getUser() != null ? worker.getUser().getUserId() : userId;
        List<Notification> rows = notificationRepository
                .findByWorker_WorkerIdOrUser_UserIdOrderByCreatedAtDesc(worker.getWorkerId(), ownerUserId);
        List<WorkerNotificationDto> dtos = new ArrayList<>();
        for (Notification n : rows) {
            dtos.add(WorkerNotificationDto.builder()
                    .id(n.getNotificationId())
                    .title(n.getTitle())
                    .body(n.getMessage())
                    .type(n.getType() != null ? n.getType().toLowerCase(Locale.ROOT) : "system")
                    .isRead(Boolean.TRUE.equals(n.getIsRead()))
                    .timestamp(n.getCreatedAt())
                    .build());
        }
        return dtos;
    }

    @Transactional
    public void markNotificationRead(UUID userId, UUID notificationId) {
        Worker worker = resolveWorker(userId);
        UUID ownerUserId = worker.getUser() != null ? worker.getUser().getUserId() : userId;
        Notification n = notificationRepository.findById(notificationId)
                .orElseThrow(() -> new ResourceNotFoundException("Notification not found"));
        boolean belongsToWorker = (n.getWorker() != null && worker.getWorkerId().equals(n.getWorker().getWorkerId()))
                || (n.getUser() != null && ownerUserId.equals(n.getUser().getUserId()));
        if (!belongsToWorker) {
            throw new SecurityException("Not authorized to update this notification");
        }
        n.setIsRead(true);
        notificationRepository.save(n);
    }

    @Transactional
    public int markAllNotificationsRead(UUID userId) {
        Worker worker = resolveWorker(userId);
        UUID ownerUserId = worker.getUser() != null ? worker.getUser().getUserId() : userId;
        List<Notification> rows = notificationRepository
                .findByWorker_WorkerIdOrUser_UserIdOrderByCreatedAtDesc(worker.getWorkerId(), ownerUserId);
        int updated = 0;
        for (Notification n : rows) {
            if (!Boolean.TRUE.equals(n.getIsRead())) {
                n.setIsRead(true);
                updated++;
            }
        }
        if (updated > 0) {
            notificationRepository.saveAll(rows);
        }
        return updated;
    }

    @Transactional(readOnly = true)
    public WorkerPreferencesDto getPreferences(UUID userId) {
        Worker worker = resolveWorker(userId);
        return WorkerPreferencesDto.builder()
                .preferredLanguage(worker.getPreferredLanguage() != null ? worker.getPreferredLanguage() : "en")
                .pushNotificationsEnabled(worker.getPushNotificationsEnabled() == null || worker.getPushNotificationsEnabled())
                .soundAlertsEnabled(worker.getSoundAlertsEnabled() == null || worker.getSoundAlertsEnabled())
                .smsUpdatesEnabled(worker.getSmsUpdatesEnabled() == null || worker.getSmsUpdatesEnabled())
                .build();
    }

    @Transactional
    public WorkerPreferencesDto updatePreferences(UUID userId, WorkerPreferencesDto req) {
        Worker worker = resolveWorker(userId);
        if (req != null) {
            if (req.getPreferredLanguage() != null && !req.getPreferredLanguage().isBlank()) {
                String lang = req.getPreferredLanguage().trim().toLowerCase(Locale.ROOT);
                if (!lang.equals("en") && !lang.equals("te")) {
                    lang = "en";
                }
                worker.setPreferredLanguage(lang);
            }
            if (req.getPushNotificationsEnabled() != null) {
                worker.setPushNotificationsEnabled(req.getPushNotificationsEnabled());
            }
            if (req.getSoundAlertsEnabled() != null) {
                worker.setSoundAlertsEnabled(req.getSoundAlertsEnabled());
            }
            if (req.getSmsUpdatesEnabled() != null) {
                worker.setSmsUpdatesEnabled(req.getSmsUpdatesEnabled());
            }
            workerRepository.save(worker);
        }
        return getPreferences(userId);
    }

    @Transactional(readOnly = true)
    public WorkerReviewsResponse getWorkerReviews(UUID userId) {
        Worker worker = resolveWorker(userId);
        List<Review> raw = reviewRepository.findByWorker_WorkerId(worker.getWorkerId());
        raw.sort((a, b) -> {
            if (a.getCreatedAt() == null && b.getCreatedAt() == null) return 0;
            if (a.getCreatedAt() == null) return 1;
            if (b.getCreatedAt() == null) return -1;
            return b.getCreatedAt().compareTo(a.getCreatedAt());
        });

        int[] counts = new int[6];
        double sum = 0;
        List<WorkerReviewItemDto> items = new ArrayList<>();
        for (Review r : raw) {
            int rating = r.getRating() != null ? Math.min(5, Math.max(1, r.getRating())) : 5;
            counts[rating]++;
            sum += rating;
            Booking b = r.getBooking();
            String serviceName = (b != null && b.getService() != null) ? b.getService().getName() : null;
            String customerName = (r.getUser() != null && r.getUser().getFullName() != null)
                    ? r.getUser().getFullName()
                    : "Customer";
            items.add(WorkerReviewItemDto.builder()
                    .id(r.getReviewId())
                    .bookingId(b != null ? b.getBookingId() : null)
                    .customerName(customerName)
                    .rating(rating)
                    .comment(r.getComment())
                    .serviceName(serviceName)
                    .createdAt(r.getCreatedAt())
                    .build());
        }

        int total = raw.size();
        double avg = total == 0 ? 5.0 : Math.round((sum / total) * 10.0) / 10.0;
        List<RatingDistributionItem> dist = new ArrayList<>();
        for (int star = 5; star >= 1; star--) {
            int pct = total == 0 ? 0 : (int) Math.round((counts[star] * 100.0) / total);
            dist.add(RatingDistributionItem.builder()
                    .stars(star)
                    .count(counts[star])
                    .percentage(pct)
                    .build());
        }

        return WorkerReviewsResponse.builder()
                .overallRating(avg)
                .totalReviews(total)
                .starDistribution(dist)
                .reviews(items)
                .build();
    }

    @Transactional
    public SupportTicketResponse createSupportTicket(UUID userId, CreateSupportTicketRequest req) {
        Worker worker = resolveWorker(userId);
        WorkerSupportTicket saved = supportTicketRepository.save(WorkerSupportTicket.builder()
                .worker(worker)
                .userId(userId)
                .bookingId(req.getBookingId())
                .category(req.getCategory() != null && !req.getCategory().isBlank() ? req.getCategory().trim().toUpperCase(Locale.ROOT) : "GENERAL")
                .subject(req.getSubject().trim())
                .message(req.getMessage().trim())
                .status("OPEN")
                .build());
        return mapTicket(saved);
    }

    @Transactional(readOnly = true)
    public List<SupportTicketResponse> getSupportTickets(UUID userId) {
        Worker worker = resolveWorker(userId);
        return supportTicketRepository.findByWorker_WorkerIdOrderByCreatedAtDesc(worker.getWorkerId())
                .stream()
                .map(this::mapTicket)
                .toList();
    }

    private SupportTicketResponse mapTicket(WorkerSupportTicket t) {
        return SupportTicketResponse.builder()
                .ticketId(t.getTicketId())
                .bookingId(t.getBookingId())
                .category(t.getCategory())
                .subject(t.getSubject())
                .message(t.getMessage())
                .status(t.getStatus())
                .createdAt(t.getCreatedAt())
                .build();
    }

    private BigDecimal computePendingEarnings(UUID workerId) {
        List<Booking> activeBookings = bookingRepository.findByWorker_WorkerIdAndStatusInOrderByScheduledAtAsc(
                workerId,
                List.of(
                        com.homeease.backend.model.enums.BookingStage.ACCEPTED,
                        com.homeease.backend.model.enums.BookingStage.ON_THE_WAY,
                        com.homeease.backend.model.enums.BookingStage.ARRIVED,
                        com.homeease.backend.model.enums.BookingStage.IN_PROGRESS
                ));
        BigDecimal total = BigDecimal.ZERO;
        for (Booking b : activeBookings) {
            if (b.getWorkerPayoutSnapshot() != null) {
                total = total.add(b.getWorkerPayoutSnapshot());
            } else if (b.getTotalAmount() != null) {
                total = total.add(b.getTotalAmount().multiply(new BigDecimal("0.80")));
            }
        }
        return total;
    }

    private BigDecimal computeWithdrawnAmount(UUID workerId) {
        BigDecimal sum = BigDecimal.ZERO;
        for (WorkerPayoutBatch b : payoutBatchRepository.findByWorker_WorkerIdOrderByCreatedAtDesc(workerId)) {
            if (b.getStatus() != PayoutStatus.FAILED
                    && b.getStatus() != PayoutStatus.REVERSED
                    && b.getAmount() != null) {
                sum = sum.add(b.getAmount());
            }
        }
        return sum;
    }

    private WalletWithdrawResponse buildWithdrawResponse(WorkerPayoutBatch batch, BigDecimal remainingBal, String msg) {
        return WalletWithdrawResponse.builder()
                .batchId(batch.getBatchId())
                .amount(batch.getAmount())
                .availableBalanceAfter(remainingBal)
                .status(batch.getStatus().name())
                .idempotencyKey(batch.getIdempotencyKey())
                .bankAccountNo(maskBankAccount(batch.getBankAccountNo()))
                .bankIfsc(batch.getBankIfsc())
                .payoutMethod(batch.getPayoutMethod())
                .referenceId(batch.getRazorpayPayoutId() != null ? batch.getRazorpayPayoutId() : batch.getBatchId().toString())
                .message(msg)
                .createdAt(batch.getCreatedAt())
                .build();
    }

    private static String maskBankAccount(String accountNo) {
        if (accountNo == null || accountNo.isBlank()) return null;
        String trimmed = accountNo.trim();
        if (trimmed.length() <= 4) return trimmed;
        return "••••" + trimmed.substring(trimmed.length() - 4);
    }
}
