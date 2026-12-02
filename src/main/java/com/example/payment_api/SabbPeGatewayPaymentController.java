package com.example.payment_api;

import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/sabbpe/gateway")
public class SabbPeGatewayPaymentController {

    private static final Logger log =
            LoggerFactory.getLogger(SabbPeGatewayPaymentController.class);

    private final SabbPeGatewayPaymentService gatewayPaymentService;
    private final PaymentRepository paymentRepository;
    private final PaymentSplitService paymentSplitService;
    private final PaymentSplitAllocationRepository allocationRepository;
    private final SabbPeStatusService sabbPeStatusService;
    private final TransactionLockCoordinator lockCoordinator;
    private final MasterTransactionService masterTransactionService;

    public SabbPeGatewayPaymentController(
            SabbPeGatewayPaymentService gatewayPaymentService,
            PaymentRepository paymentRepository,
            PaymentSplitService paymentSplitService,
            PaymentSplitAllocationRepository allocationRepository,
            SabbPeStatusService sabbPeStatusService,
            TransactionLockCoordinator lockCoordinator,
            MasterTransactionService masterTransactionService) {
        this.gatewayPaymentService = gatewayPaymentService;
        this.paymentRepository = paymentRepository;
        this.paymentSplitService = paymentSplitService;
        this.allocationRepository = allocationRepository;
        this.sabbPeStatusService = sabbPeStatusService;
        this.lockCoordinator = lockCoordinator;
        this.masterTransactionService = masterTransactionService;
    }

    @PostMapping("/splits/{splitId}/allocations/{allocationId}/pay")
    public ResponseEntity<SabbPeGatewayPaymentResponse> createGatewayPaymentForAllocation(
            @PathVariable Long splitId,
            @PathVariable Long allocationId,
            @RequestBody(required = false) Map<String, String> contactDetails) {

        paymentSplitService.authorizeSplitAccess(splitId);

        String email = contactDetails != null ? contactDetails.get("email") : null;
        String phone = contactDetails != null ? contactDetails.get("phone") : null;

        log.info("Request to create Gateway payment for Split #{} Allocation #{}", splitId, allocationId);
        SabbPeGatewayPaymentResponse response = gatewayPaymentService.initiateGatewayPaymentForAllocation(
                splitId, allocationId, email, phone);

        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @PostMapping("/payments")
    public ResponseEntity<SabbPeGatewayPaymentResponse> createGatewayPayment(
            @Valid @RequestBody SabbPeGatewayPaymentRequest request) {

        log.info("Received request to create SabbPe Gateway payment for amount: {}", request.getAmount());
        SabbPeGatewayPaymentResponse response = gatewayPaymentService.initiateGatewayPayment(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping("/payments/{id}")
    public ResponseEntity<Payment> getPaymentById(@PathVariable Long id) {
        return paymentRepository.findById(id)
                .map(p -> {
                    masterTransactionService.authorizePaymentAccess(p);
                    return ResponseEntity.ok(p);
                })
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    @GetMapping("/payments/by-order-ref/{merchantOrderRef}")
    public ResponseEntity<Payment> getPaymentByOrderRef(@PathVariable String merchantOrderRef) {
        return paymentRepository.findByMerchantOrderRef(merchantOrderRef)
                .map(p -> {
                    masterTransactionService.authorizePaymentAccess(p);
                    return ResponseEntity.ok(p);
                })
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    /**
     * SabbPe Gateway callback preserving the exact UAT payload contract while
     * refusing unverified SUCCESS outcomes:
     * - Verifies amount match (BigDecimal scale 2).
     * - Acquires canonical PESSIMISTIC_WRITE locks in transactional scope.
     * - Verifies authoritative status via SabbPeStatusService when pblOrderRef exists;
     *   if verification is unavailable, leaves payment PENDING for reconciliation.
     */
    @PostMapping("/callback")
    @Transactional
    public ResponseEntity<Map<String, String>> handleGatewayCallback(
            @RequestBody(required = false) SabbPeGatewayCallbackRequest callbackRequest) {

        if (callbackRequest == null || callbackRequest.getMerchantOrderRef() == null
                || callbackRequest.getMerchantOrderRef().trim().isEmpty()) {
            log.warn("Ignored malformed SabbPe Gateway callback: missing merchant_order_ref");
            return ResponseEntity.badRequest().body(Map.of("message", "merchant_order_ref is required"));
        }

        String merchantOrderRef = callbackRequest.getMerchantOrderRef().trim();
        Optional<Payment> lookupOpt = paymentRepository.findByMerchantOrderRef(merchantOrderRef);
        if (lookupOpt.isEmpty()) {
            log.warn("SabbPe Gateway callback received for unknown merchantOrderRef: {}", merchantOrderRef);
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Payment record not found"));
        }

        TransactionLockCoordinator.LockedBundle locks =
                lockCoordinator.acquireLocksForPayment(lookupOpt.get().getId(), null);
        Payment payment = locks.payment() != null ? locks.payment() : lookupOpt.get();

        // Exact BigDecimal amount validation when amount is provided
        if (callbackRequest.getAmount() != null) {
            BigDecimal stored = BigDecimal.valueOf(payment.getAmount()).setScale(2, RoundingMode.HALF_UP);
            BigDecimal incoming = BigDecimal.valueOf(callbackRequest.getAmount()).setScale(2, RoundingMode.HALF_UP);
            if (stored.compareTo(incoming) != 0) {
                log.error("Amount mismatch in Gateway callback for {}. Expected: {}, Received: {}",
                        merchantOrderRef, stored, incoming);
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", "Amount mismatch"));
            }
        }

        // Preserve external SabbPe Gateway master_transaction_id untouched for external ref
        String externalMasterRef = callbackRequest.getMasterTransactionId() != null
                && !callbackRequest.getMasterTransactionId().isBlank()
                ? callbackRequest.getMasterTransactionId().trim()
                : null;
        if (externalMasterRef != null && isBlank(payment.getMasterTransactionId())) {
            payment.setMasterTransactionId(externalMasterRef);
        }
        String paymentMethod = callbackRequest.getPaymentMethod() != null
                && !callbackRequest.getPaymentMethod().isBlank()
                ? callbackRequest.getPaymentMethod().trim()
                : null;
        if (paymentMethod != null && isBlank(payment.getPaymentMethod())) {
            payment.setPaymentMethod(paymentMethod);
        }

        String incomingStatus = callbackRequest.getStatus() != null
                ? callbackRequest.getStatus().trim().toUpperCase(Locale.ROOT)
                : "";
        String currentStatus = payment.getStatus() != null
                ? payment.getStatus().trim().toUpperCase(Locale.ROOT)
                : "";

        // Never accept an unverified SUCCESS (or REFUNDED) without server-to-server verification
        if (isBlank(payment.getPblOrderRef())) {
            paymentRepository.save(payment);
            log.warn("Gateway callback for payment #{} cannot be server-verified (missing pblOrderRef); keeping status {}",
                    payment.getId(), payment.getStatus());
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                    "status", "PENDING_VERIFICATION",
                    "paymentStatus", payment.getStatus(),
                    "merchantOrderRef", merchantOrderRef,
                    "message", "Verification unavailable; left pending for reconciliation."
            ));
        }

        final SabbPeStatusService.SabbPePaymentStatusResponse verifiedStatus;
        try {
            verifiedStatus = sabbPeStatusService.getVerifiedPaymentStatus(payment);
        } catch (RuntimeException ex) {
            paymentRepository.save(payment);
            log.warn("Gateway status verification unavailable for payment #{}; leaving status {} for reconciliation",
                    payment.getId(), payment.getStatus());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                    "status", "VERIFICATION_UNAVAILABLE",
                    "paymentStatus", payment.getStatus(),
                    "merchantOrderRef", merchantOrderRef,
                    "message", "Unable to verify status with SabbPe; left pending for reconciliation."
            ));
        }

        String authoritativeStatus = verifiedStatus != null && verifiedStatus.paymentStatus() != null
                ? verifiedStatus.paymentStatus().trim().toUpperCase(Locale.ROOT)
                : "";

        if ("SUCCESS".equals(authoritativeStatus)) {
            if ("SUCCESS".equals(currentStatus)) {
                paymentRepository.save(payment);
                masterTransactionService.syncAttemptAndMasterForPayment(
                        payment.getId(), "SUCCESS", payment.getTransactionId(),
                        externalMasterRef != null ? externalMasterRef : verifiedStatus.masterTransactionId(),
                        paymentMethod, null);
                return ResponseEntity.ok(Map.of("status", "SUCCESS", "message", "Already confirmed"));
            }

            payment.setStatus("SUCCESS");
            if (isBlank(payment.getTransactionId()) && verifiedStatus.masterTransactionId() != null
                    && !verifiedStatus.masterTransactionId().isBlank()) {
                payment.setTransactionId(verifiedStatus.masterTransactionId().trim());
            }
            paymentRepository.save(payment);

            masterTransactionService.syncAttemptAndMasterForPayment(
                    payment.getId(),
                    "SUCCESS",
                    payment.getTransactionId(),
                    externalMasterRef != null ? externalMasterRef : verifiedStatus.masterTransactionId(),
                    paymentMethod != null ? paymentMethod : "QR",
                    null
            );

            Optional<PaymentSplitAllocation> allocOpt = allocationRepository.findByPaymentId(payment.getId());
            if (allocOpt.isPresent()) {
                PaymentSplitAllocation alloc = allocOpt.get();
                paymentSplitService.recordSuccessfulPayment(alloc.getSplitId(), alloc.getId(), payment.getId());
            }

            return ResponseEntity.ok(Map.of(
                    "status", "OK",
                    "paymentStatus", "SUCCESS",
                    "merchantOrderRef", merchantOrderRef
            ));
        }

        if ("REFUNDED".equals(authoritativeStatus)) {
            if (!"SUCCESS".equals(currentStatus) && !"REFUNDED".equals(currentStatus)) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                        "message", "Refund reported for non-SUCCESS payment; manual reconciliation required"));
            }
            String refundRef = externalMasterRef != null
                    ? "GW-REF-" + externalMasterRef
                    : (!isBlank(verifiedStatus.masterTransactionId())
                        ? "GW-REF-" + verifiedStatus.masterTransactionId().trim()
                        : "GW-REF-PAY-" + payment.getId());
            masterTransactionService.applyVerifiedRefund(
                    payment.getId(),
                    refundRef,
                    BigDecimal.valueOf(payment.getAmount()),
                    "SABBPE_GATEWAY_CALLBACK_VERIFIED"
            );
            return ResponseEntity.ok(Map.of(
                    "status", "OK",
                    "paymentStatus", "REFUNDED",
                    "merchantOrderRef", merchantOrderRef
            ));
        }

        if ("PENDING".equals(authoritativeStatus)) {
            paymentRepository.save(payment);
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                    "status", "PENDING",
                    "paymentStatus", "SUCCESS".equals(currentStatus) ? "SUCCESS" : "PENDING",
                    "merchantOrderRef", merchantOrderRef,
                    "message", "Gateway status remains PENDING (callback claimed " + incomingStatus + ")."
            ));
        }

        if (java.util.List.of("FAILED", "CANCELLED", "TIMEOUT").contains(authoritativeStatus)) {
            if ("SUCCESS".equals(currentStatus) || "REFUNDED".equals(currentStatus)) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                        "message", "Payment is already " + currentStatus + "; cannot downgrade."));
            }
            payment.setStatus(authoritativeStatus);
            paymentRepository.save(payment);
            masterTransactionService.syncAttemptAndMasterForPayment(
                    payment.getId(), authoritativeStatus, null, externalMasterRef, paymentMethod,
                    "Gateway verified " + authoritativeStatus);

            Optional<PaymentSplitAllocation> allocOpt = allocationRepository.findByPaymentId(payment.getId());
            if (allocOpt.isPresent()) {
                PaymentSplitAllocation alloc = allocOpt.get();
                paymentSplitService.recordFailedPayment(
                        alloc.getSplitId(), alloc.getId(), payment.getId(), authoritativeStatus);
            }
            return ResponseEntity.ok(Map.of(
                    "status", "OK",
                    "paymentStatus", authoritativeStatus,
                    "merchantOrderRef", merchantOrderRef
            ));
        }

        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                "message", "Unsupported verified gateway status: " + authoritativeStatus));
    }

    private boolean isBlank(String val) {
        return val == null || val.isBlank();
    }
}
