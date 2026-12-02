package com.example.payment_api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/master-transactions")
public class MasterTransactionController {

    private final MasterTransactionService masterTransactionService;
    private final PaymentService paymentService;
    private final SabbPePaymentService sabbPePaymentService;
    private final SabbPeGatewayPaymentService sabbPeGatewayPaymentService;
    private final PaymentSplitService paymentSplitService;
    private final QrSimulatorService qrSimulatorService;

    public MasterTransactionController(
            MasterTransactionService masterTransactionService,
            PaymentService paymentService,
            SabbPePaymentService sabbPePaymentService,
            SabbPeGatewayPaymentService sabbPeGatewayPaymentService,
            PaymentSplitService paymentSplitService,
            QrSimulatorService qrSimulatorService) {
        this.masterTransactionService = masterTransactionService;
        this.paymentService = paymentService;
        this.sabbPePaymentService = sabbPePaymentService;
        this.sabbPeGatewayPaymentService = sabbPeGatewayPaymentService;
        this.paymentSplitService = paymentSplitService;
        this.qrSimulatorService = qrSimulatorService;
    }

    @PostMapping
    public ResponseEntity<MasterTransactionService.MasterDetailDto> createOrGetMaster(
            @Valid @RequestBody CreateMasterRequest request) {

        MasterTransactionService.MasterCreateResult result =
                masterTransactionService.createOrGetStandaloneMaster(
                        request.billAmount(),
                        request.currencyCode(),
                        request.originalOrderRef(),
                        request.idempotencyKey(),
                        request.organizationId(),
                        request.branchId(),
                        request.customerName(),
                        request.customerEmail(),
                        request.customerPhone()
                );

        MasterTransactionService.MasterDetailDto detail =
                masterTransactionService.getMasterTransactionDetail(String.valueOf(result.master().getId()));
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(detail);
    }

    @GetMapping
    public ResponseEntity<MasterTransactionService.MasterPageResponse> listMasterTransactions(
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "provider", required = false) String provider,
            @RequestParam(value = "method", required = false) String method,
            @RequestParam(value = "mode", required = false) String mode,
            @RequestParam(value = "fromDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate fromDate,
            @RequestParam(value = "toDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate toDate,
            @RequestParam(value = "search", required = false) String search) {

        return ResponseEntity.ok(
                masterTransactionService.queryMasterTransactions(
                        page, size, status, provider, method, mode, fromDate, toDate, search));
    }

    @GetMapping("/all-payments")
    public ResponseEntity<MasterTransactionService.AllPaymentsPageResponse> getAllPayments(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String provider,
            @RequestParam(required = false) String method,
            @RequestParam(required = false) LocalDate fromDate,
            @RequestParam(required = false) LocalDate toDate,
            @RequestParam(required = false) String search) {
        return ResponseEntity.ok(masterTransactionService.queryAllPayments(
                page, size, status, provider, method, fromDate, toDate, search));
    }

    @GetMapping("/{masterIdOrRef}")
    public ResponseEntity<MasterTransactionService.MasterDetailDto> getMasterTransactionDetail(
            @PathVariable String masterIdOrRef) {
        return ResponseEntity.ok(masterTransactionService.getMasterTransactionDetail(masterIdOrRef));
    }

    @PostMapping("/{masterIdOrRef}/retry")
    public ResponseEntity<Map<String, Object>> retryOrSwitchGateway(
            @PathVariable String masterIdOrRef,
            @RequestBody RetryAttemptRequest request) {

        MasterTransaction master = masterTransactionService.resolveMasterByIdOrRef(masterIdOrRef);
        masterTransactionService.authorizeMasterAccess(master);

        if ("PAID".equalsIgnoreCase(master.getStatus()) || "OVERPAID".equalsIgnoreCase(master.getStatus())) {
            throw new IllegalStateException("Master transaction " + master.getMasterRef() + " is already settled.");
        }

        String provider = request.gatewayProvider() != null
                ? request.gatewayProvider().trim().toUpperCase(Locale.ROOT)
                : "SABBPE_PBL";

        if (MasterTransaction.MODE_SPLIT.equals(master.getTransactionMode())) {
            if (request.allocationId() == null || master.getSplitId() == null) {
                throw new IllegalArgumentException("allocationId is required to retry a split master transaction.");
            }
            Long splitId = master.getSplitId();
            Long allocationId = request.allocationId();

            return switch (provider) {
                case "EASEBUZZ" -> ResponseEntity.ok(
                        paymentSplitService.initiateEasebuzzAllocationPayment(
                                splitId, allocationId, request.customerEmail(), request.customerPhone()));
                case "SABBPE_GATEWAY" -> ResponseEntity.status(HttpStatus.CREATED)
                        .body(gatewayResponseMap(sabbPeGatewayPaymentService.initiateGatewayPaymentForAllocation(
                                splitId, allocationId, request.customerEmail(), request.customerPhone())));
                case "QR_SIMULATOR" -> {
                    QrSimulatorService.QrInitiationResult sim =
                            qrSimulatorService.initiateAllocationQr(splitId, allocationId);
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("masterTransactionId", master.getId());
                    out.put("masterRef", master.getMasterRef());
                    out.put("splitId", sim.splitId());
                    out.put("allocationId", sim.allocationId());
                    out.put("paymentId", sim.paymentId());
                    out.put("scanUrl", sim.scanUrl());
                    out.put("token", sim.qrToken());
                    out.put("expiresAt", sim.expiresAt());
                    out.put("gatewayProvider", "QR_SIMULATOR");
                    yield ResponseEntity.ok(out);
                }
                case "SABBPE_PBL" -> {
                    PaymentSplitAllocation alloc = paymentSplitService.getAllocationsForCurrentUser(splitId).stream()
                            .filter(a -> allocationId.equals(a.getId()))
                            .findFirst()
                            .orElseThrow(() -> new IllegalArgumentException("Allocation not found: " + allocationId));
                    SabbPePaymentRequest pbl = new SabbPePaymentRequest();
                    pbl.setAmount(alloc.getAllocationAmount());
                    pbl.setCustomerName(alloc.getParticipantName());
                    pbl.setEmail(nonBlankOrDefault(request.customerEmail(), "customer@example.com"));
                    pbl.setPhone(nonBlankOrDefault(request.customerPhone(), "9876543210"));
                    pbl.setProductInfo("Split " + splitId + " Alloc " + allocationId);
                    pbl.setSplitId(splitId);
                    pbl.setAllocationId(allocationId);
                    pbl.setSupersedePending(true);
                    yield ResponseEntity.ok(sabbPePaymentService.preparePayment(pbl));
                }
                default -> throw new IllegalArgumentException("Unsupported gateway provider: " + provider);
            };
        }

        // Standalone master retry / gateway switch
        String custName = nonBlankOrDefault(request.customerName(),
                nonBlankOrDefault(master.getCustomerName(), "Customer"));
        String custEmail = nonBlankOrDefault(request.customerEmail(),
                nonBlankOrDefault(master.getCustomerEmail(), "customer@example.com"));
        String custPhone = normalize10Digits(nonBlankOrDefault(request.customerPhone(),
                nonBlankOrDefault(master.getCustomerPhone(), "9876543210")));
        String productInfo = nonBlankOrDefault(request.productInfo(),
                "Order " + nonBlankOrDefault(master.getOriginalOrderRef(), master.getMasterRef()));

        return switch (provider) {
            case "EASEBUZZ" -> {
                EasebuzzPaymentRequest ebz = new EasebuzzPaymentRequest();
                ebz.setMasterTransactionId(master.getId());
                ebz.setAmount(master.getBillAmount());
                ebz.setFirstname(custName);
                ebz.setEmail(custEmail);
                ebz.setPhone(custPhone);
                ebz.setProductinfo(productInfo.replaceAll("[^a-zA-Z0-9 ]", " ").trim());
                ebz.setSupersedePending(true);
                yield ResponseEntity.ok(paymentService.initiateEasebuzzPayment(ebz));
            }
            case "SABBPE_GATEWAY" -> {
                SabbPeGatewayPaymentRequest gw = new SabbPeGatewayPaymentRequest();
                gw.setMasterTransactionId(master.getId());
                gw.setAmount(master.getBillAmount().doubleValue());
                gw.setCustomerName(custName);
                gw.setCustomerEmail(custEmail);
                gw.setCustomerPhone(custPhone);
                gw.setProductInfo(productInfo);
                gw.setSupersedePending(true);
                yield ResponseEntity.status(HttpStatus.CREATED)
                        .body(gatewayResponseMap(sabbPeGatewayPaymentService.initiateGatewayPayment(gw)));
            }
            case "SABBPE_PBL" -> {
                SabbPePaymentRequest pbl = new SabbPePaymentRequest();
                pbl.setMasterTransactionId(master.getId());
                pbl.setAmount(master.getBillAmount());
                pbl.setCustomerName(custName);
                pbl.setEmail(custEmail);
                pbl.setPhone(custPhone);
                pbl.setProductInfo(productInfo);
                pbl.setSupersedePending(true);
                yield ResponseEntity.ok(sabbPePaymentService.preparePayment(pbl));
            }
            case "QR_SIMULATOR" -> {
                QrSimulatorService.QrInitiationResult sim =
                        qrSimulatorService.initiateStandaloneQr(master.getId(), custName);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("paymentId", sim.paymentId());
                out.put("amount", sim.amount());
                out.put("status", "PENDING");
                out.put("token", sim.qrToken());
                out.put("expiresAt", sim.expiresAt());
                out.put("gatewayProvider", "QR_SIMULATOR");
                out.put("masterTransactionId", master.getId());
                out.put("masterRef", master.getMasterRef());
                yield ResponseEntity.status(HttpStatus.CREATED).body(out);
            }
            default -> throw new IllegalArgumentException("Unsupported gateway provider for standalone retry: " + provider);
        };
    }

    private Map<String, Object> gatewayResponseMap(SabbPeGatewayPaymentResponse r) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("paymentId", r.getPaymentId());
        map.put("merchantOrderRef", r.getMerchantOrderRef());
        map.put("paymentUrl", r.getPaymentUrl());
        map.put("amount", r.getAmount());
        map.put("status", r.getStatus());
        map.put("transactionId", r.getTransactionId());
        map.put("upiQrString", r.getUpiQrString());
        map.put("masterTransactionId", r.getMasterTransactionId());
        map.put("masterRef", r.getMasterRef());
        map.put("attemptNumber", r.getAttemptNumber());
        map.put("receiptToken", r.getReceiptToken());
        map.put("gatewayProvider", "SABBPE_GATEWAY");
        return map;
    }

    private String nonBlankOrDefault(String value, String fallback) {
        return (value != null && !value.isBlank()) ? value.trim() : fallback;
    }

    private String normalize10Digits(String raw) {
        String digits = raw.replaceAll("\\D", "");
        if (digits.length() > 10) return digits.substring(digits.length() - 10);
        if (digits.length() < 10) return "9876543210";
        return digits;
    }

    public record CreateMasterRequest(
            @NotNull @DecimalMin("0.01") BigDecimal billAmount,
            String currencyCode,
            String originalOrderRef,
            String idempotencyKey,
            String organizationId,
            Long branchId,
            String customerName,
            String customerEmail,
            String customerPhone
    ) {}

    public record RetryAttemptRequest(
            Long allocationId,
            String gatewayProvider,
            String customerName,
            String customerEmail,
            String customerPhone,
            String productInfo
    ) {}
}
