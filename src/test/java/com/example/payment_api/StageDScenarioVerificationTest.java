package com.example.payment_api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Stage D verification suite covering Phase 5 scenarios:
 * - Standalone & split payment flows across gateways
 * - Retries, QR regeneration & Easebuzz split ref uniqueness
 * - Duplicate callbacks, concurrent callback race, downgrade prevention
 * - Partial & full split completion, refunds, double-click idempotency
 * - MockMvc controller validation & cross-tenant access control
 */
@ExtendWith(MockitoExtension.class)
class StageDScenarioVerificationTest {

    @Mock private MasterTransactionRepository masterRepository;
    @Mock private PaymentAttemptRepository attemptRepository;
    @Mock private PaymentRefundRepository refundRepository;
    @Mock private LegacyReconciliationAuditRepository auditRepository;
    @Mock private PaymentRepository paymentRepository;
    @Mock private PaymentSplitRepository splitRepository;
    @Mock private PaymentSplitAllocationRepository allocationRepository;
    @Mock private SplitSessionRepository splitSessionRepository;
    @Mock private UserRepository userRepository;
    @Mock private OrganizationRepository organizationRepository;
    @Mock private BusinessMemberRepository businessMemberRepository;
    @Mock private BusinessCategoryRepository businessCategoryRepository;
    @Mock private CurrentUserService currentUserService;
    @Mock private SabbPeStatusService sabbPeStatusService;
    @Mock private EasebuzzService easebuzzService;
    @Mock private EasebuzzEmailService easebuzzEmailService;
    @Mock private ObjectProvider<JavaMailSender> mailSenderProvider;

    private TransactionLockCoordinator lockCoordinator;
    private MasterTransactionService masterService;
    private PaymentSplitService splitService;
    private PaymentReceiptTokenService tokenService;

    @BeforeEach
    void setUp() {
        lockCoordinator = new TransactionLockCoordinator(
                masterRepository, splitRepository, allocationRepository,
                splitSessionRepository, attemptRepository, paymentRepository);

        masterService = new MasterTransactionService(
                masterRepository, attemptRepository, refundRepository, auditRepository,
                paymentRepository, splitRepository, allocationRepository, splitSessionRepository,
                userRepository, organizationRepository, businessMemberRepository,
                currentUserService, lockCoordinator);

        tokenService = new PaymentReceiptTokenService();
        ReflectionTestUtils.setField(tokenService, "tokenSecret",
                "3b86727903fbecf7eb1ffc04702626285c14b4ebedc1828fd12023be8312155b");

        Executor directExecutor = Runnable::run;
        splitService = new PaymentSplitService(
                splitRepository, allocationRepository, paymentRepository, sabbPeStatusService,
                currentUserService, businessMemberRepository, businessCategoryRepository,
                easebuzzService, easebuzzEmailService, mailSenderProvider, directExecutor,
                masterService, tokenService);
        ReflectionTestUtils.setField(splitService, "easebuzzSuccessUrl", "http://localhost:8080/api/payments/easebuzz/response");
        ReflectionTestUtils.setField(splitService, "easebuzzFailureUrl", "http://localhost:8080/api/payments/easebuzz/response");
        ReflectionTestUtils.setField(splitService, "frontendUrl", "http://localhost:5173");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Easebuzz split retries generate distinct -ATT-N merchantOrderRefs without collision")
    void testEasebuzzSplitRetryGeneratesDistinctMerchantRefs() {
        when(currentUserService.getCurrentUserId()).thenReturn(1L);

        PaymentSplit split = new PaymentSplit();
        ReflectionTestUtils.setField(split, "id", 92L);
        split.setCreatedByUserId(1L);
        split.setSplitScope("PERSONAL");
        split.setStatus("CREATED");
        split.setTotalAmount(new BigDecimal("100.00"));
        split.setCurrencyCode("INR");

        PaymentSplitAllocation alloc = new PaymentSplitAllocation();
        ReflectionTestUtils.setField(alloc, "id", 189L);
        alloc.setSplitId(92L);
        alloc.setParticipantName("Alice");
        alloc.setAllocationAmount(new BigDecimal("50.00"));
        alloc.setPaidAmount(BigDecimal.ZERO);
        alloc.setStatus("FAILED");

        MasterTransaction master = new MasterTransaction();
        ReflectionTestUtils.setField(master, "id", 900L);
        master.setMasterRef("MTX-SPL-92");
        master.setTransactionMode(MasterTransaction.MODE_SPLIT);
        master.setSplitId(92L);
        master.setCreatedByUserId(1L);
        master.setOwnershipStatus(MasterTransaction.OWNERSHIP_ASSIGNED);
        master.setBillAmount(new BigDecimal("100.00"));
        master.setStatus("CREATED");

        PaymentAttempt prevFailed = new PaymentAttempt();
        ReflectionTestUtils.setField(prevFailed, "id", 1L);
        prevFailed.setMasterTransactionId(900L);
        prevFailed.setAllocationId(189L);
        prevFailed.setAttemptNumber(1);
        prevFailed.setStatus("FAILED");

        when(splitRepository.findById(92L)).thenReturn(Optional.of(split));
        when(allocationRepository.findByIdAndSplitIdForUpdate(189L, 92L)).thenReturn(Optional.of(alloc));
        when(masterRepository.findBySplitIdForUpdate(92L)).thenReturn(Optional.of(master));
        when(masterRepository.findById(900L)).thenReturn(Optional.of(master));
        when(masterRepository.findByIdForUpdate(900L)).thenReturn(Optional.of(master));
        when(splitRepository.findByIdForUpdate(92L)).thenReturn(Optional.of(split));
        when(attemptRepository.findByMasterTransactionIdAndAllocationIdAndStatusIn(eq(900L), eq(189L), anyCollection()))
                .thenReturn(List.of());
        when(attemptRepository.findTopByMasterTransactionIdAndAllocationIdOrderByAttemptNumberDesc(900L, 189L))
                .thenReturn(Optional.of(prevFailed));
        when(attemptRepository.findMaxAttemptNumber(900L)).thenReturn(1);
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> {
            Payment p = inv.getArgument(0);
            if (p.getId() == null) ReflectionTestUtils.setField(p, "id", 601L);
            return p;
        });
        when(attemptRepository.save(any(PaymentAttempt.class))).thenAnswer(inv -> {
            PaymentAttempt a = inv.getArgument(0);
            if (a.getId() == null) ReflectionTestUtils.setField(a, "id", 2L);
            return a;
        });
        when(paymentRepository.findByIdForUpdate(601L)).thenAnswer(inv -> {
            Payment p = new Payment("Alice", 50.0, "PENDING");
            ReflectionTestUtils.setField(p, "id", 601L);
            p.setMerchantOrderRef("SPLIT-92-ALLOC-189-ATT-2");
            return Optional.of(p);
        });
        when(attemptRepository.findByPaymentIdForUpdate(601L)).thenReturn(Optional.of(prevFailed));
        when(attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(900L)).thenReturn(List.of(prevFailed));
        when(allocationRepository.findBySplitId(92L)).thenReturn(List.of(alloc));
        when(easebuzzService.initiatePayment(anyString(), any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn("https://testpay.easebuzz.in/pay/TESTKEY");

        Map<String, Object> result = splitService.initiateEasebuzzAllocationPayment(
                92L, 189L, "alice@example.com", "9876543210");

        assertEquals(601L, result.get("paymentId"));
        assertEquals("SPLIT-92-ALLOC-189-ATT-2", result.get("merchantOrderRef"));
        assertEquals(2, result.get("attemptNumber"));
        assertEquals("MTX-SPL-92", result.get("masterRef"));
    }

    @Test
    @DisplayName("SabbPe PBL duplicate callback & failed-after-success callback preserve PAID and single accounting")
    void testPblDuplicateAndDowngradeProtection() {
        SabbPeCallbackController controller = new SabbPeCallbackController(
                paymentRepository, sabbPeStatusService, allocationRepository,
                splitService, lockCoordinator, masterService);

        Payment payment = new Payment("Customer", 1000.0, "PENDING");
        ReflectionTestUtils.setField(payment, "id", 500L);
        payment.setMerchantOrderRef("SABBPE-500");
        payment.setPblOrderRef("PBL-500");

        MasterTransaction master = new MasterTransaction();
        ReflectionTestUtils.setField(master, "id", 50L);
        master.setMasterRef("MTX-50");
        master.setTransactionMode(MasterTransaction.MODE_STANDALONE);
        master.setBillAmount(new BigDecimal("1000.00"));
        master.setStatus("PENDING");

        PaymentAttempt attempt = new PaymentAttempt();
        ReflectionTestUtils.setField(attempt, "id", 5000L);
        attempt.setMasterTransactionId(50L);
        attempt.setPaymentId(500L);
        attempt.setAttemptNumber(1);
        attempt.setAttemptAmount(new BigDecimal("1000.00"));
        attempt.setRefundedAmount(BigDecimal.ZERO);
        attempt.setStatus("PENDING");

        when(paymentRepository.findByMerchantOrderRef("SABBPE-500")).thenReturn(Optional.of(payment));
        when(masterRepository.findByIdForUpdate(50L)).thenReturn(Optional.of(master));
        when(attemptRepository.findByPaymentId(500L)).thenReturn(Optional.of(attempt));
        when(attemptRepository.findByPaymentIdForUpdate(500L)).thenReturn(Optional.of(attempt));
        when(paymentRepository.findByIdForUpdate(500L)).thenReturn(Optional.of(payment));
        when(attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(50L)).thenReturn(List.of(attempt));
        when(allocationRepository.findByPaymentId(500L)).thenReturn(Optional.empty());

        SabbPeCallbackRequest cb = new SabbPeCallbackRequest(
                "SABBPE", "PAY_BY_LINK", "PBL-500", "SABBPE-500", "EXT-500",
                "SUCCESS", new BigDecimal("1000.00"), "INR", null, "PBL", null);

        when(sabbPeStatusService.getVerifiedPaymentStatus(payment))
                .thenReturn(new SabbPeStatusService.SabbPePaymentStatusResponse(
                        "SABBPE", "PAY_BY_LINK", "PBL-500", "SABBPE-500", "EXT-500",
                        "SUCCESS", "PAID", new BigDecimal("1000.00"), "INR", "PBL", null, null));

        // First SUCCESS
        ResponseEntity<String> r1 = controller.receiveCallback(cb);
        assertEquals(HttpStatus.OK, r1.getStatusCode());
        assertEquals("SUCCESS", payment.getStatus());
        assertEquals(new BigDecimal("1000.00"), master.getNetPaidAmount());
        assertEquals("PAID", master.getStatus());

        // Duplicate SUCCESS callback
        ResponseEntity<String> r2 = controller.receiveCallback(cb);
        assertEquals(HttpStatus.OK, r2.getStatusCode());
        assertEquals(new BigDecimal("1000.00"), master.getNetPaidAmount());

        // Subsequent FAILED callback after SUCCESS must return 409 and never downgrade
        when(sabbPeStatusService.getVerifiedPaymentStatus(payment))
                .thenReturn(new SabbPeStatusService.SabbPePaymentStatusResponse(
                        "SABBPE", "PAY_BY_LINK", "PBL-500", "SABBPE-500", null,
                        "FAILED", "EXPIRED", new BigDecimal("1000.00"), "INR", "PBL", null, null));

        ResponseEntity<String> r3 = controller.receiveCallback(cb);
        assertEquals(HttpStatus.CONFLICT, r3.getStatusCode());
        assertEquals("SUCCESS", payment.getStatus());
        assertEquals("PAID", master.getStatus());
    }

    @Test
    @DisplayName("Concurrent callback threads under simulated row lock serialize safely with zero double-counting")
    void testConcurrentCallbacksWithRowLockSimulation() throws Exception {
        ReentrantLock rowLock = new ReentrantLock();

        MasterTransaction master = new MasterTransaction();
        ReflectionTestUtils.setField(master, "id", 700L);
        master.setMasterRef("MTX-CONC-700");
        master.setTransactionMode(MasterTransaction.MODE_STANDALONE);
        master.setBillAmount(new BigDecimal("500.00"));
        master.setStatus("PENDING");

        Payment payment = new Payment("Concurrent User", 500.0, "PENDING");
        ReflectionTestUtils.setField(payment, "id", 7000L);
        payment.setMerchantOrderRef("SABBPE-CONC-700");
        payment.setPblOrderRef("PBL-CONC-700");

        PaymentAttempt attempt = new PaymentAttempt();
        ReflectionTestUtils.setField(attempt, "id", 7001L);
        attempt.setMasterTransactionId(700L);
        attempt.setPaymentId(7000L);
        attempt.setAttemptNumber(1);
        attempt.setAttemptAmount(new BigDecimal("500.00"));
        attempt.setRefundedAmount(BigDecimal.ZERO);
        attempt.setStatus("PENDING");

        TransactionLockCoordinator serializedCoordinator = new TransactionLockCoordinator(
                masterRepository, splitRepository, allocationRepository,
                splitSessionRepository, attemptRepository, paymentRepository) {
            @Override
            public LockedBundle acquireLocksForPayment(Long paymentId, Long splitSessionId) {
                rowLock.lock();
                return new LockedBundle(master, null, null, null, attempt, payment);
            }
        };

        MasterTransactionService concurrentMasterService = new MasterTransactionService(
                masterRepository, attemptRepository, refundRepository, auditRepository,
                paymentRepository, splitRepository, allocationRepository, splitSessionRepository,
                userRepository, organizationRepository, businessMemberRepository,
                currentUserService, serializedCoordinator);

        when(attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(700L)).thenReturn(List.of(attempt));

        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger completedCount = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                startGate.await();
                try {
                    concurrentMasterService.syncAttemptAndMasterForPayment(
                            7000L, "SUCCESS", "EXT-CONC-700", "GW-CONC-700", "UPI", null);
                    completedCount.incrementAndGet();
                } finally {
                    if (rowLock.isHeldByCurrentThread()) {
                        rowLock.unlock();
                    }
                }
                return null;
            }));
        }

        startGate.countDown();
        for (Future<?> f : futures) {
            f.get(5, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertEquals(threads, completedCount.get());
        assertEquals("SUCCESS", attempt.getStatus());
        assertEquals("PAID", master.getStatus());
        assertEquals(new BigDecimal("500.00"), master.getPaidAmount());
        assertEquals(new BigDecimal("500.00"), master.getNetPaidAmount());
        assertEquals(new BigDecimal("0.00"), master.getOverpaidAmount());
    }

    @Test
    @DisplayName("MockMvc tests MasterTransactionController endpoints and cross-user isolation")
    void testMasterTransactionControllerMockMvc() throws Exception {
        MasterTransactionController controller = new MasterTransactionController(
                masterService, mock(PaymentService.class), mock(SabbPePaymentService.class),
                mock(SabbPeGatewayPaymentService.class), splitService, mock(QrSimulatorService.class));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("user1", null, List.of()));
        when(currentUserService.getCurrentUserId()).thenReturn(1L);

        MasterTransaction otherUserMaster = new MasterTransaction();
        ReflectionTestUtils.setField(otherUserMaster, "id", 99L);
        otherUserMaster.setMasterRef("MTX-OTHER-99");
        otherUserMaster.setCreatedByUserId(999L);
        otherUserMaster.setOwnershipStatus(MasterTransaction.OWNERSHIP_ASSIGNED);
        otherUserMaster.setBillAmount(new BigDecimal("100.00"));
        when(masterRepository.findByMasterRef("MTX-OTHER-99")).thenReturn(Optional.of(otherUserMaster));

        // Cross-user access must return HTTP 403
        mvc.perform(get("/api/master-transactions/MTX-OTHER-99"))
                .andExpect(status().isForbidden());

        // Owned master detail must return HTTP 200 with attempts
        MasterTransaction ownMaster = new MasterTransaction();
        ReflectionTestUtils.setField(ownMaster, "id", 10L);
        ownMaster.setMasterRef("MTX-OWN-10");
        ownMaster.setOriginalOrderRef("BILL-10");
        ownMaster.setTransactionMode(MasterTransaction.MODE_STANDALONE);
        ownMaster.setCreatedByUserId(1L);
        ownMaster.setOwnershipStatus(MasterTransaction.OWNERSHIP_ASSIGNED);
        ownMaster.setBillAmount(new BigDecimal("1000.00"));
        ownMaster.setPaidAmount(new BigDecimal("1000.00"));
        ownMaster.setNetPaidAmount(new BigDecimal("1000.00"));
        ownMaster.setRemainingAmount(BigDecimal.ZERO.setScale(2));
        ownMaster.setStatus("PAID");

        when(masterRepository.findByMasterRef("MTX-OWN-10")).thenReturn(Optional.of(ownMaster));
        when(attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(10L)).thenReturn(List.of());

        mvc.perform(get("/api/master-transactions/MTX-OWN-10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.masterRef").value("MTX-OWN-10"))
                .andExpect(jsonPath("$.status").value("PAID"))
                .andExpect(jsonPath("$.billAmount").value(1000.0));

        // Validation check on POST /api/master-transactions with invalid billAmount
        mvc.perform(post("/api/master-transactions")
                        .contentType("application/json")
                        .content("{\"billAmount\": 0}"))
                .andExpect(status().isBadRequest());
    }
}
