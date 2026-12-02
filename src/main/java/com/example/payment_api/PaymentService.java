package com.example.payment_api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final EasebuzzService easebuzzService;
    private final PaymentSplitAllocationRepository allocationRepository;
    private final PaymentSplitService paymentSplitService;
    private final MasterTransactionService masterTransactionService;
    private final PaymentAttemptRepository attemptRepository;
    private final TransactionLockCoordinator lockCoordinator;
    private final PaymentReceiptTokenService receiptTokenService;

    @Value("${payment.callback.secret}")
    private String callbackSecret;

    @Value("${easebuzz.success-url:http://localhost:8080/api/payments/easebuzz/response}")
    private String successUrl;

    @Value("${easebuzz.failure-url:http://localhost:8080/api/payments/easebuzz/response}")
    private String failureUrl;

    public PaymentService(
            PaymentRepository paymentRepository,
            EasebuzzService easebuzzService,
            PaymentSplitAllocationRepository allocationRepository,
            PaymentSplitService paymentSplitService,
            MasterTransactionService masterTransactionService,
            PaymentAttemptRepository attemptRepository,
            TransactionLockCoordinator lockCoordinator,
            PaymentReceiptTokenService receiptTokenService) {
        this.paymentRepository = paymentRepository;
        this.easebuzzService = easebuzzService;
        this.allocationRepository = allocationRepository;
        this.paymentSplitService = paymentSplitService;
        this.masterTransactionService = masterTransactionService;
        this.attemptRepository = attemptRepository;
        this.lockCoordinator = lockCoordinator;
        this.receiptTokenService = receiptTokenService;
    }

    // CREATE PAYMENT: client-supplied status is not trusted.
    @Transactional
    public Payment createPayment(PaymentRequest request) {
        BigDecimal bill = BigDecimal.valueOf(request.getAmount()).setScale(2, RoundingMode.HALF_UP);
        MasterTransactionService.MasterCreateResult masterRes =
                masterTransactionService.createOrGetStandaloneMaster(
                        bill,
                        "INR",
                        request.getOriginalOrderRef(),
                        request.getIdempotencyKey(),
                        request.getOrganizationId(),
                        null,
                        request.getCustomerName(),
                        null,
                        null
                );

        MasterTransactionService.AttemptReservation reservation =
                masterTransactionService.reserveAttempt(
                        masterRes.master().getId(),
                        null,
                        "MANUAL",
                        "MANUAL",
                        bill,
                        request.getCustomerName(),
                        null,
                        null,
                        false,
                        false,
                        null
                );
        return reservation.payment();
    }

    // GET AUTHORIZED PAYMENTS (scoped to current user / active orgs, excluding LEGACY_UNASSIGNED)
    public List<Payment> getAllPayments() {
        return masterTransactionService.getAuthorizedPaymentsForCurrentUser();
    }

    // GET PAYMENT BY ID
    public Payment getPaymentById(Long id) {
        return paymentRepository.findById(id)
                .orElseThrow(() -> new PaymentNotFoundException(id));
    }

    // UPDATE PAYMENT: ordinary API requests cannot change payment status.
    @Transactional
    public Payment updatePayment(Long id, PaymentRequest request) {
        Payment existingPayment = paymentRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new PaymentNotFoundException(id));
        masterTransactionService.authorizePaymentAccess(existingPayment);

        if (hasGatewayReference(existingPayment)) {
            throw new IllegalStateException(
                    "Gateway-linked payments cannot be edited through the general update endpoint");
        }

        if ("SUCCESS".equalsIgnoreCase(normalizeStatus(existingPayment.getStatus()))) {
            throw new IllegalStateException("A successful payment cannot be edited");
        }

        existingPayment.setCustomerName(request.getCustomerName());
        existingPayment.setAmount(request.getAmount());
        return paymentRepository.save(existingPayment);
    }

    // DELETE PAYMENT
    @Transactional
    public void deletePayment(Long id) {
        Payment existingPayment = paymentRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new PaymentNotFoundException(id));
        masterTransactionService.authorizePaymentAccess(existingPayment);

        if (hasGatewayReference(existingPayment)
                || "SUCCESS".equalsIgnoreCase(normalizeStatus(existingPayment.getStatus()))) {
            throw new IllegalStateException(
                    "Gateway-linked or successful payment records cannot be deleted through this endpoint");
        }
        if (attemptRepository.findByPaymentId(id).isPresent()) {
            throw new IllegalStateException(
                    "Ledger-linked payment attempts cannot be deleted; historical audit trail must be preserved");
        }

        paymentRepository.delete(existingPayment);
    }

    // INITIATE EASEBUZZ SANDBOX PAYMENT
    public Map<String, Object> initiateEasebuzzPayment(EasebuzzPaymentRequest request) {
        MasterTransaction master = resolveOrCreateStandaloneMaster(request);
        boolean supersedePending = Boolean.TRUE.equals(request.getSupersedePending());
        return executeEasebuzzAttempt(master, request, supersedePending);
    }

    // REGENERATE / RETRY EASEBUZZ PAYMENT ON SAME MASTER TRANSACTION
    public Map<String, Object> regenerateEasebuzzPayment(Long previousPaymentId, EasebuzzPaymentRequest request) {
        Payment previous = paymentRepository.findById(previousPaymentId)
                .orElseThrow(() -> new PaymentNotFoundException(previousPaymentId));
        masterTransactionService.authorizePaymentAccess(previous);

        PaymentAttempt prevAttempt = attemptRepository.findByPaymentId(previousPaymentId)
                .orElseThrow(() -> new IllegalStateException(
                        "Payment #" + previousPaymentId + " is not linked to a master transaction."));

        if ("SUCCESS".equalsIgnoreCase(previous.getStatus()) || "REFUNDED".equalsIgnoreCase(previous.getStatus())) {
            throw new IllegalStateException("Payment #" + previousPaymentId + " is already " + previous.getStatus() + ".");
        }

        MasterTransaction master = masterTransactionService.resolveMasterByIdOrRef(
                String.valueOf(prevAttempt.getMasterTransactionId()));

        if (prevAttempt.getAllocationId() != null && master.getSplitId() != null) {
            return paymentSplitService.initiateEasebuzzAllocationPayment(
                    master.getSplitId(),
                    prevAttempt.getAllocationId(),
                    request.getEmail(),
                    request.getPhone()
            );
        }

        return executeEasebuzzAttempt(master, request, true);
    }

    private MasterTransaction resolveOrCreateStandaloneMaster(EasebuzzPaymentRequest request) {
        if (request.getMasterTransactionId() != null) {
            MasterTransaction m = masterTransactionService.resolveMasterByIdOrRef(
                    String.valueOf(request.getMasterTransactionId()));
            masterTransactionService.authorizeMasterAccess(m);
            return m;
        }
        if (isNotBlank(request.getMasterRef())) {
            MasterTransaction m = masterTransactionService.resolveMasterByIdOrRef(request.getMasterRef());
            masterTransactionService.authorizeMasterAccess(m);
            return m;
        }
        return masterTransactionService.createOrGetStandaloneMaster(
                request.getAmount(),
                "INR",
                request.getOriginalOrderRef(),
                request.getIdempotencyKey(),
                request.getOrganizationId(),
                null,
                request.getFirstname(),
                request.getEmail(),
                request.getPhone()
        ).master();
    }

    private Map<String, Object> executeEasebuzzAttempt(
            MasterTransaction master,
            EasebuzzPaymentRequest request,
            boolean supersedePending) {

        BigDecimal amount = request.getAmount().setScale(2, RoundingMode.HALF_UP);
        if (amount.compareTo(master.getBillAmount().setScale(2, RoundingMode.HALF_UP)) != 0
                && MasterTransaction.MODE_STANDALONE.equals(master.getTransactionMode())) {
            throw new IllegalArgumentException(
                    "Attempt amount " + amount + " does not match master bill amount " + master.getBillAmount());
        }

        String transactionId = "TXN-" + UUID.randomUUID().toString().replace("-", "");
        MasterTransactionService.AttemptReservation reservation = masterTransactionService.reserveAttempt(
                master.getId(),
                null,
                "EASEBUZZ",
                "EASEBUZZ",
                amount,
                request.getFirstname(),
                null,
                transactionId,
                !supersedePending,
                supersedePending,
                null
        );

        Payment payment = reservation.payment();
        PaymentAttempt attempt = reservation.attempt();

        if (reservation.reused() && isNotBlank(payment.getPaymentUrl())) {
            return buildEasebuzzInitiationResponse(master, attempt, payment, payment.getPaymentUrl(),
                    "Existing active Easebuzz checkout reused.");
        }

        String merchantOrderRef = "EBZ-" + master.getId() + "-ATT-" + attempt.getAttemptNumber();
        payment.setMerchantOrderRef(merchantOrderRef);
        payment = paymentRepository.save(payment);

        try {
            String checkoutUrl = easebuzzService.initiatePayment(
                    transactionId,
                    amount,
                    request.getProductinfo(),
                    request.getFirstname(),
                    request.getEmail(),
                    request.getPhone(),
                    successUrl,
                    failureUrl
            );

            payment.setPaymentUrl(checkoutUrl);
            payment = paymentRepository.save(payment);
            masterTransactionService.markAttemptPending(payment.getId(), null, checkoutUrl, transactionId);

            return buildEasebuzzInitiationResponse(master, attempt, payment, checkoutUrl,
                    "Payment initiated. Complete checkout to continue.");
        } catch (RuntimeException ex) {
            masterTransactionService.markAttemptInitiationFailed(payment.getId(), ex.getMessage());
            throw ex;
        }
    }

    private Map<String, Object> buildEasebuzzInitiationResponse(
            MasterTransaction master,
            PaymentAttempt attempt,
            Payment payment,
            String checkoutUrl,
            String message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("paymentId", payment.getId());
        response.put("transactionId", payment.getTransactionId());
        response.put("merchantOrderRef", payment.getMerchantOrderRef());
        response.put("amount", attempt.getAttemptAmount());
        response.put("status", "PENDING");
        response.put("checkoutUrl", checkoutUrl);
        response.put("paymentUrl", checkoutUrl);
        response.put("masterTransactionId", master.getId());
        response.put("masterRef", master.getMasterRef());
        response.put("attemptNumber", attempt.getAttemptNumber());
        if (receiptTokenService != null) {
            response.put("receiptToken", receiptTokenService.generateReceiptToken(payment));
        }
        response.put("message", message);
        return response;
    }

    // EXISTING CUSTOM CALLBACK — retained, constant-time secret check, cannot declare SUCCESS.
    @Transactional
    public Payment updatePaymentStatus(PaymentCallbackRequest request) {
        if (callbackSecret == null || request.getSecret() == null
                || !MessageDigest.isEqual(
                        callbackSecret.getBytes(StandardCharsets.UTF_8),
                        request.getSecret().getBytes(StandardCharsets.UTF_8))) {
            throw new InvalidCallbackSecretException();
        }

        TransactionLockCoordinator.LockedBundle locks =
                lockCoordinator.acquireLocksForPayment(request.getPaymentId(), null);
        Payment payment = locks.payment();
        if (payment == null) {
            throw new PaymentNotFoundException(request.getPaymentId());
        }

        String requestedStatus = normalizeStatus(request.getStatus());
        String currentStatus = normalizeStatus(payment.getStatus());

        if ("SUCCESS".equals(requestedStatus)) {
            throw new IllegalArgumentException(
                    "SUCCESS must be established through a verified payment-gateway callback or status check");
        }

        if (!"FAILED".equals(requestedStatus)
                && !"CANCELLED".equals(requestedStatus)
                && !"TIMEOUT".equals(requestedStatus)) {
            throw new IllegalArgumentException("Unsupported callback payment status");
        }

        if ("SUCCESS".equals(currentStatus) || "REFUNDED".equals(currentStatus)) {
            return payment;
        }

        payment.setStatus(requestedStatus);
        Payment saved = paymentRepository.save(payment);
        masterTransactionService.syncAttemptAndMasterForPayment(
                saved.getId(), requestedStatus, null, null, null, "Callback marked " + requestedStatus);

        if (locks.allocation() != null) {
            paymentSplitService.recordFailedPayment(
                    locks.allocation().getSplitId(),
                    locks.allocation().getId(),
                    saved.getId(),
                    requestedStatus
            );
        }
        return saved;
    }

    // PROCESS EASEBUZZ CALLBACK
    @Transactional
    public Payment processEasebuzzCallback(EasebuzzCallbackRequest callback) {
        if (!easebuzzService.verifyCallback(callback)) {
            throw new IllegalArgumentException("Invalid Easebuzz callback hash");
        }

        if (callback.getTxnid() == null || callback.getTxnid().isBlank()
                || callback.getAmount() == null || callback.getAmount().isBlank()
                || callback.getStatus() == null || callback.getStatus().isBlank()) {
            throw new IllegalArgumentException("Easebuzz callback is missing required transaction fields");
        }

        Payment lookup = paymentRepository.findByTransactionId(callback.getTxnid())
                .orElseThrow(() -> new IllegalArgumentException("Payment transaction not found"));

        TransactionLockCoordinator.LockedBundle locks =
                lockCoordinator.acquireLocksForPayment(lookup.getId(), null);
        Payment payment = locks.payment();
        if (payment == null) {
            throw new PaymentNotFoundException(lookup.getId());
        }

        final BigDecimal receivedAmount;
        try {
            receivedAmount = new BigDecimal(callback.getAmount().trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid amount in Easebuzz callback", ex);
        }

        BigDecimal storedAmount = BigDecimal.valueOf(payment.getAmount());
        if (receivedAmount.compareTo(storedAmount) != 0) {
            throw new IllegalArgumentException("Payment amount does not match");
        }

        String result = callback.getStatus().trim().toLowerCase(Locale.ROOT);
        String currentStatus = normalizeStatus(payment.getStatus());

        if ("SUCCESS".equals(currentStatus)) {
            if ("success".equals(result)) {
                return payment;
            }
            throw new IllegalArgumentException(
                    "A successful payment cannot be downgraded by a later callback");
        }

        if ("success".equals(result)) {
            payment.setStatus("SUCCESS");
        } else if ("failure".equals(result) || "failed".equals(result)) {
            payment.setStatus("FAILED");
        } else {
            throw new IllegalArgumentException("Unrecognized Easebuzz payment status");
        }

        Payment savedPayment = paymentRepository.save(payment);

        masterTransactionService.syncAttemptAndMasterForPayment(
                savedPayment.getId(),
                savedPayment.getStatus(),
                savedPayment.getTransactionId(),
                null,
                "EASEBUZZ",
                "FAILED".equals(savedPayment.getStatus()) ? "Easebuzz checkout failed" : null
        );

        PaymentSplitAllocation alloc = locks.allocation() != null
                ? locks.allocation()
                : allocationRepository.findByPaymentId(savedPayment.getId()).orElse(null);

        if (alloc != null && savedPayment.getId().equals(alloc.getPaymentId())) {
            if ("SUCCESS".equalsIgnoreCase(savedPayment.getStatus())) {
                paymentSplitService.recordSuccessfulPayment(
                        alloc.getSplitId(),
                        alloc.getId(),
                        savedPayment.getId()
                );
            } else if ("FAILED".equalsIgnoreCase(savedPayment.getStatus())) {
                paymentSplitService.recordFailedPayment(
                        alloc.getSplitId(),
                        alloc.getId(),
                        savedPayment.getId(),
                        "FAILED"
                );
            }
        }

        return savedPayment;
    }

    private boolean hasGatewayReference(Payment payment) {
        return isNotBlank(payment.getTransactionId())
                || isNotBlank(payment.getMerchantOrderRef())
                || isNotBlank(payment.getPblOrderRef());
    }

    private boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }

    private String normalizeStatus(String status) {
        return status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
    }
}
