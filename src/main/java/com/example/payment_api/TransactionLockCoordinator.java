package com.example.payment_api;

import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Canonical pessimistic-write lock coordinator.
 * Every mutating flow acquires InnoDB row locks in one global order:
 * 1. MasterTransaction -> 2. PaymentSplit -> 3. PaymentSplitAllocation
 * -> 4. SplitSession -> 5. PaymentAttempt -> 6. Payment
 */
@Component
public class TransactionLockCoordinator {

    private final MasterTransactionRepository masterTransactionRepository;
    private final PaymentSplitRepository splitRepository;
    private final PaymentSplitAllocationRepository allocationRepository;
    private final SplitSessionRepository splitSessionRepository;
    private final PaymentAttemptRepository paymentAttemptRepository;
    private final PaymentRepository paymentRepository;

    public TransactionLockCoordinator(
            MasterTransactionRepository masterTransactionRepository,
            PaymentSplitRepository splitRepository,
            PaymentSplitAllocationRepository allocationRepository,
            SplitSessionRepository splitSessionRepository,
            PaymentAttemptRepository paymentAttemptRepository,
            PaymentRepository paymentRepository) {
        this.masterTransactionRepository = masterTransactionRepository;
        this.splitRepository = splitRepository;
        this.allocationRepository = allocationRepository;
        this.splitSessionRepository = splitSessionRepository;
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.paymentRepository = paymentRepository;
    }

    public LockedBundle acquireLocks(
            Long masterTransactionId,
            Long splitId,
            Long allocationId,
            Long splitSessionId,
            Long paymentId) {

        MasterTransaction master = masterTransactionId != null
                ? masterTransactionRepository.findByIdForUpdate(masterTransactionId).orElse(null)
                : null;

        PaymentSplit split = splitId != null
                ? splitRepository.findByIdForUpdate(splitId).orElse(null)
                : null;

        PaymentSplitAllocation allocation = (splitId != null && allocationId != null)
                ? allocationRepository.findByIdAndSplitIdForUpdate(allocationId, splitId).orElse(null)
                : null;

        SplitSession splitSession = splitSessionId != null
                ? splitSessionRepository.findByIdForUpdate(splitSessionId).orElse(null)
                : null;

        PaymentAttempt attempt = paymentId != null
                ? paymentAttemptRepository.findByPaymentIdForUpdate(paymentId).orElse(null)
                : null;

        Payment payment = paymentId != null
                ? paymentRepository.findByIdForUpdate(paymentId).orElse(null)
                : null;

        return new LockedBundle(master, split, allocation, splitSession, attempt, payment);
    }

    public LockedBundle acquireLocksForPayment(Long paymentId, Long splitSessionId) {
        PaymentAttempt preAttempt = paymentAttemptRepository.findByPaymentId(paymentId).orElse(null);
        PaymentSplitAllocation preAlloc = preAttempt == null
                ? allocationRepository.findByPaymentId(paymentId).orElse(null)
                : null;

        Long masterId = preAttempt != null ? preAttempt.getMasterTransactionId() : null;
        Long allocId = preAttempt != null ? preAttempt.getAllocationId() : (preAlloc != null ? preAlloc.getId() : null);
        Long splitId = preAlloc != null ? preAlloc.getSplitId() : null;

        if (masterId == null && splitId != null) {
            masterId = masterTransactionRepository.findBySplitId(splitId).map(MasterTransaction::getId).orElse(null);
        }
        if (splitId == null && masterId != null) {
            splitId = masterTransactionRepository.findById(masterId).map(MasterTransaction::getSplitId).orElse(null);
        }
        if (splitId == null && allocId != null) {
            splitId = allocationRepository.findById(allocId).map(PaymentSplitAllocation::getSplitId).orElse(null);
        }

        return acquireLocks(masterId, splitId, allocId, splitSessionId, paymentId);
    }

    public record LockedBundle(
            MasterTransaction master,
            PaymentSplit split,
            PaymentSplitAllocation allocation,
            SplitSession splitSession,
            PaymentAttempt attempt,
            Payment payment
    ) {
        public Optional<MasterTransaction> masterOpt() { return Optional.ofNullable(master); }
    }
}
