package com.example.payment_api;

import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class MasterTransactionService {

    private static final Logger log = LoggerFactory.getLogger(MasterTransactionService.class);
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    private static final DateTimeFormatter REF_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final Set<String> AUTHORIZED_ORG_ROLES = Set.of("OWNER", "ADMIN", "MANAGER");
    private static final Set<String> COLLECTED_ATTEMPT_STATUSES = Set.of("SUCCESS", "PARTIALLY_REFUNDED", "REFUNDED");
    private static final Set<String> OPEN_ATTEMPT_STATUSES = Set.of("INITIATED", "PENDING");
    private static final Set<String> TERMINAL_FINAL_STATUSES = Set.of("SUCCESS", "PARTIALLY_REFUNDED", "REFUNDED");

    private final MasterTransactionRepository masterRepository;
    private final PaymentAttemptRepository attemptRepository;
    private final PaymentRefundRepository refundRepository;
    private final LegacyReconciliationAuditRepository reconciliationAuditRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentSplitRepository splitRepository;
    private final PaymentSplitAllocationRepository allocationRepository;
    private final SplitSessionRepository splitSessionRepository;
    private final UserRepository userRepository;
    private final OrganizationRepository organizationRepository;
    private final BusinessMemberRepository businessMemberRepository;
    private final CurrentUserService currentUserService;
    private final TransactionLockCoordinator lockCoordinator;

    @Value("${app.admin.usernames:}")
    private String configuredAdminUsernames;

    public MasterTransactionService(
            MasterTransactionRepository masterRepository,
            PaymentAttemptRepository attemptRepository,
            PaymentRefundRepository refundRepository,
            LegacyReconciliationAuditRepository reconciliationAuditRepository,
            PaymentRepository paymentRepository,
            PaymentSplitRepository splitRepository,
            PaymentSplitAllocationRepository allocationRepository,
            SplitSessionRepository splitSessionRepository,
            UserRepository userRepository,
            OrganizationRepository organizationRepository,
            BusinessMemberRepository businessMemberRepository,
            CurrentUserService currentUserService,
            TransactionLockCoordinator lockCoordinator) {
        this.masterRepository = masterRepository;
        this.attemptRepository = attemptRepository;
        this.refundRepository = refundRepository;
        this.reconciliationAuditRepository = reconciliationAuditRepository;
        this.paymentRepository = paymentRepository;
        this.splitRepository = splitRepository;
        this.allocationRepository = allocationRepository;
        this.splitSessionRepository = splitSessionRepository;
        this.userRepository = userRepository;
        this.organizationRepository = organizationRepository;
        this.businessMemberRepository = businessMemberRepository;
        this.currentUserService = currentUserService;
        this.lockCoordinator = lockCoordinator;
    }

    // =========================================================================
    // 1. MASTER TRANSACTION CREATION, IDEMPOTENCY & SPLIT LINKING
    // =========================================================================

    @Transactional
    public MasterCreateResult createOrGetStandaloneMaster(
            BigDecimal billAmount,
            String currencyCode,
            String originalOrderRef,
            String idempotencyKey,
            String organizationId,
            Long branchId,
            String customerName,
            String customerEmail,
            String customerPhone) {

        if (billAmount == null || billAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Bill amount must be greater than zero.");
        }
        BigDecimal normalizedBill = billAmount.setScale(2, RoundingMode.HALF_UP);
        String normalizedCurrency = isBlank(currencyCode) ? "INR" : currencyCode.trim().toUpperCase(Locale.ROOT);
        String cleanOrderRef = trimToNull(originalOrderRef);
        String cleanIdemKey = trimToNull(idempotencyKey);

        OwnerScope scope = resolveAuthorizedScope(organizationId, branchId);

        // 1. Check idempotency key within tenant/user scope
        if (cleanIdemKey != null) {
            Optional<MasterTransaction> byIdem =
                    masterRepository.findByOwnerScopeKeyAndIdempotencyKey(scope.scopeKey(), cleanIdemKey);
            if (byIdem.isPresent()) {
                MasterTransaction existing = byIdem.get();
                validateSameBillAmount(existing, normalizedBill);
                return new MasterCreateResult(existing, false);
            }
        }

        // 2. Check originalOrderRef within tenant/user scope
        if (cleanOrderRef != null) {
            Optional<MasterTransaction> byOrderRef =
                    masterRepository.findByOwnerScopeKeyAndOriginalOrderRef(scope.scopeKey(), cleanOrderRef);
            if (byOrderRef.isPresent()) {
                MasterTransaction existing = byOrderRef.get();
                validateSameBillAmount(existing, normalizedBill);
                return new MasterCreateResult(existing, false);
            }
        }

        MasterTransaction master = new MasterTransaction();
        master.setMasterRef(generateMasterRef());
        master.setOwnerScopeKey(scope.scopeKey());
        master.setOriginalOrderRef(cleanOrderRef);
        master.setIdempotencyKey(cleanIdemKey);
        master.setTransactionMode(MasterTransaction.MODE_STANDALONE);
        master.setCreatedByUserId(scope.userId());
        master.setOrganizationId(scope.organizationId());
        master.setBranchId(scope.branchId());
        master.setOwnershipStatus(MasterTransaction.OWNERSHIP_ASSIGNED);
        master.setCustomerName(trimToNull(customerName));
        master.setCustomerEmail(trimToNull(customerEmail));
        master.setCustomerPhone(trimToNull(customerPhone));
        master.setBillAmount(normalizedBill);
        master.setCurrencyCode(normalizedCurrency);
        master.setPaidAmount(ZERO);
        master.setRefundedAmount(ZERO);
        master.setNetPaidAmount(ZERO);
        master.setRemainingAmount(normalizedBill);
        master.setOverpaidAmount(ZERO);
        master.setStatus("CREATED");
        master.setRecordSource("RUNTIME");

        try {
            MasterTransaction saved = masterRepository.saveAndFlush(master);
            return new MasterCreateResult(saved, true);
        } catch (DataIntegrityViolationException ex) {
            // Concurrent duplicate creation race recovery
            if (cleanIdemKey != null) {
                Optional<MasterTransaction> retry =
                        masterRepository.findByOwnerScopeKeyAndIdempotencyKey(scope.scopeKey(), cleanIdemKey);
                if (retry.isPresent()) {
                    validateSameBillAmount(retry.get(), normalizedBill);
                    return new MasterCreateResult(retry.get(), false);
                }
            }
            if (cleanOrderRef != null) {
                Optional<MasterTransaction> retry =
                        masterRepository.findByOwnerScopeKeyAndOriginalOrderRef(scope.scopeKey(), cleanOrderRef);
                if (retry.isPresent()) {
                    validateSameBillAmount(retry.get(), normalizedBill);
                    return new MasterCreateResult(retry.get(), false);
                }
            }
            throw ex;
        }
    }

    @Transactional
    public MasterTransaction ensureMasterForSplit(PaymentSplit split) {
        if (split == null || split.getId() == null) {
            throw new IllegalArgumentException("Split must be persisted before linking master transaction.");
        }
        Optional<MasterTransaction> existing = masterRepository.findBySplitIdForUpdate(split.getId());
        if (existing.isPresent()) {
            return existing.get();
        }

        String orgId = trimToNull(split.getOrganizationId());
        Long creatorId = split.getCreatedByUserId();
        String scopeKey;
        String ownershipStatus;
        if (orgId != null) {
            scopeKey = "ORG:" + orgId;
            ownershipStatus = MasterTransaction.OWNERSHIP_ASSIGNED;
        } else if (creatorId != null) {
            scopeKey = "USER:" + creatorId;
            ownershipStatus = MasterTransaction.OWNERSHIP_ASSIGNED;
        } else {
            scopeKey = "LEGACY:SPLIT:" + split.getId();
            ownershipStatus = MasterTransaction.OWNERSHIP_LEGACY_UNASSIGNED;
        }

        BigDecimal total = split.getTotalAmount() != null
                ? split.getTotalAmount().setScale(2, RoundingMode.HALF_UP)
                : ZERO;

        MasterTransaction master = new MasterTransaction();
        master.setMasterRef(generateMasterRef());
        master.setOwnerScopeKey(scopeKey);
        master.setOriginalOrderRef(trimToNull(split.getSplitReference()));
        master.setTransactionMode(MasterTransaction.MODE_SPLIT);
        master.setSplitId(split.getId());
        master.setCreatedByUserId(creatorId);
        master.setOrganizationId(orgId);
        master.setOwnershipStatus(ownershipStatus);
        master.setBillAmount(total);
        master.setCurrencyCode(isBlank(split.getCurrencyCode()) ? "INR" : split.getCurrencyCode().trim().toUpperCase(Locale.ROOT));
        master.setPaidAmount(ZERO);
        master.setRefundedAmount(ZERO);
        master.setNetPaidAmount(ZERO);
        master.setRemainingAmount(total);
        master.setOverpaidAmount(ZERO);
        master.setStatus("PAID".equalsIgnoreCase(split.getStatus()) ? "PAID" : "CREATED");
        master.setRecordSource("RUNTIME");
        master.setBusinessCreatedAt(split.getCreatedAt());

        try {
            return masterRepository.saveAndFlush(master);
        } catch (DataIntegrityViolationException ex) {
            return masterRepository.findBySplitIdForUpdate(split.getId()).orElseThrow(() -> ex);
        }
    }

    // =========================================================================
    // 2. ATTEMPT RESERVATION, RETRY LINEAGE & REGENERATION
    // =========================================================================

    @Transactional
    public AttemptReservation reserveAttempt(
            Long masterTransactionId,
            Long allocationId,
            String gatewayProvider,
            String paymentMethod,
            BigDecimal attemptAmount,
            String customerName,
            String merchantOrderRef,
            String transactionId,
            boolean reuseOpenPending,
            boolean supersedePriorPending,
            LocalDateTime expiresAt) {

        MasterTransaction preMaster = masterRepository.findById(masterTransactionId)
                .orElseThrow(() -> new IllegalArgumentException("Master transaction not found: " + masterTransactionId));
        authorizeMasterAccess(preMaster);

        Long splitId = preMaster.getSplitId();
        if (allocationId != null && splitId == null) {
            throw new IllegalArgumentException("Allocation ID provided for a standalone master transaction.");
        }

        TransactionLockCoordinator.LockedBundle locks = lockCoordinator.acquireLocks(
                masterTransactionId, splitId, allocationId, null, null);
        MasterTransaction master = locks.master();
        if (master == null) {
            throw new IllegalArgumentException("Master transaction not found: " + masterTransactionId);
        }

        if ("PAID".equalsIgnoreCase(master.getStatus()) || "OVERPAID".equalsIgnoreCase(master.getStatus())) {
            throw new IllegalStateException("Master transaction " + master.getMasterRef() + " is already settled (" + master.getStatus() + ").");
        }
        if ("REFUNDED".equalsIgnoreCase(master.getStatus())) {
            throw new IllegalStateException("Master transaction " + master.getMasterRef() + " is REFUNDED.");
        }

        PaymentSplitAllocation allocation = locks.allocation();
        if (allocationId != null) {
            if (allocation == null) {
                throw new IllegalArgumentException("Allocation #" + allocationId + " not found for split #" + splitId);
            }
            if ("SUCCESS".equalsIgnoreCase(allocation.getStatus())) {
                throw new IllegalStateException("Allocation #" + allocationId + " is already paid.");
            }
        }

        List<PaymentAttempt> existingScoped = allocationId != null
                ? attemptRepository.findByMasterTransactionIdAndAllocationIdAndStatusIn(masterId(master), allocationId, OPEN_ATTEMPT_STATUSES)
                : attemptRepository.findByMasterTransactionIdAndStatusIn(masterId(master), OPEN_ATTEMPT_STATUSES);

        // Reuse open PENDING attempt for double-click protection when requested
        if (reuseOpenPending) {
            for (PaymentAttempt open : existingScoped) {
                if ("PENDING".equalsIgnoreCase(open.getStatus())
                        && equalsIgnoreCase(open.getGatewayProvider(), gatewayProvider)) {
                    Payment existingPay = paymentRepository.findById(open.getPaymentId()).orElse(null);
                    if (existingPay != null && !isBlank(existingPay.getPaymentUrl())) {
                        return new AttemptReservation(master, open, existingPay, true);
                    }
                }
            }
        }

        // Supersede open attempts when explicitly regenerating or switching gateway
        if (supersedePriorPending) {
            for (PaymentAttempt open : existingScoped) {
                if ("PENDING".equalsIgnoreCase(open.getStatus()) || "INITIATED".equalsIgnoreCase(open.getStatus())) {
                    open.setStatus("SUPERSEDED");
                    open.setFailureReason("Superseded by newer payment attempt");
                    open.setCompletedAt(LocalDateTime.now());
                    attemptRepository.save(open);
                    expireSimulatorSessionsForAllocation(splitId, allocationId, open);
                }
            }
        }

        Long parentAttemptId = resolveParentAttemptId(master.getId(), allocationId);
        int nextSeq = attemptRepository.findMaxAttemptNumber(master.getId()) + 1;

        BigDecimal normalizedAmt = attemptAmount.setScale(2, RoundingMode.HALF_UP);
        String resolvedCustomer = !isBlank(customerName)
                ? customerName.trim()
                : (!isBlank(master.getCustomerName()) ? master.getCustomerName() : "Customer");

        Payment payment = new Payment(resolvedCustomer, normalizedAmt.doubleValue(), "PENDING");
        payment.setGatewayProvider(gatewayProvider);
        payment.setPaymentMethod(paymentMethod);
        payment.setMerchantOrderRef(merchantOrderRef);
        payment.setTransactionId(transactionId);
        payment = paymentRepository.save(payment);

        PaymentAttempt attempt = new PaymentAttempt();
        attempt.setMasterTransactionId(master.getId());
        attempt.setAllocationId(allocationId);
        attempt.setPaymentId(payment.getId());
        attempt.setParentAttemptId(parentAttemptId);
        attempt.setAttemptNumber(nextSeq);
        attempt.setGatewayProvider(gatewayProvider);
        attempt.setPaymentMethod(paymentMethod);
        attempt.setAttemptAmount(normalizedAmt);
        attempt.setRefundedAmount(ZERO);
        attempt.setStatus("INITIATED");
        attempt.setMerchantOrderRef(merchantOrderRef);
        attempt.setProviderTransactionRef(transactionId);
        attempt.setInitiatedAt(LocalDateTime.now());
        attempt.setExpiresAt(expiresAt);
        attempt.setRecordSource("RUNTIME");
        attempt = attemptRepository.save(attempt);

        recalculateMasterInternal(master, locks.split());
        return new AttemptReservation(master, attempt, payment, false);
    }

    @Transactional
    public PaymentAttempt registerExistingPaymentAttempt(
            MasterTransaction master,
            Long allocationId,
            Payment payment,
            String gatewayProvider,
            String paymentMethod,
            LocalDateTime expiresAt) {

        Optional<PaymentAttempt> existing = attemptRepository.findByPaymentIdForUpdate(payment.getId());
        if (existing.isPresent()) {
            return existing.get();
        }

        MasterTransaction lockedMaster = masterRepository.findByIdForUpdate(master.getId())
                .orElseThrow(() -> new IllegalStateException("Master transaction missing: " + master.getId()));

        Long parentAttemptId = resolveParentAttemptId(lockedMaster.getId(), allocationId);
        int nextSeq = attemptRepository.findMaxAttemptNumber(lockedMaster.getId()) + 1;

        PaymentAttempt attempt = new PaymentAttempt();
        attempt.setMasterTransactionId(lockedMaster.getId());
        attempt.setAllocationId(allocationId);
        attempt.setPaymentId(payment.getId());
        attempt.setParentAttemptId(parentAttemptId);
        attempt.setAttemptNumber(nextSeq);
        attempt.setGatewayProvider(!isBlank(gatewayProvider) ? gatewayProvider : payment.getGatewayProvider());
        attempt.setPaymentMethod(!isBlank(paymentMethod) ? paymentMethod : payment.getPaymentMethod());
        attempt.setAttemptAmount(payment.getAmount() != null
                ? BigDecimal.valueOf(payment.getAmount()).setScale(2, RoundingMode.HALF_UP)
                : ZERO);
        attempt.setRefundedAmount(ZERO);
        attempt.setStatus(normalizeAttemptStatus(payment.getStatus()));
        attempt.setMerchantOrderRef(payment.getMerchantOrderRef());
        attempt.setProviderTransactionRef(!isBlank(payment.getTransactionId()) ? payment.getTransactionId() : payment.getPblOrderRef());
        attempt.setProviderMasterRef(payment.getMasterTransactionId());
        attempt.setInitiatedAt(LocalDateTime.now());
        attempt.setExpiresAt(expiresAt);
        attempt.setRecordSource("RUNTIME");
        attempt = attemptRepository.save(attempt);

        PaymentSplit split = lockedMaster.getSplitId() != null
                ? splitRepository.findByIdForUpdate(lockedMaster.getSplitId()).orElse(null)
                : null;
        recalculateMasterInternal(lockedMaster, split);
        return attempt;
    }

    @Transactional
    public void markAttemptPending(Long paymentId, String pblOrderRef, String paymentUrl, String providerTxnRef) {
        TransactionLockCoordinator.LockedBundle locks = lockCoordinator.acquireLocksForPayment(paymentId, null);
        Payment payment = locks.payment();
        PaymentAttempt attempt = locks.attempt();
        if (payment == null) {
            return;
        }
        if (!isBlank(pblOrderRef)) {
            payment.setPblOrderRef(pblOrderRef.trim());
        }
        if (!isBlank(paymentUrl)) {
            payment.setPaymentUrl(paymentUrl.trim());
        }
        if (!"SUCCESS".equalsIgnoreCase(payment.getStatus())) {
            payment.setStatus("PENDING");
        }
        paymentRepository.save(payment);

        if (attempt != null) {
            if (!TERMINAL_FINAL_STATUSES.contains(normalizeUpper(attempt.getStatus()))) {
                attempt.setStatus("PENDING");
            }
            if (!isBlank(payment.getMerchantOrderRef())) {
                attempt.setMerchantOrderRef(payment.getMerchantOrderRef().trim());
            }
            if (!isBlank(providerTxnRef)) {
                attempt.setProviderTransactionRef(providerTxnRef.trim());
            } else if (!isBlank(pblOrderRef) && isBlank(attempt.getProviderTransactionRef())) {
                attempt.setProviderTransactionRef(pblOrderRef.trim());
            }
            attemptRepository.save(attempt);
            if (locks.master() != null) {
                recalculateMasterInternal(locks.master(), locks.split());
            }
        }
    }

    @Transactional
    public void markAttemptInitiationFailed(Long paymentId, String safeReason) {
        TransactionLockCoordinator.LockedBundle locks = lockCoordinator.acquireLocksForPayment(paymentId, null);
        Payment payment = locks.payment();
        PaymentAttempt attempt = locks.attempt();
        if (payment != null && !"SUCCESS".equalsIgnoreCase(payment.getStatus())) {
            payment.setStatus(isBlank(payment.getPblOrderRef()) ? "INITIATION_FAILED" : "PENDING");
            paymentRepository.save(payment);
        }
        if (attempt != null && !TERMINAL_FINAL_STATUSES.contains(normalizeUpper(attempt.getStatus()))) {
            attempt.setStatus(payment != null && !isBlank(payment.getPblOrderRef()) ? "PENDING" : "INITIATION_FAILED");
            attempt.setFailureReason(sanitizeReason(safeReason));
            attempt.setCompletedAt("INITIATION_FAILED".equals(attempt.getStatus()) ? LocalDateTime.now() : null);
            attemptRepository.save(attempt);
            if (locks.master() != null) {
                recalculateMasterInternal(locks.master(), locks.split());
            }
        }
    }

    // =========================================================================
    // 3. VERIFIED OUTCOME, REFUND & DETERMINISTIC ACCOUNTING
    // =========================================================================

    @Transactional
    public void syncAttemptAndMasterForPayment(
            Long paymentId,
            String verifiedStatus,
            String providerTxnRef,
            String providerMasterRef,
            String paymentMethod,
            String safeFailureReason) {

        TransactionLockCoordinator.LockedBundle locks = lockCoordinator.acquireLocksForPayment(paymentId, null);
        Payment payment = locks.payment();
        PaymentAttempt attempt = locks.attempt();
        MasterTransaction master = locks.master();
        if (payment == null || attempt == null || master == null) {
            return;
        }

        String normalized = normalizeAttemptStatus(verifiedStatus);
        String currentAttemptStatus = normalizeUpper(attempt.getStatus());

        if (!isBlank(providerTxnRef) && isBlank(attempt.getProviderTransactionRef())) {
            attempt.setProviderTransactionRef(providerTxnRef.trim());
        }
        if (!isBlank(providerMasterRef) && isBlank(attempt.getProviderMasterRef())) {
            attempt.setProviderMasterRef(providerMasterRef.trim());
        }
        if (!isBlank(paymentMethod) && isBlank(attempt.getPaymentMethod())) {
            attempt.setPaymentMethod(paymentMethod.trim());
        }

        if ("SUCCESS".equals(normalized)) {
            if (TERMINAL_FINAL_STATUSES.contains(currentAttemptStatus)) {
                attemptRepository.save(attempt);
                return;
            }
            attempt.setStatus("SUCCESS");
            attempt.setFailureReason(null);
            if (attempt.getCompletedAt() == null) {
                attempt.setCompletedAt(LocalDateTime.now());
            }
            attemptRepository.save(attempt);
            recalculateMasterInternal(master, locks.split());
            return;
        }

        if ("REFUNDED".equals(normalized) || "PARTIALLY_REFUNDED".equals(normalized)) {
            BigDecimal refundAmt = attempt.getAttemptAmount();
            String refundRef = !isBlank(providerMasterRef)
                    ? "REF-" + providerMasterRef.trim()
                    : (!isBlank(providerTxnRef) ? "REF-" + providerTxnRef.trim() : "REF-PAY-" + paymentId);
            applyVerifiedRefundLocked(master, locks.split(), locks.allocation(), attempt, payment,
                    refundRef, refundAmt, "GATEWAY_STATUS_VERIFIED");
            return;
        }

        // Prevent downgrading SUCCESS / PARTIALLY_REFUNDED / REFUNDED
        if (TERMINAL_FINAL_STATUSES.contains(currentAttemptStatus)) {
            attemptRepository.save(attempt);
            return;
        }

        attempt.setStatus(normalized);
        if (!"PENDING".equals(normalized) && !"INITIATED".equals(normalized)) {
            attempt.setFailureReason(sanitizeReason(safeFailureReason));
            if (attempt.getCompletedAt() == null) {
                attempt.setCompletedAt(LocalDateTime.now());
            }
        }
        attemptRepository.save(attempt);
        recalculateMasterInternal(master, locks.split());
    }

    @Transactional
    public void applyVerifiedRefund(
            Long paymentId,
            String providerRefundRef,
            BigDecimal refundAmount,
            String verificationSource) {

        TransactionLockCoordinator.LockedBundle locks = lockCoordinator.acquireLocksForPayment(paymentId, null);
        if (locks.master() == null || locks.attempt() == null || locks.payment() == null) {
            throw new IllegalArgumentException("Payment or master ledger record not found for refund: " + paymentId);
        }
        applyVerifiedRefundLocked(locks.master(), locks.split(), locks.allocation(), locks.attempt(),
                locks.payment(), providerRefundRef, refundAmount, verificationSource);
    }

    private void applyVerifiedRefundLocked(
            MasterTransaction master,
            PaymentSplit split,
            PaymentSplitAllocation allocation,
            PaymentAttempt attempt,
            Payment payment,
            String providerRefundRef,
            BigDecimal refundAmount,
            String verificationSource) {

        String currentStatus = normalizeUpper(attempt.getStatus());
        if (!COLLECTED_ATTEMPT_STATUSES.contains(currentStatus)) {
            throw new IllegalStateException("Refund rejected: attempt #" + attempt.getId() + " never succeeded (status=" + currentStatus + ").");
        }
        if ("REFUNDED".equals(currentStatus)) {
            return; // Idempotent full-refund no-op
        }

        String cleanRefundRef = isBlank(providerRefundRef) ? "REF-ATT-" + attempt.getId() : providerRefundRef.trim();
        if (refundRepository.findByPaymentAttemptIdAndProviderRefundRef(attempt.getId(), cleanRefundRef).isPresent()) {
            return; // Deduplicated by providerRefundRef
        }

        BigDecimal amt = refundAmount != null
                ? refundAmount.setScale(2, RoundingMode.HALF_UP)
                : attempt.getAttemptAmount().subtract(attempt.getRefundedAmount());
        if (amt.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }

        BigDecimal newRefunded = attempt.getRefundedAmount().add(amt).setScale(2, RoundingMode.HALF_UP);
        if (newRefunded.compareTo(attempt.getAttemptAmount()) > 0) {
            throw new IllegalArgumentException("Refund amount exceeds collected attempt amount.");
        }

        PaymentRefund refund = new PaymentRefund();
        refund.setMasterTransactionId(master.getId());
        refund.setPaymentAttemptId(attempt.getId());
        refund.setPaymentId(payment.getId());
        refund.setProviderRefundRef(cleanRefundRef);
        refund.setRefundAmount(amt);
        refund.setRefundStatus("VERIFIED");
        refund.setVerificationSource(isBlank(verificationSource) ? "VERIFIED" : verificationSource.trim());
        refundRepository.save(refund);

        attempt.setRefundedAmount(newRefunded);
        boolean isFullRefund = newRefunded.compareTo(attempt.getAttemptAmount()) == 0;
        attempt.setStatus(isFullRefund ? "REFUNDED" : "PARTIALLY_REFUNDED");
        attemptRepository.save(attempt);

        payment.setStatus(isFullRefund ? "REFUNDED" : "PARTIALLY_REFUNDED");
        paymentRepository.save(payment);

        if (allocation != null && payment.getId().equals(allocation.getPaymentId())) {
            allocation.setStatus(isFullRefund ? "REFUNDED" : "PARTIALLY_REFUNDED");
            allocation.setPaidAmount(attempt.getAttemptAmount().subtract(newRefunded).setScale(2, RoundingMode.HALF_UP));
            allocationRepository.save(allocation);
        }

        recalculateMasterInternal(master, split);
    }

    public void recalculateMasterInternal(MasterTransaction master, PaymentSplit split) {
        List<PaymentAttempt> attempts = attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(master.getId());

        BigDecimal grossPaid = ZERO;
        BigDecimal totalRefunded = ZERO;
        boolean hasOpenAttempt = false;
        String latestTerminalStatus = null;
        Set<String> methodTokens = new LinkedHashSet<>();

        for (PaymentAttempt a : attempts) {
            String st = normalizeUpper(a.getStatus());
            if (COLLECTED_ATTEMPT_STATUSES.contains(st)) {
                grossPaid = grossPaid.add(a.getAttemptAmount());
            }
            if (a.getRefundedAmount() != null) {
                totalRefunded = totalRefunded.add(a.getRefundedAmount());
            }
            if (OPEN_ATTEMPT_STATUSES.contains(st)) {
                hasOpenAttempt = true;
            } else if (!"SUPERSEDED".equals(st)) {
                latestTerminalStatus = st;
            }
            if (!isBlank(a.getPaymentMethod())) {
                methodTokens.add(a.getPaymentMethod().trim().toUpperCase(Locale.ROOT));
            } else if (!isBlank(a.getGatewayProvider())) {
                methodTokens.add(a.getGatewayProvider().trim().toUpperCase(Locale.ROOT));
            }
        }

        grossPaid = grossPaid.setScale(2, RoundingMode.HALF_UP);
        totalRefunded = totalRefunded.setScale(2, RoundingMode.HALF_UP);
        BigDecimal bill = master.getBillAmount().setScale(2, RoundingMode.HALF_UP);
        BigDecimal netPaid = grossPaid.subtract(totalRefunded).setScale(2, RoundingMode.HALF_UP);
        BigDecimal remaining = bill.subtract(netPaid).max(ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal overpaid = netPaid.subtract(bill).max(ZERO).setScale(2, RoundingMode.HALF_UP);

        master.setPaidAmount(grossPaid);
        master.setRefundedAmount(totalRefunded);
        master.setNetPaidAmount(netPaid);
        master.setRemainingAmount(remaining);
        master.setOverpaidAmount(overpaid);
        master.setPaymentMethodSummary(methodTokens.isEmpty() ? null : String.join(", ", methodTokens));

        boolean splitFullyPaid = true;
        if (MasterTransaction.MODE_SPLIT.equals(master.getTransactionMode()) && master.getSplitId() != null) {
            List<PaymentSplitAllocation> allocations = allocationRepository.findBySplitId(master.getSplitId());
            BigDecimal sumAllocated = allocations.stream()
                    .map(a -> a.getAllocationAmount() != null ? a.getAllocationAmount() : ZERO)
                    .reduce(ZERO, BigDecimal::add)
                    .setScale(2, RoundingMode.HALF_UP);
            boolean allAllocSuccess = !allocations.isEmpty()
                    && allocations.stream().allMatch(a -> "SUCCESS".equalsIgnoreCase(a.getStatus()));
            splitFullyPaid = allAllocSuccess
                    && sumAllocated.compareTo(bill) == 0
                    && netPaid.compareTo(bill) == 0;
        }

        String computedStatus;
        if (grossPaid.compareTo(ZERO) > 0 && totalRefunded.compareTo(grossPaid) == 0 && netPaid.compareTo(ZERO) == 0) {
            computedStatus = "REFUNDED";
        } else if (netPaid.compareTo(bill) > 0) {
            computedStatus = "OVERPAID";
        } else if (totalRefunded.compareTo(ZERO) > 0 && netPaid.compareTo(ZERO) > 0) {
            if (netPaid.compareTo(bill) == 0 && splitFullyPaid) {
                computedStatus = "PAID";
            } else {
                computedStatus = "PARTIALLY_REFUNDED";
            }
        } else if (netPaid.compareTo(bill) == 0 && splitFullyPaid) {
            computedStatus = "PAID";
            if (master.getCompletedAt() == null) {
                master.setCompletedAt(LocalDateTime.now());
            }
        } else if (netPaid.compareTo(ZERO) > 0) {
            computedStatus = "PARTIALLY_PAID";
        } else if (hasOpenAttempt) {
            computedStatus = "PENDING";
        } else if (attempts.isEmpty()) {
            computedStatus = "CREATED";
        } else if ("CANCELLED".equals(latestTerminalStatus)) {
            computedStatus = "CANCELLED";
        } else if ("TIMEOUT".equals(latestTerminalStatus) || "EXPIRED".equals(latestTerminalStatus)) {
            computedStatus = "EXPIRED";
        } else {
            computedStatus = "FAILED";
        }

        master.setStatus(computedStatus);
        masterRepository.save(master);

        if (split != null) {
            split.setStatus("PAID".equals(computedStatus) ? "PAID" : "CREATED");
            splitRepository.save(split);
        }
    }

    // =========================================================================
    // 4. AUTHORIZATION, QUERYING & UNIFIED TRANSACTION HISTORY
    // =========================================================================

    public record AllPaymentItem(
            String recordType,
            Long id,
            Long masterTransactionId,
            String masterRef,
            Long paymentId,
            Integer attemptNumber,
            String transactionMode,
            String status,
            String gatewayProvider,
            String paymentMethod,
            BigDecimal amount,
            String currencyCode,
            String customerName,
            String orderRef,
            String providerRef,
            LocalDateTime createdAt
    ) {}

    public record AllPaymentsPageResponse(
            List<AllPaymentItem> content,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {}

    @Transactional(readOnly = true)
    public AllPaymentsPageResponse queryAllPayments(
            int page,
            int size,
            String status,
            String provider,
            String method,
            LocalDate fromDate,
            LocalDate toDate,
            String search) {

        Long userId = currentUserService.getCurrentUserId();
        Set<String> authorizedOrgIds = getAuthorizedOrganizationIds(userId);

        Specification<MasterTransaction> spec = (root, query, cb) -> {
            List<Predicate> preds = new ArrayList<>();
            preds.add(root.get("ownershipStatus").in(
                    MasterTransaction.OWNERSHIP_ASSIGNED, MasterTransaction.OWNERSHIP_RECONCILED));
            Predicate userOwned = cb.equal(root.get("createdByUserId"), userId);
            if (authorizedOrgIds.isEmpty()) {
                preds.add(userOwned);
            } else {
                preds.add(cb.or(userOwned, root.get("organizationId").in(authorizedOrgIds)));
            }
            return cb.and(preds.toArray(new Predicate[0]));
        };

        List<MasterTransaction> masters = masterRepository.findAll(spec, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        List<Long> masterIds = masters.stream().map(MasterTransaction::getId).toList();
        Map<Long, List<PaymentAttempt>> attemptsByMaster = new HashMap<>();
        if (!masterIds.isEmpty()) {
            for (PaymentAttempt pa : attemptRepository.findByMasterTransactionIdInOrderByAttemptNumberAsc(masterIds)) {
                attemptsByMaster.computeIfAbsent(pa.getMasterTransactionId(), k -> new ArrayList<>()).add(pa);
            }
        }

        String statusFilter = isBlank(status) ? null : status.trim().toUpperCase(Locale.ROOT);
        String providerFilter = isBlank(provider) ? null : provider.trim().toUpperCase(Locale.ROOT);
        String methodFilter = isBlank(method) ? null : method.trim().toUpperCase(Locale.ROOT);
        String searchFilter = isBlank(search) ? null : search.trim().toLowerCase(Locale.ROOT);
        LocalDateTime fromDt = fromDate != null ? fromDate.atStartOfDay() : null;
        LocalDateTime toDt = toDate != null ? toDate.plusDays(1).atStartOfDay() : null;

        List<AllPaymentItem> merged = new ArrayList<>();
        for (MasterTransaction m : masters) {
            List<PaymentAttempt> mAttempts = attemptsByMaster.getOrDefault(m.getId(), List.of());
            String masterProvider = mAttempts.isEmpty() ? null : mAttempts.get(mAttempts.size() - 1).getGatewayProvider();
            AllPaymentItem masterItem = new AllPaymentItem(
                    "MASTER",
                    m.getId(),
                    m.getId(),
                    m.getMasterRef(),
                    null,
                    null,
                    m.getTransactionMode(),
                    m.getStatus(),
                    masterProvider,
                    m.getPaymentMethodSummary(),
                    m.getBillAmount(),
                    m.getCurrencyCode(),
                    m.getCustomerName(),
                    m.getOriginalOrderRef(),
                    null,
                    m.getCreatedAt()
            );
            if (matchesAllPaymentFilter(masterItem, statusFilter, providerFilter, methodFilter, fromDt, toDt, searchFilter)) {
                merged.add(masterItem);
            }
            for (PaymentAttempt pa : mAttempts) {
                AllPaymentItem attemptItem = new AllPaymentItem(
                        "ATTEMPT",
                        pa.getId(),
                        m.getId(),
                        m.getMasterRef(),
                        pa.getPaymentId(),
                        pa.getAttemptNumber(),
                        m.getTransactionMode(),
                        pa.getStatus(),
                        pa.getGatewayProvider(),
                        pa.getPaymentMethod(),
                        pa.getAttemptAmount(),
                        m.getCurrencyCode(),
                        m.getCustomerName(),
                        pa.getMerchantOrderRef(),
                        pa.getProviderTransactionRef(),
                        pa.getCreatedAt()
                );
                if (matchesAllPaymentFilter(attemptItem, statusFilter, providerFilter, methodFilter, fromDt, toDt, searchFilter)) {
                    merged.add(attemptItem);
                }
            }
        }

        merged.sort((a, b) -> {
            int cmp = Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder()).compare(a.createdAt(), b.createdAt());
            if (cmp != 0) return cmp;
            return Long.compare(b.id() != null ? b.id() : 0L, a.id() != null ? a.id() : 0L);
        });

        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), 100);
        int fromIdx = Math.min(safePage * safeSize, merged.size());
        int toIdx = Math.min(fromIdx + safeSize, merged.size());
        int totalPages = (int) Math.ceil((double) merged.size() / safeSize);

        return new AllPaymentsPageResponse(merged.subList(fromIdx, toIdx), safePage, safeSize, merged.size(), totalPages);
    }

    private boolean matchesAllPaymentFilter(
            AllPaymentItem item,
            String statusFilter,
            String providerFilter,
            String methodFilter,
            LocalDateTime fromDt,
            LocalDateTime toDt,
            String searchFilter) {
        if (statusFilter != null && (item.status() == null || !item.status().equalsIgnoreCase(statusFilter))) {
            return false;
        }
        if (providerFilter != null && (item.gatewayProvider() == null || !item.gatewayProvider().equalsIgnoreCase(providerFilter))) {
            return false;
        }
        if (methodFilter != null && (item.paymentMethod() == null || !item.paymentMethod().equalsIgnoreCase(methodFilter))) {
            return false;
        }
        if (fromDt != null && (item.createdAt() == null || item.createdAt().isBefore(fromDt))) {
            return false;
        }
        if (toDt != null && (item.createdAt() == null || !item.createdAt().isBefore(toDt))) {
            return false;
        }
        if (searchFilter != null) {
            boolean hit = (item.masterRef() != null && item.masterRef().toLowerCase(Locale.ROOT).contains(searchFilter))
                    || (item.orderRef() != null && item.orderRef().toLowerCase(Locale.ROOT).contains(searchFilter))
                    || (item.providerRef() != null && item.providerRef().toLowerCase(Locale.ROOT).contains(searchFilter))
                    || (item.customerName() != null && item.customerName().toLowerCase(Locale.ROOT).contains(searchFilter))
                    || (item.paymentId() != null && String.valueOf(item.paymentId()).contains(searchFilter));
            if (!hit) return false;
        }
        return true;
    }

    @Transactional(readOnly = true)
    public MasterPageResponse queryMasterTransactions(
            int page,
            int size,
            String status,
            String provider,
            String method,
            String mode,
            LocalDate fromDate,
            LocalDate toDate,
            String search) {

        Long userId = currentUserService.getCurrentUserId();
        Set<String> authorizedOrgIds = getAuthorizedOrganizationIds(userId);

        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), 100);
        Pageable pageable = PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "createdAt", "id"));

        Specification<MasterTransaction> spec = (root, query, cb) -> {
            List<Predicate> preds = new ArrayList<>();

            // Strictly exclude LEGACY_UNASSIGNED from ordinary user history
            preds.add(root.get("ownershipStatus").in(
                    MasterTransaction.OWNERSHIP_ASSIGNED, MasterTransaction.OWNERSHIP_RECONCILED));

            Predicate userOwned = cb.equal(root.get("createdByUserId"), userId);
            if (authorizedOrgIds.isEmpty()) {
                preds.add(userOwned);
            } else {
                preds.add(cb.or(userOwned, root.get("organizationId").in(authorizedOrgIds)));
            }

            if (!isBlank(status)) {
                preds.add(cb.equal(cb.upper(root.get("status")), status.trim().toUpperCase(Locale.ROOT)));
            }
            if (!isBlank(mode)) {
                preds.add(cb.equal(cb.upper(root.get("transactionMode")), mode.trim().toUpperCase(Locale.ROOT)));
            }
            if (fromDate != null) {
                preds.add(cb.greaterThanOrEqualTo(root.get("createdAt"), fromDate.atStartOfDay()));
            }
            if (toDate != null) {
                preds.add(cb.lessThan(root.get("createdAt"), toDate.plusDays(1).atStartOfDay()));
            }

            if (!isBlank(provider) || !isBlank(method)) {
                Subquery<Long> sub = query.subquery(Long.class);
                Root<PaymentAttempt> attemptRoot = sub.from(PaymentAttempt.class);
                List<Predicate> subPreds = new ArrayList<>();
                subPreds.add(cb.equal(attemptRoot.get("masterTransactionId"), root.get("id")));
                if (!isBlank(provider)) {
                    subPreds.add(cb.equal(cb.upper(attemptRoot.get("gatewayProvider")),
                            provider.trim().toUpperCase(Locale.ROOT)));
                }
                if (!isBlank(method)) {
                    subPreds.add(cb.equal(cb.upper(attemptRoot.get("paymentMethod")),
                            method.trim().toUpperCase(Locale.ROOT)));
                }
                sub.select(attemptRoot.get("masterTransactionId")).where(subPreds.toArray(new Predicate[0]));
                preds.add(cb.exists(sub));
            }

            if (!isBlank(search)) {
                String term = search.trim();
                String likePattern = "%" + term.toLowerCase(Locale.ROOT) + "%";

                List<Predicate> searchOrs = new ArrayList<>();
                searchOrs.add(cb.like(cb.lower(root.get("masterRef")), likePattern));
                searchOrs.add(cb.like(cb.lower(root.get("originalOrderRef")), likePattern));
                searchOrs.add(cb.like(cb.lower(root.get("customerName")), likePattern));

                Subquery<Long> attemptSearch = query.subquery(Long.class);
                Root<PaymentAttempt> aRoot = attemptSearch.from(PaymentAttempt.class);
                List<Predicate> aOrs = new ArrayList<>();
                aOrs.add(cb.like(cb.lower(aRoot.get("merchantOrderRef")), likePattern));
                aOrs.add(cb.like(cb.lower(aRoot.get("providerTransactionRef")), likePattern));
                aOrs.add(cb.like(cb.lower(aRoot.get("providerMasterRef")), likePattern));
                if (term.matches("^[0-9]{1,18}$")) {
                    aOrs.add(cb.equal(aRoot.get("paymentId"), Long.parseLong(term)));
                }
                attemptSearch.select(aRoot.get("masterTransactionId"))
                        .where(cb.equal(aRoot.get("masterTransactionId"), root.get("id")),
                                cb.or(aOrs.toArray(new Predicate[0])));
                searchOrs.add(cb.exists(attemptSearch));

                preds.add(cb.or(searchOrs.toArray(new Predicate[0])));
            }

            return cb.and(preds.toArray(new Predicate[0]));
        };

        Page<MasterTransaction> pageResult = masterRepository.findAll(spec, pageable);
        List<Long> masterIds = pageResult.getContent().stream().map(MasterTransaction::getId).toList();
        Map<Long, List<PaymentAttempt>> attemptsByMaster = masterIds.isEmpty()
                ? Map.of()
                : attemptRepository.findByMasterTransactionIdInOrderByAttemptNumberAsc(masterIds)
                        .stream()
                        .collect(Collectors.groupingBy(PaymentAttempt::getMasterTransactionId));

        List<MasterSummaryDto> items = pageResult.getContent().stream()
                .map(m -> toSummaryDto(m, attemptsByMaster.getOrDefault(m.getId(), List.of())))
                .toList();

        return new MasterPageResponse(
                items,
                pageResult.getNumber(),
                pageResult.getSize(),
                pageResult.getTotalElements(),
                pageResult.getTotalPages()
        );
    }

    @Transactional(readOnly = true)
    public MasterDetailDto getMasterTransactionDetail(String masterIdOrRef) {
        MasterTransaction master = resolveMasterByIdOrRef(masterIdOrRef);
        authorizeMasterAccess(master);
        return buildMasterDetail(master);
    }

    @Transactional(readOnly = true)
    public List<Payment> getAuthorizedPaymentsForCurrentUser() {
        Long userId = currentUserService.getCurrentUserId();
        Set<String> authorizedOrgIds = getAuthorizedOrganizationIds(userId);

        List<MasterTransaction> masters = masterRepository.findAll((root, query, cb) -> {
            Predicate notLegacy = root.get("ownershipStatus").in(
                    MasterTransaction.OWNERSHIP_ASSIGNED, MasterTransaction.OWNERSHIP_RECONCILED);
            Predicate owner = authorizedOrgIds.isEmpty()
                    ? cb.equal(root.get("createdByUserId"), userId)
                    : cb.or(cb.equal(root.get("createdByUserId"), userId), root.get("organizationId").in(authorizedOrgIds));
            return cb.and(notLegacy, owner);
        });
        if (masters.isEmpty()) {
            return List.of();
        }
        List<Long> masterIds = masters.stream().map(MasterTransaction::getId).toList();
        List<Long> paymentIds = attemptRepository.findByMasterTransactionIdInOrderByAttemptNumberAsc(masterIds)
                .stream()
                .map(PaymentAttempt::getPaymentId)
                .distinct()
                .toList();
        if (paymentIds.isEmpty()) {
            return List.of();
        }
        return paymentRepository.findByIdIn(paymentIds).stream()
                .sorted(Comparator.comparing(Payment::getId).reversed())
                .toList();
    }

    public void authorizePaymentAccess(Payment payment) {
        if (payment == null || payment.getId() == null) {
            throw new IllegalArgumentException("Payment is required.");
        }
        Optional<PaymentAttempt> attemptOpt = attemptRepository.findByPaymentId(payment.getId());
        if (attemptOpt.isPresent()) {
            MasterTransaction master = masterRepository.findById(attemptOpt.get().getMasterTransactionId())
                    .orElseThrow(() -> new SecurityException("Payment ownership cannot be verified."));
            authorizeMasterAccess(master);
            return;
        }
        Optional<PaymentSplitAllocation> allocOpt = allocationRepository.findByPaymentId(payment.getId());
        if (allocOpt.isPresent()) {
            PaymentSplit split = splitRepository.findById(allocOpt.get().getSplitId())
                    .orElseThrow(() -> new SecurityException("Payment split ownership cannot be verified."));
            authorizeSplitOwnership(split);
            return;
        }
        throw new SecurityException("Access denied: legacy unassigned payment requires receipt token or admin reconciliation.");
    }

    public void authorizeMasterAccess(MasterTransaction master) {
        if (master == null) {
            throw new IllegalArgumentException("Master transaction not found.");
        }
        if (MasterTransaction.OWNERSHIP_LEGACY_UNASSIGNED.equalsIgnoreCase(master.getOwnershipStatus())) {
            throw new SecurityException("Access denied: unassigned legacy transaction requires administrative reconciliation.");
        }
        Long userId = currentUserService.getCurrentUserId();
        if (!isBlank(master.getOrganizationId())) {
            BusinessMember member = businessMemberRepository.findByOrganizationIdAndUserId(master.getOrganizationId(), userId)
                    .orElseThrow(() -> new SecurityException("You are not a member of this organization"));
            if (!"ACTIVE".equalsIgnoreCase(member.getMembershipStatus())
                    || !AUTHORIZED_ORG_ROLES.contains(normalizeUpper(member.getMemberRole()))) {
                throw new SecurityException("You do not have permission to access this organization's transactions");
            }
            return;
        }
        if (master.getCreatedByUserId() == null || !master.getCreatedByUserId().equals(userId)) {
            throw new SecurityException("You do not have permission to access this master transaction");
        }
    }

    // =========================================================================
    // 5. CONTROLLED ADMIN LEGACY RECONCILIATION
    // =========================================================================

    @Transactional(readOnly = true)
    public MasterPageResponse listLegacyUnassigned(int page, int size) {
        requireAdminPrincipal();
        Pageable pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Direction.ASC, "id"));
        Page<MasterTransaction> pageResult = masterRepository.findByOwnershipStatus(
                MasterTransaction.OWNERSHIP_LEGACY_UNASSIGNED, pageable);
        List<Long> masterIds = pageResult.getContent().stream().map(MasterTransaction::getId).toList();
        Map<Long, List<PaymentAttempt>> attemptsByMaster = masterIds.isEmpty()
                ? Map.of()
                : attemptRepository.findByMasterTransactionIdInOrderByAttemptNumberAsc(masterIds)
                        .stream()
                        .collect(Collectors.groupingBy(PaymentAttempt::getMasterTransactionId));
        List<MasterSummaryDto> items = pageResult.getContent().stream()
                .map(m -> toSummaryDto(m, attemptsByMaster.getOrDefault(m.getId(), List.of())))
                .toList();
        return new MasterPageResponse(items, pageResult.getNumber(), pageResult.getSize(),
                pageResult.getTotalElements(), pageResult.getTotalPages());
    }

    @Transactional
    public MasterDetailDto assignLegacyOwner(
            Long masterId,
            Long targetUserId,
            String targetOrganizationId,
            String reconciliationNote) {

        User adminUser = requireAdminPrincipal();
        if (targetUserId == null) {
            throw new IllegalArgumentException("targetUserId is required.");
        }
        if (isBlank(reconciliationNote)) {
            throw new IllegalArgumentException("reconciliationNote is required for auditability.");
        }

        User targetUser = userRepository.findById(targetUserId)
                .orElseThrow(() -> new IllegalArgumentException("Target user not found: " + targetUserId));

        String cleanOrgId = trimToNull(targetOrganizationId);
        if (cleanOrgId != null) {
            organizationRepository.findById(cleanOrgId)
                    .orElseThrow(() -> new IllegalArgumentException("Target organization not found: " + cleanOrgId));
            BusinessMember member = businessMemberRepository.findByOrganizationIdAndUserId(cleanOrgId, targetUser.getId())
                    .orElseThrow(() -> new IllegalArgumentException("Target user is not a member of organization: " + cleanOrgId));
            if (!"ACTIVE".equalsIgnoreCase(member.getMembershipStatus())
                    || !AUTHORIZED_ORG_ROLES.contains(normalizeUpper(member.getMemberRole()))) {
                throw new IllegalArgumentException("Target user does not hold an ACTIVE OWNER/ADMIN/MANAGER role in organization.");
            }
        }

        MasterTransaction master = masterRepository.findByIdForUpdate(masterId)
                .orElseThrow(() -> new IllegalArgumentException("Master transaction not found: " + masterId));

        if (!MasterTransaction.OWNERSHIP_LEGACY_UNASSIGNED.equalsIgnoreCase(master.getOwnershipStatus())) {
            throw new IllegalStateException("Only LEGACY_UNASSIGNED records can be reconciled here (current=" + master.getOwnershipStatus() + ").");
        }

        String previousStatus = master.getOwnershipStatus();
        String newScopeKey = cleanOrgId != null ? "ORG:" + cleanOrgId : "USER:" + targetUser.getId();

        master.setCreatedByUserId(targetUser.getId());
        master.setOrganizationId(cleanOrgId);
        master.setOwnerScopeKey(newScopeKey);
        master.setOwnershipStatus(MasterTransaction.OWNERSHIP_RECONCILED);
        master.setReconciledByUserId(adminUser.getId());
        master.setReconciledAt(LocalDateTime.now());
        master.setReconciliationNote(reconciliationNote.trim());
        masterRepository.save(master);

        LegacyReconciliationAudit audit = new LegacyReconciliationAudit();
        audit.setMasterTransactionId(master.getId());
        audit.setPreviousOwnershipStatus(previousStatus);
        audit.setNewOwnershipStatus(MasterTransaction.OWNERSHIP_RECONCILED);
        audit.setAssignedUserId(targetUser.getId());
        audit.setAssignedOrganizationId(cleanOrgId);
        audit.setReconciledByUserId(adminUser.getId());
        audit.setReconciliationNote(reconciliationNote.trim());
        reconciliationAuditRepository.save(audit);

        return buildMasterDetail(master);
    }

    // =========================================================================
    // HELPERS & DTO BUILDERS
    // =========================================================================

    public MasterTransaction resolveMasterByIdOrRef(String masterIdOrRef) {
        if (isBlank(masterIdOrRef)) {
            throw new IllegalArgumentException("Master transaction reference is required.");
        }
        String clean = masterIdOrRef.trim();
        if (clean.matches("^[0-9]+$")) {
            return masterRepository.findById(Long.parseLong(clean))
                    .orElseThrow(() -> new IllegalArgumentException("Master transaction not found: " + clean));
        }
        return masterRepository.findByMasterRef(clean)
                .orElseThrow(() -> new IllegalArgumentException("Master transaction not found: " + clean));
    }

    public OwnerScope resolveAuthorizedScope(String organizationId, Long branchId) {
        Long userId = currentUserService.getCurrentUserId();
        String cleanOrg = trimToNull(organizationId);
        if (cleanOrg != null) {
            BusinessMember member = businessMemberRepository.findByOrganizationIdAndUserId(cleanOrg, userId)
                    .orElseThrow(() -> new SecurityException("You are not a member of this organization"));
            if (!"ACTIVE".equalsIgnoreCase(member.getMembershipStatus())
                    || !AUTHORIZED_ORG_ROLES.contains(normalizeUpper(member.getMemberRole()))) {
                throw new SecurityException("You do not have permission for organization transactions");
            }
            return new OwnerScope(userId, cleanOrg, branchId, "ORG:" + cleanOrg);
        }
        return new OwnerScope(userId, null, null, "USER:" + userId);
    }

    private void authorizeSplitOwnership(PaymentSplit split) {
        Long userId = currentUserService.getCurrentUserId();
        if (!isBlank(split.getOrganizationId())) {
            BusinessMember member = businessMemberRepository.findByOrganizationIdAndUserId(split.getOrganizationId(), userId)
                    .orElseThrow(() -> new SecurityException("You are not a member of this organization"));
            if (!"ACTIVE".equalsIgnoreCase(member.getMembershipStatus())
                    || !AUTHORIZED_ORG_ROLES.contains(normalizeUpper(member.getMemberRole()))) {
                throw new SecurityException("Access denied to organization split");
            }
            return;
        }
        if (split.getCreatedByUserId() == null || !split.getCreatedByUserId().equals(userId)) {
            throw new SecurityException("Access denied to split payment");
        }
    }

    private User requireAdminPrincipal() {
        User current = currentUserService.getCurrentUser();
        if (isBlank(configuredAdminUsernames)) {
            throw new SecurityException("Administrative legacy reconciliation is disabled (no app.admin.usernames configured).");
        }
        Set<String> admins = Arrays.stream(configuredAdminUsernames.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        if (!admins.contains(current.getUsername().toLowerCase(Locale.ROOT))) {
            throw new SecurityException("Forbidden: Administrator privilege required for legacy reconciliation.");
        }
        return current;
    }

    private Set<String> getAuthorizedOrganizationIds(Long userId) {
        return businessMemberRepository.findByUserIdAndMembershipStatus(userId, "ACTIVE").stream()
                .filter(m -> AUTHORIZED_ORG_ROLES.contains(normalizeUpper(m.getMemberRole())))
                .map(BusinessMember::getOrganizationId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    private Long resolveParentAttemptId(Long masterId, Long allocationId) {
        Optional<PaymentAttempt> prior = allocationId != null
                ? attemptRepository.findTopByMasterTransactionIdAndAllocationIdOrderByAttemptNumberDesc(masterId, allocationId)
                : attemptRepository.findTopByMasterTransactionIdAndAllocationIdIsNullOrderByAttemptNumberDesc(masterId);
        return prior.map(PaymentAttempt::getId).orElse(null);
    }

    private void expireSimulatorSessionsForAllocation(Long splitId, Long allocationId, PaymentAttempt openAttempt) {
        if (splitId == null || allocationId == null || !"QR_SIMULATOR".equalsIgnoreCase(openAttempt.getGatewayProvider())) {
            return;
        }
        String prefix = "SIM-ALC-" + allocationId + "-";
        List<SplitSession> active = splitSessionRepository.findBySplitIdAndSessionStatusForUpdate(splitId, "ACTIVE");
        for (SplitSession s : active) {
            if ("ALLOCATION_SIMULATOR".equalsIgnoreCase(s.getJoinPolicy())
                    && s.getSessionCode() != null
                    && s.getSessionCode().startsWith(prefix)) {
                s.setSessionStatus("EXPIRED");
                splitSessionRepository.save(s);
            }
        }
    }

    private void validateSameBillAmount(MasterTransaction existing, BigDecimal requested) {
        if (existing.getBillAmount().compareTo(requested) != 0) {
            throw new IllegalArgumentException(
                    "Existing master transaction " + existing.getMasterRef()
                            + " has bill amount " + existing.getBillAmount() + " which differs from " + requested);
        }
    }

    private MasterDetailDto buildMasterDetail(MasterTransaction master) {
        List<PaymentAttempt> attempts = attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(master.getId());
        List<Long> paymentIds = attempts.stream().map(PaymentAttempt::getPaymentId).distinct().toList();
        Map<Long, Payment> paymentMap = paymentIds.isEmpty()
                ? Map.of()
                : paymentRepository.findByIdIn(paymentIds).stream()
                        .collect(Collectors.toMap(Payment::getId, p -> p));

        SplitDetailDto splitDto = null;
        if (master.getSplitId() != null) {
            PaymentSplit split = splitRepository.findById(master.getSplitId()).orElse(null);
            List<PaymentSplitAllocation> allocations = allocationRepository.findBySplitId(master.getSplitId());
            List<AllocationItemDto> allocDtos = allocations.stream()
                    .map(a -> new AllocationItemDto(
                            a.getId(),
                            a.getParticipantName(),
                            a.getParticipantType(),
                            a.getAllocationAmount(),
                            a.getPaidAmount(),
                            a.getStatus(),
                            a.getPaymentId()))
                    .toList();
            splitDto = new SplitDetailDto(
                    master.getSplitId(),
                    split != null ? split.getSplitReference() : null,
                    split != null ? split.getSplitType() : null,
                    split != null ? split.getPaymentMode() : null,
                    split != null ? split.getSplitScope() : null,
                    allocDtos);
        }

        List<AttemptItemDto> attemptDtos = attempts.stream()
                .map(a -> {
                    Payment p = paymentMap.get(a.getPaymentId());
                    return new AttemptItemDto(
                            a.getId(),
                            a.getAttemptNumber(),
                            a.getPaymentId(),
                            a.getAllocationId(),
                            a.getParentAttemptId(),
                            a.getGatewayProvider(),
                            a.getPaymentMethod(),
                            a.getAttemptAmount(),
                            a.getRefundedAmount(),
                            a.getStatus(),
                            a.getMerchantOrderRef(),
                            a.getProviderTransactionRef(),
                            a.getProviderMasterRef(),
                            p != null ? p.getPaymentUrl() : null,
                            a.getFailureReason(),
                            a.getInitiatedAt(),
                            a.getCompletedAt(),
                            a.getExpiresAt());
                })
                .toList();

        return new MasterDetailDto(
                master.getId(),
                master.getMasterRef(),
                master.getOriginalOrderRef(),
                master.getTransactionMode(),
                master.getOwnershipStatus(),
                master.getOrganizationId(),
                master.getCustomerName(),
                master.getCustomerEmail(),
                master.getCustomerPhone(),
                master.getBillAmount(),
                master.getCurrencyCode(),
                master.getPaidAmount(),
                master.getRefundedAmount(),
                master.getNetPaidAmount(),
                master.getRemainingAmount(),
                master.getOverpaidAmount(),
                master.getStatus(),
                master.getPaymentMethodSummary(),
                master.getBusinessCreatedAt() != null ? master.getBusinessCreatedAt() : master.getCreatedAt(),
                master.getCompletedAt(),
                splitDto,
                attemptDtos);
    }

    private MasterSummaryDto toSummaryDto(MasterTransaction m, List<PaymentAttempt> attempts) {
        return new MasterSummaryDto(
                m.getId(),
                m.getMasterRef(),
                m.getOriginalOrderRef(),
                m.getTransactionMode(),
                m.getSplitId(),
                m.getOwnershipStatus(),
                m.getCustomerName(),
                m.getBillAmount(),
                m.getCurrencyCode(),
                m.getPaidAmount(),
                m.getRefundedAmount(),
                m.getNetPaidAmount(),
                m.getRemainingAmount(),
                m.getOverpaidAmount(),
                m.getStatus(),
                m.getPaymentMethodSummary(),
                attempts.size(),
                m.getBusinessCreatedAt() != null ? m.getBusinessCreatedAt() : m.getCreatedAt(),
                m.getCompletedAt());
    }

    private String generateMasterRef() {
        return "MTX-" + LocalDate.now().format(REF_DATE_FMT) + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase(Locale.ROOT);
    }

    private String normalizeAttemptStatus(String status) {
        String up = normalizeUpper(status);
        return switch (up) {
            case "FAILURE" -> "FAILED";
            case "CANCELED" -> "CANCELLED";
            case "" -> "PENDING";
            default -> up;
        };
    }

    private String sanitizeReason(String reason) {
        if (isBlank(reason)) return null;
        String clean = reason.replaceAll("[\\r\\n\\t]+", " ").trim();
        return clean.length() > 480 ? clean.substring(0, 480) : clean;
    }

    private Long masterId(MasterTransaction master) { return master.getId(); }
    private boolean isBlank(String val) { return val == null || val.isBlank(); }
    private String trimToNull(String val) { return (val == null || val.isBlank()) ? null : val.trim(); }
    private String normalizeUpper(String val) { return val == null ? "" : val.trim().toUpperCase(Locale.ROOT); }
    private boolean equalsIgnoreCase(String a, String b) { return a != null && b != null && a.equalsIgnoreCase(b); }

    public record OwnerScope(Long userId, String organizationId, Long branchId, String scopeKey) {}
    public record MasterCreateResult(MasterTransaction master, boolean created) {}
    public record AttemptReservation(MasterTransaction master, PaymentAttempt attempt, Payment payment, boolean reused) {}

    public record MasterSummaryDto(
            Long id, String masterRef, String originalOrderRef, String transactionMode, Long splitId,
            String ownershipStatus, String customerName, BigDecimal billAmount, String currencyCode,
            BigDecimal paidAmount, BigDecimal refundedAmount, BigDecimal netPaidAmount,
            BigDecimal remainingAmount, BigDecimal overpaidAmount, String status,
            String paymentMethodSummary, int attemptCount, LocalDateTime createdAt, LocalDateTime completedAt
    ) {}

    public record MasterPageResponse(
            List<MasterSummaryDto> content, int page, int size, long totalElements, int totalPages
    ) {}

    public record AllocationItemDto(
            Long allocationId, String participantName, String participantType,
            BigDecimal allocationAmount, BigDecimal paidAmount, String status, Long latestPaymentId
    ) {}

    public record SplitDetailDto(
            Long splitId, String splitReference, String splitType, String paymentMode,
            String splitScope, List<AllocationItemDto> allocations
    ) {}

    public record AttemptItemDto(
            Long attemptId, Integer attemptNumber, Long paymentId, Long allocationId, Long parentAttemptId,
            String gatewayProvider, String paymentMethod, BigDecimal attemptAmount, BigDecimal refundedAmount,
            String status, String merchantOrderRef, String providerTransactionRef, String providerMasterRef,
            String paymentUrl, String failureReason, LocalDateTime initiatedAt, LocalDateTime completedAt,
            LocalDateTime expiresAt
    ) {}

    public record MasterDetailDto(
            Long id, String masterRef, String originalOrderRef, String transactionMode, String ownershipStatus,
            String organizationId, String customerName, String customerEmail, String customerPhone,
            BigDecimal billAmount, String currencyCode, BigDecimal paidAmount, BigDecimal refundedAmount,
            BigDecimal netPaidAmount, BigDecimal remainingAmount, BigDecimal overpaidAmount,
            String status, String paymentMethodSummary, LocalDateTime createdAt, LocalDateTime completedAt,
            SplitDetailDto split, List<AttemptItemDto> attempts
    ) {}
}
