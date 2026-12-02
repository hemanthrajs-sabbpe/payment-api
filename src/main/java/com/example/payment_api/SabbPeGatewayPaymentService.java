package com.example.payment_api;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@Service
public class SabbPeGatewayPaymentService {

    private static final Logger log =
            LoggerFactory.getLogger(SabbPeGatewayPaymentService.class);

    private static final String DEFAULT_PRODUCT_INFO = "SabbPe Universal QR Payment";
    private static final String GATEWAY_PROVIDER_NAME = "SABBPE_GATEWAY";

    @Value("${sabbpe.gateway.merchant-name:PBL SIAN}")
    private String defaultMerchantName;

    @Value("${sabbpe.gateway.merchant-email:strangerock144@gmail.com}")
    private String defaultMerchantEmail;

    @Value("${sabbpe.gateway.merchant-phone:9999999998}")
    private String defaultMerchantPhone;

    private final PaymentRepository paymentRepository;
    private final PaymentSplitAllocationRepository allocationRepository;
    private final PaymentSplitService paymentSplitService;
    private final SabbPePaymentService sabbPePaymentService;
    private final PaymentAttemptRepository attemptRepository;
    private final MasterTransactionService masterTransactionService;
    private final PaymentReceiptTokenService receiptTokenService;

    public SabbPeGatewayPaymentService(
            PaymentRepository paymentRepository,
            PaymentSplitAllocationRepository allocationRepository,
            PaymentSplitService paymentSplitService,
            SabbPePaymentService sabbPePaymentService,
            PaymentAttemptRepository attemptRepository,
            MasterTransactionService masterTransactionService,
            PaymentReceiptTokenService receiptTokenService) {
        this.paymentRepository = paymentRepository;
        this.allocationRepository = allocationRepository;
        this.paymentSplitService = paymentSplitService;
        this.sabbPePaymentService = sabbPePaymentService;
        this.attemptRepository = attemptRepository;
        this.masterTransactionService = masterTransactionService;
        this.receiptTokenService = receiptTokenService;
    }

    @Transactional
    public SabbPeGatewayPaymentResponse initiateGatewayPayment(SabbPeGatewayPaymentRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Payment request cannot be null");
        }
        if (request.getAmount() == null || request.getAmount() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero");
        }

        String customerName = resolveValue(request.getCustomerName(), defaultMerchantName, "Customer");
        String customerEmail = resolveValue(request.getCustomerEmail(), defaultMerchantEmail, "strangerock144@gmail.com");
        String customerPhone = resolveValue(request.getCustomerPhone(), defaultMerchantPhone, "9999999998");
        String productInfo = resolveValue(request.getProductInfo(), DEFAULT_PRODUCT_INFO, DEFAULT_PRODUCT_INFO);

        String phoneDigits = normalizePhone(customerPhone);
        log.info("Initiating authentic SabbPe Gateway payment for amount: {}", request.getAmount());

        try {
            SabbPePaymentRequest pblRequest = new SabbPePaymentRequest();
            pblRequest.setAmount(BigDecimal.valueOf(request.getAmount()));
            pblRequest.setCustomerName(customerName);
            pblRequest.setEmail(customerEmail);
            pblRequest.setPhone(phoneDigits);
            pblRequest.setProductInfo(productInfo);
            pblRequest.setMasterTransactionId(request.getMasterTransactionId());
            pblRequest.setMasterRef(request.getMasterRef());
            pblRequest.setOriginalOrderRef(request.getOriginalOrderRef());
            pblRequest.setIdempotencyKey(request.getIdempotencyKey());
            pblRequest.setOrganizationId(request.getOrganizationId());
            pblRequest.setSupersedePending(request.getSupersedePending());

            Map<String, Object> pblResult = sabbPePaymentService.preparePayment(pblRequest);
            Long createdId = ((Number) pblResult.get("paymentId")).longValue();
            Payment createdPayment = paymentRepository.findByIdForUpdate(createdId)
                    .orElseThrow(() -> new IllegalStateException("Payment not found after initiation"));

            createdPayment.setGatewayProvider(GATEWAY_PROVIDER_NAME);
            createdPayment.setPaymentMethod("QR");
            paymentRepository.save(createdPayment);

            PaymentAttempt attempt = attemptRepository.findByPaymentIdForUpdate(createdId).orElse(null);
            if (attempt != null) {
                attempt.setGatewayProvider(GATEWAY_PROVIDER_NAME);
                attempt.setPaymentMethod("QR");
                attemptRepository.save(attempt);
            }

            return buildGatewayResponse(createdPayment, attempt, pblResult);
        } catch (Exception ex) {
            log.error("Failed to generate authentic SabbPe payment: {}", ex.getMessage(), ex);
            throw new SabbPeIntegrationException("Failed to initiate SabbPe payment: " + ex.getMessage(), ex);
        }
    }

    @Transactional
    public SabbPeGatewayPaymentResponse initiateGatewayPaymentForAllocation(
            Long splitId, Long allocationId, String customerEmail, String customerPhone) {

        if (splitId == null || allocationId == null) {
            throw new IllegalArgumentException("splitId and allocationId are required");
        }

        paymentSplitService.authorizeSplitAccess(splitId);

        PaymentSplitAllocation allocation = allocationRepository.findByIdAndSplitIdForUpdate(allocationId, splitId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Allocation #" + allocationId + " not found for split #" + splitId));

        if ("SUCCESS".equalsIgnoreCase(allocation.getStatus())) {
            throw new IllegalStateException("Allocation #" + allocationId + " is already paid");
        }

        if (allocation.getPaymentId() != null) {
            Optional<Payment> existingPaymentOpt = paymentRepository.findById(allocation.getPaymentId());
            if (existingPaymentOpt.isPresent()) {
                Payment existingPayment = existingPaymentOpt.get();
                if ("PENDING".equalsIgnoreCase(existingPayment.getStatus())
                        && GATEWAY_PROVIDER_NAME.equalsIgnoreCase(existingPayment.getGatewayProvider())
                        && existingPayment.getPaymentUrl() != null
                        && !existingPayment.getPaymentUrl().trim().isEmpty()) {
                    log.info("Reusing existing pending Gateway payment #{} for allocation #{}", existingPayment.getId(), allocationId);
                    PaymentAttempt att = attemptRepository.findByPaymentId(existingPayment.getId()).orElse(null);
                    return buildGatewayResponse(existingPayment, att, Map.of());
                }
            }
        }

        String resolvedName = resolveValue(allocation.getParticipantName(), defaultMerchantName, "Participant");
        String resolvedEmail = resolveValue(customerEmail, defaultMerchantEmail, "strangerock144@gmail.com");
        String resolvedPhone = normalizePhone(resolveValue(customerPhone, defaultMerchantPhone, "9999999998"));
        String productInfo = "Split " + splitId + " Allocation " + allocationId + " " + resolvedName;

        SabbPePaymentRequest pblRequest = new SabbPePaymentRequest();
        pblRequest.setAmount(allocation.getAllocationAmount());
        pblRequest.setCustomerName(resolvedName);
        pblRequest.setEmail(resolvedEmail);
        pblRequest.setPhone(resolvedPhone);
        pblRequest.setProductInfo(productInfo);
        pblRequest.setSplitId(splitId);
        pblRequest.setAllocationId(allocationId);

        Map<String, Object> pblResult = sabbPePaymentService.preparePayment(pblRequest);
        Long createdId = ((Number) pblResult.get("paymentId")).longValue();
        Payment createdPayment = paymentRepository.findByIdForUpdate(createdId)
                .orElseThrow(() -> new IllegalStateException("Payment not found after allocation gateway initiation"));

        createdPayment.setGatewayProvider(GATEWAY_PROVIDER_NAME);
        createdPayment.setPaymentMethod("QR");
        paymentRepository.save(createdPayment);

        PaymentAttempt attempt = attemptRepository.findByPaymentIdForUpdate(createdId).orElse(null);
        if (attempt != null) {
            attempt.setGatewayProvider(GATEWAY_PROVIDER_NAME);
            attempt.setPaymentMethod("QR");
            attemptRepository.save(attempt);
        }

        return buildGatewayResponse(createdPayment, attempt, pblResult);
    }

    private SabbPeGatewayPaymentResponse buildGatewayResponse(
            Payment payment,
            PaymentAttempt attempt,
            Map<String, Object> extra) {
        String merchantOrderRef = payment.getMerchantOrderRef();
        String upiUri = String.format(
                Locale.US,
                "upi://pay?pa=sabbpeuat@fblpay&pn=SABBPE&mc=7322&tr=%s&am=%.2f&cu=INR&tn=%s",
                URLEncoder.encode(merchantOrderRef != null ? merchantOrderRef : "", StandardCharsets.UTF_8),
                payment.getAmount(),
                URLEncoder.encode("SABBPE Payment", StandardCharsets.UTF_8)
        );

        SabbPeGatewayPaymentResponse resp = new SabbPeGatewayPaymentResponse(
                payment.getId(),
                payment.getMerchantOrderRef(),
                payment.getPaymentUrl(),
                payment.getAmount(),
                payment.getStatus(),
                payment.getPblOrderRef()
        );
        resp.setUpiQrString(upiUri);
        resp.setVpa("sabbpeuat@fblpay");
        resp.setMcc("7322");

        if (attempt != null) {
            resp.setMasterTransactionId(attempt.getMasterTransactionId());
            resp.setAttemptNumber(attempt.getAttemptNumber());
        } else if (extra.get("masterTransactionId") instanceof Number n) {
            resp.setMasterTransactionId(n.longValue());
        }
        if (extra.get("masterRef") instanceof String mr) {
            resp.setMasterRef(mr);
        }
        if (receiptTokenService != null) {
            resp.setReceiptToken(receiptTokenService.generateReceiptToken(payment));
        }
        return resp;
    }

    private String normalizePhone(String customerPhone) {
        String phoneDigits = customerPhone.replaceAll("\\D", "");
        if (phoneDigits.length() == 12 && phoneDigits.startsWith("91")) {
            return phoneDigits.substring(2);
        }
        if (phoneDigits.length() != 10) {
            return "9999999998";
        }
        return phoneDigits;
    }

    private String resolveValue(String primary, String secondary, String fallback) {
        if (primary != null && !primary.trim().isEmpty()) {
            return primary.trim();
        }
        if (secondary != null && !secondary.trim().isEmpty()) {
            return secondary.trim();
        }
        return fallback;
    }
}
