package com.example.payment_api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UnifiedMasterTransactionLedgerTest {

    @Mock private MasterTransactionRepository masterRepository;
    @Mock private PaymentAttemptRepository attemptRepository;
    @Mock private PaymentRefundRepository refundRepository;
    @Mock private LegacyReconciliationAuditRepository reconciliationAuditRepository;
    @Mock private PaymentRepository paymentRepository;
    @Mock private PaymentSplitRepository splitRepository;
    @Mock private PaymentSplitAllocationRepository allocationRepository;
    @Mock private SplitSessionRepository splitSessionRepository;
    @Mock private UserRepository userRepository;
    @Mock private OrganizationRepository organizationRepository;
    @Mock private BusinessMemberRepository businessMemberRepository;
    @Mock private CurrentUserService currentUserService;
    @Mock private TransactionLockCoordinator lockCoordinator;

    private MasterTransactionService masterService;

    @BeforeEach
    void setUp() {
        masterService = new MasterTransactionService(
                masterRepository,
                attemptRepository,
                refundRepository,
                reconciliationAuditRepository,
                paymentRepository,
                splitRepository,
                allocationRepository,
                splitSessionRepository,
                userRepository,
                organizationRepository,
                businessMemberRepository,
                currentUserService,
                lockCoordinator
        );
        ReflectionTestUtils.setField(masterService, "configuredAdminUsernames", "hemanth_admin");
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Idempotency returns same master transaction for same user scope and rejects conflicting bill amounts")
    void testStandaloneMasterIdempotency() {
        when(currentUserService.getCurrentUserId()).thenReturn(1L);

        MasterTransaction existing = new MasterTransaction();
        ReflectionTestUtils.setField(existing, "id", 100L);
        existing.setMasterRef("MTX-20261201-AAA111");
        existing.setOwnerScopeKey("USER:1");
        existing.setOriginalOrderRef("ORD-100");
        existing.setIdempotencyKey("idem-1");
        existing.setBillAmount(new BigDecimal("1000.00"));
        existing.setStatus("CREATED");

        when(masterRepository.findByOwnerScopeKeyAndIdempotencyKey("USER:1", "idem-1"))
                .thenReturn(Optional.of(existing));

        MasterTransactionService.MasterCreateResult result = masterService.createOrGetStandaloneMaster(
                new BigDecimal("1000.00"), "INR", "ORD-100", "idem-1",
                null, null, "Customer A", "a@example.com", "9876543210");

        assertFalse(result.created());
        assertEquals(100L, result.master().getId());
        verify(masterRepository, never()).saveAndFlush(any());

        assertThrows(IllegalArgumentException.class, () ->
                masterService.createOrGetStandaloneMaster(
                        new BigDecimal("500.00"), "INR", "ORD-100", "idem-1",
                        null, null, "Customer A", "a@example.com", "9876543210"));
    }

    @Test
    @DisplayName("Split accounting requires netPaid == billAmount and sum(allocations) == billAmount before PAID; surfaces OVERPAID without LEAST()")
    void testSplitAccountingAndOverpayment() {
        MasterTransaction master = new MasterTransaction();
        ReflectionTestUtils.setField(master, "id", 200L);
        master.setMasterRef("MTX-SPL-50");
        master.setTransactionMode(MasterTransaction.MODE_SPLIT);
        master.setSplitId(50L);
        master.setBillAmount(new BigDecimal("1000.00"));

        PaymentSplit split = new PaymentSplit();
        ReflectionTestUtils.setField(split, "id", 50L);
        split.setTotalAmount(new BigDecimal("1000.00"));

        // Case 1: Single allocation of 400 SUCCESS, but bill is 1000 -> MUST stay PARTIALLY_PAID, NOT PAID
        PaymentSplitAllocation allocA = new PaymentSplitAllocation();
        ReflectionTestUtils.setField(allocA, "id", 1L);
        allocA.setSplitId(50L);
        allocA.setAllocationAmount(new BigDecimal("400.00"));
        allocA.setPaidAmount(new BigDecimal("400.00"));
        allocA.setStatus("SUCCESS");

        PaymentAttempt att1 = new PaymentAttempt();
        ReflectionTestUtils.setField(att1, "id", 10L);
        att1.setMasterTransactionId(200L);
        att1.setAllocationId(1L);
        att1.setAttemptAmount(new BigDecimal("400.00"));
        att1.setRefundedAmount(BigDecimal.ZERO);
        att1.setStatus("SUCCESS");

        when(attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(200L)).thenReturn(List.of(att1));
        when(allocationRepository.findBySplitId(50L)).thenReturn(List.of(allocA));

        masterService.recalculateMasterInternal(master, split);
        assertEquals("PARTIALLY_PAID", master.getStatus());
        assertEquals("CREATED", split.getStatus());
        assertEquals(new BigDecimal("600.00"), master.getRemainingAmount());

        // Case 2: Late SUCCESS on previously superseded 1000 attempt causes netPaid = 1400 > 1000 -> OVERPAID (400 excess)
        PaymentAttempt att2 = new PaymentAttempt();
        ReflectionTestUtils.setField(att2, "id", 11L);
        att2.setMasterTransactionId(200L);
        att2.setAllocationId(1L);
        att2.setAttemptAmount(new BigDecimal("1000.00"));
        att2.setRefundedAmount(BigDecimal.ZERO);
        att2.setStatus("SUCCESS");

        when(attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(200L)).thenReturn(List.of(att1, att2));
        masterService.recalculateMasterInternal(master, split);
        assertEquals("OVERPAID", master.getStatus());
        assertEquals(new BigDecimal("1400.00"), master.getNetPaidAmount());
        assertEquals(new BigDecimal("400.00"), master.getOverpaidAmount());
        assertEquals(new BigDecimal("0.00"), master.getRemainingAmount());
    }

    @Test
    @DisplayName("Refunds are idempotent per providerRefundRef and refunded attempts are excluded from netPaidAmount")
    void testIdempotentVerifiedRefund() {
        MasterTransaction master = new MasterTransaction();
        ReflectionTestUtils.setField(master, "id", 300L);
        master.setMasterRef("MTX-300");
        master.setTransactionMode(MasterTransaction.MODE_STANDALONE);
        master.setBillAmount(new BigDecimal("1000.00"));

        Payment payment = new Payment("Customer", 1000.00, "SUCCESS");
        ReflectionTestUtils.setField(payment, "id", 701L);

        PaymentAttempt attempt = new PaymentAttempt();
        ReflectionTestUtils.setField(attempt, "id", 801L);
        attempt.setMasterTransactionId(300L);
        attempt.setPaymentId(701L);
        attempt.setAttemptAmount(new BigDecimal("1000.00"));
        attempt.setRefundedAmount(BigDecimal.ZERO);
        attempt.setStatus("SUCCESS");

        when(lockCoordinator.acquireLocksForPayment(701L, null)).thenReturn(
                new TransactionLockCoordinator.LockedBundle(master, null, null, null, attempt, payment));
        when(refundRepository.findByPaymentAttemptIdAndProviderRefundRef(801L, "REF-1"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new PaymentRefund()));
        when(attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(300L)).thenReturn(List.of(attempt));

        // Partial refund 300.00
        masterService.applyVerifiedRefund(701L, "REF-1", new BigDecimal("300.00"), "SABBPE_VERIFIED");
        assertEquals("PARTIALLY_REFUNDED", attempt.getStatus());
        assertEquals(new BigDecimal("300.00"), attempt.getRefundedAmount());
        assertEquals(new BigDecimal("700.00"), master.getNetPaidAmount());
        assertEquals(new BigDecimal("300.00"), master.getRemainingAmount());
        assertEquals("PARTIALLY_REFUNDED", master.getStatus());

        // Duplicate REF-1 callback must be an idempotent no-op
        masterService.applyVerifiedRefund(701L, "REF-1", new BigDecimal("300.00"), "SABBPE_VERIFIED");
        assertEquals(new BigDecimal("300.00"), attempt.getRefundedAmount());
        verify(refundRepository, times(1)).save(any(PaymentRefund.class));
    }

    @Test
    @DisplayName("LEGACY_UNASSIGNED blocks normal users and requires configured admin with org verification & audit")
    void testLegacyReconciliationAuthorizationAndAudit() {
        User normalUser = new User("merchant1", "hashed");
        ReflectionTestUtils.setField(normalUser, "id", 2L);
        when(currentUserService.getCurrentUser()).thenReturn(normalUser);

        MasterTransaction legacy = new MasterTransaction();
        ReflectionTestUtils.setField(legacy, "id", 900L);
        legacy.setOwnershipStatus(MasterTransaction.OWNERSHIP_LEGACY_UNASSIGNED);

        assertThrows(SecurityException.class, () -> masterService.authorizeMasterAccess(legacy));
        assertThrows(SecurityException.class, () -> masterService.listLegacyUnassigned(0, 20));

        // Admin user can reconcile after verifying target user & organization membership
        User adminUser = new User("hemanth_admin", "hashed");
        ReflectionTestUtils.setField(adminUser, "id", 1L);
        when(currentUserService.getCurrentUser()).thenReturn(adminUser);

        User targetUser = new User("merchant_owner", "hashed");
        ReflectionTestUtils.setField(targetUser, "id", 5L);
        Organization org = new Organization();
        org.setOrganizationId("ORG-1");
        BusinessMember member = new BusinessMember();
        member.setOrganizationId("ORG-1");
        member.setUserId(5L);
        member.setMembershipStatus("ACTIVE");
        member.setMemberRole("OWNER");

        when(userRepository.findById(5L)).thenReturn(Optional.of(targetUser));
        when(organizationRepository.findById("ORG-1")).thenReturn(Optional.of(org));
        when(businessMemberRepository.findByOrganizationIdAndUserId("ORG-1", 5L)).thenReturn(Optional.of(member));
        when(masterRepository.findByIdForUpdate(900L)).thenReturn(Optional.of(legacy));
        when(attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(900L)).thenReturn(List.of());

        legacy.setBillAmount(new BigDecimal("250.00"));
        legacy.setStatus("PAID");
        MasterTransactionService.MasterDetailDto detail =
                masterService.assignLegacyOwner(900L, 5L, "ORG-1", "Verified settlement sheet");

        assertEquals(MasterTransaction.OWNERSHIP_RECONCILED, detail.ownershipStatus());
        assertEquals("ORG-1", detail.organizationId());
        verify(reconciliationAuditRepository, times(1)).save(any(LegacyReconciliationAudit.class));
    }

    @Test
    @DisplayName("GET /api/payments/{id} enforces auth or receiptToken and omits receiptToken for token-based public reads")
    void testPaymentControllerSecurityAndReceiptToken() {
        PaymentService paymentService = mock(PaymentService.class);
        PaymentReceiptTokenService tokenService = new PaymentReceiptTokenService();
        ReflectionTestUtils.setField(tokenService, "tokenSecret",
                "3b86727903fbecf7eb1ffc04702626285c14b4ebedc1828fd12023be8312155b");

        PaymentController controller = new PaymentController(
                paymentService, tokenService, masterService, attemptRepository, masterRepository);

        Payment p = new Payment("Customer", 100.0, "SUCCESS");
        ReflectionTestUtils.setField(p, "id", 55L);
        p.setMerchantOrderRef("ORD-55");
        p.setPblOrderRef("PBL-55");
        when(paymentService.getPaymentById(55L)).thenReturn(p);

        // 1. Unauthenticated without token -> blocked
        assertThrows(SecurityException.class, () -> controller.getPaymentById(55L, null, null, null));

        // 2. Unauthenticated with valid token -> allowed, receiptToken not re-minted
        String validToken = tokenService.generateReceiptToken(p);
        PaymentResponse publicResp = controller.getPaymentById(55L, validToken, null, null);
        assertEquals(55L, publicResp.getId());
        assertNull(publicResp.getReceiptToken());

        // 3. Authenticated owner -> allowed with receiptToken
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("owner", null, List.of()));
        PaymentAttempt att = new PaymentAttempt();
        att.setMasterTransactionId(10L);
        att.setAttemptNumber(1);
        MasterTransaction ownedMaster = new MasterTransaction();
        ReflectionTestUtils.setField(ownedMaster, "id", 10L);
        ownedMaster.setMasterRef("MTX-10");
        ownedMaster.setCreatedByUserId(1L);
        ownedMaster.setOwnershipStatus(MasterTransaction.OWNERSHIP_ASSIGNED);

        when(attemptRepository.findByPaymentId(55L)).thenReturn(Optional.of(att));
        when(masterRepository.findById(10L)).thenReturn(Optional.of(ownedMaster));
        when(currentUserService.getCurrentUserId()).thenReturn(1L);

        PaymentResponse authResp = controller.getPaymentById(55L, null, null, null);
        assertNotNull(authResp.getReceiptToken());
        assertEquals("MTX-10", authResp.getMasterRef());
    }

    @Test
    @DisplayName("Gateway callback refuses unverified SUCCESS when server-to-server status verification is unavailable")
    void testGatewayCallbackRefusesUnverifiedSuccess() {
        SabbPeGatewayPaymentService gwService = mock(SabbPeGatewayPaymentService.class);
        PaymentSplitService splitService = mock(PaymentSplitService.class);
        SabbPeStatusService statusService = mock(SabbPeStatusService.class);

        SabbPeGatewayPaymentController controller = new SabbPeGatewayPaymentController(
                gwService, paymentRepository, splitService, allocationRepository,
                statusService, lockCoordinator, masterService);

        Payment p = new Payment("Customer", 100.0, "PENDING");
        ReflectionTestUtils.setField(p, "id", 88L);
        p.setMerchantOrderRef("SABBPE-TEST-88");
        p.setPblOrderRef("PBL-88");

        when(paymentRepository.findByMerchantOrderRef("SABBPE-TEST-88")).thenReturn(Optional.of(p));
        when(lockCoordinator.acquireLocksForPayment(88L, null)).thenReturn(
                new TransactionLockCoordinator.LockedBundle(null, null, null, null, null, p));
        when(statusService.getVerifiedPaymentStatus(p)).thenThrow(new SabbPeIntegrationException("Upstream unreachable"));

        SabbPeGatewayCallbackRequest req = new SabbPeGatewayCallbackRequest();
        req.setMerchantOrderRef("SABBPE-TEST-88");
        req.setStatus("SUCCESS");
        req.setAmount(100.0);

        ResponseEntity<Map<String, String>> res = controller.handleGatewayCallback(req);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, res.getStatusCode());
        assertEquals("PENDING", p.getStatus());
        verify(splitService, never()).recordSuccessfulPayment(any(), any(), any());
    }

    @Test
    @DisplayName("Split attempt numbering is globally sequential per master and parentAttemptId is scoped per allocation")
    void testSplitRetryLineageScopedPerAllocation() {
        MasterTransaction master = new MasterTransaction();
        ReflectionTestUtils.setField(master, "id", 400L);
        master.setMasterRef("MTX-SPL-400");
        master.setTransactionMode(MasterTransaction.MODE_SPLIT);
        master.setSplitId(40L);
        master.setCreatedByUserId(1L);
        master.setOwnershipStatus(MasterTransaction.OWNERSHIP_ASSIGNED);
        master.setBillAmount(new BigDecimal("1000.00"));
        master.setStatus("PENDING");

        PaymentSplit split = new PaymentSplit();
        ReflectionTestUtils.setField(split, "id", 40L);

        PaymentSplitAllocation allocB = new PaymentSplitAllocation();
        ReflectionTestUtils.setField(allocB, "id", 202L);
        allocB.setSplitId(40L);
        allocB.setStatus("PENDING");

        PaymentAttempt allocAPrior = new PaymentAttempt();
        ReflectionTestUtils.setField(allocAPrior, "id", 1001L);
        allocAPrior.setMasterTransactionId(400L);
        allocAPrior.setAllocationId(201L);
        allocAPrior.setAttemptNumber(1);
        allocAPrior.setStatus("FAILED");

        when(currentUserService.getCurrentUserId()).thenReturn(1L);
        when(masterRepository.findById(400L)).thenReturn(Optional.of(master));
        when(lockCoordinator.acquireLocks(400L, 40L, 202L, null, null))
                .thenReturn(new TransactionLockCoordinator.LockedBundle(master, split, allocB, null, null, null));
        when(attemptRepository.findByMasterTransactionIdAndAllocationIdAndStatusIn(eq(400L), eq(202L), anyCollection()))
                .thenReturn(List.of());
        when(attemptRepository.findTopByMasterTransactionIdAndAllocationIdOrderByAttemptNumberDesc(400L, 202L))
                .thenReturn(Optional.empty());
        when(attemptRepository.findMaxAttemptNumber(400L)).thenReturn(1);
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> {
            Payment pay = inv.getArgument(0);
            ReflectionTestUtils.setField(pay, "id", 902L);
            return pay;
        });
        when(attemptRepository.save(any(PaymentAttempt.class))).thenAnswer(inv -> inv.getArgument(0));
        when(attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(400L)).thenReturn(List.of(allocAPrior));
        when(allocationRepository.findBySplitId(40L)).thenReturn(List.of(allocB));

        // Participant B's first attempt gets global attemptNumber=2 and parentAttemptId=null (NOT allocA's attempt)
        MasterTransactionService.AttemptReservation resB = masterService.reserveAttempt(
                400L, 202L, "EASEBUZZ", "EASEBUZZ", new BigDecimal("500.00"),
                "Participant B", "ORD-B1", "TXN-B1", false, false, null);
        assertEquals(2, resB.attempt().getAttemptNumber());
        assertNull(resB.attempt().getParentAttemptId());

        // Retrying Participant A (allocation 201) gets attemptNumber=3 and parentAttemptId=1001L
        PaymentSplitAllocation allocA = new PaymentSplitAllocation();
        ReflectionTestUtils.setField(allocA, "id", 201L);
        allocA.setSplitId(40L);
        allocA.setStatus("FAILED");
        when(lockCoordinator.acquireLocks(400L, 40L, 201L, null, null))
                .thenReturn(new TransactionLockCoordinator.LockedBundle(master, split, allocA, null, null, null));
        when(attemptRepository.findByMasterTransactionIdAndAllocationIdAndStatusIn(eq(400L), eq(201L), anyCollection()))
                .thenReturn(List.of());
        when(attemptRepository.findTopByMasterTransactionIdAndAllocationIdOrderByAttemptNumberDesc(400L, 201L))
                .thenReturn(Optional.of(allocAPrior));
        when(attemptRepository.findMaxAttemptNumber(400L)).thenReturn(2);

        MasterTransactionService.AttemptReservation retryA = masterService.reserveAttempt(
                400L, 201L, "SABBPE_PBL", "PBL", new BigDecimal("500.00"),
                "Participant A", "ORD-A2", null, false, true, null);
        assertEquals(3, retryA.attempt().getAttemptNumber());
        assertEquals(1001L, retryA.attempt().getParentAttemptId());
    }

    @Test
    @DisplayName("Easebuzz callback 303 redirect appends signed receipt token so ReceiptPage works without unauthenticated enumeration")
    void testEasebuzzCallbackRedirectIncludesReceiptToken() {
        PaymentService paymentService = mock(PaymentService.class);
        PaymentReceiptTokenService tokenService = new PaymentReceiptTokenService();
        ReflectionTestUtils.setField(tokenService, "tokenSecret",
                "3b86727903fbecf7eb1ffc04702626285c14b4ebedc1828fd12023be8312155b");

        PaymentController controller = new PaymentController(
                paymentService, tokenService, masterService, attemptRepository, masterRepository);
        ReflectionTestUtils.setField(controller, "frontendUrl", "http://192.168.1.10:5173");

        Payment p = new Payment("Customer", 100.0, "SUCCESS");
        ReflectionTestUtils.setField(p, "id", 77L);
        p.setTransactionId("TXN-77");
        when(paymentService.processEasebuzzCallback(any())).thenReturn(p);

        ResponseEntity<Void> res = controller.easebuzzCallback(Map.of(
                "status", "success",
                "txnid", "TXN-77",
                "amount", "100.00",
                "hash", "abc",
                "key", "k"));

        assertEquals(HttpStatus.SEE_OTHER, res.getStatusCode());
        assertNotNull(res.getHeaders().getLocation());
        String loc = res.getHeaders().getLocation().toString();
        assertTrue(loc.startsWith("http://192.168.1.10:5173/payment-result/77?token="));
    }

    @Test
    @DisplayName("Retrying an already-PAID master transaction throws IllegalStateException (HTTP 409 Conflict)")
    void testRetryAlreadyPaidMasterThrowsIllegalState() {
        MasterTransaction paidMaster = new MasterTransaction();
        ReflectionTestUtils.setField(paidMaster, "id", 501L);
        paidMaster.setMasterRef("MTX-501");
        paidMaster.setStatus("PAID");
        paidMaster.setCreatedByUserId(1L);
        paidMaster.setOwnershipStatus(MasterTransaction.OWNERSHIP_ASSIGNED);

        when(masterRepository.findById(501L)).thenReturn(Optional.of(paidMaster));
        when(currentUserService.getCurrentUserId()).thenReturn(1L);

        MasterTransactionController controller = new MasterTransactionController(
                masterService, mock(PaymentService.class), mock(SabbPePaymentService.class),
                mock(SabbPeGatewayPaymentService.class), mock(PaymentSplitService.class),
                mock(QrSimulatorService.class));

        MasterTransactionController.RetryAttemptRequest req =
                new MasterTransactionController.RetryAttemptRequest(
                        null, "EASEBUZZ", null, null, null, null);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> controller.retryOrSwitchGateway("501", req));
        assertTrue(ex.getMessage().contains("already settled"));
    }

    @Test
    @DisplayName("Refunding a FAILED attempt throws IllegalStateException (invalid state transition)")
    void testApplyVerifiedRefundOnFailedAttemptThrowsIllegalState() {
        Payment p = new Payment("Customer", 100.0, "FAILED");
        ReflectionTestUtils.setField(p, "id", 601L);

        PaymentAttempt failedAttempt = new PaymentAttempt();
        ReflectionTestUtils.setField(failedAttempt, "id", 701L);
        failedAttempt.setMasterTransactionId(801L);
        failedAttempt.setPaymentId(601L);
        failedAttempt.setStatus("FAILED");
        failedAttempt.setAttemptAmount(new BigDecimal("100.00"));

        MasterTransaction master = new MasterTransaction();
        ReflectionTestUtils.setField(master, "id", 801L);
        master.setMasterRef("MTX-801");
        master.setBillAmount(new BigDecimal("100.00"));

        when(lockCoordinator.acquireLocksForPayment(601L, null)).thenReturn(
                new TransactionLockCoordinator.LockedBundle(master, null, null, null, failedAttempt, p));

        assertThrows(IllegalStateException.class, () -> masterService.applyVerifiedRefund(
                601L, "REF-601", new BigDecimal("50.00"), "TEST"));
    }

    @Test
    @DisplayName("Deleting a ledger-linked payment throws IllegalStateException (HTTP 409 Conflict)")
    void testDeleteLedgerLinkedPaymentThrowsIllegalState() {
        Payment pendingPayment = new Payment("Customer", 100.0, "PENDING");
        ReflectionTestUtils.setField(pendingPayment, "id", 901L);

        PaymentAttempt att = new PaymentAttempt();
        att.setMasterTransactionId(950L);
        att.setPaymentId(901L);
        MasterTransaction master = new MasterTransaction();
        ReflectionTestUtils.setField(master, "id", 950L);
        master.setCreatedByUserId(1L);
        master.setOwnershipStatus(MasterTransaction.OWNERSHIP_ASSIGNED);

        when(paymentRepository.findByIdForUpdate(901L)).thenReturn(Optional.of(pendingPayment));
        when(attemptRepository.findByPaymentId(901L)).thenReturn(Optional.of(att));
        when(masterRepository.findById(950L)).thenReturn(Optional.of(master));
        when(currentUserService.getCurrentUserId()).thenReturn(1L);

        PaymentService paymentService = new PaymentService(
                paymentRepository, mock(EasebuzzService.class), allocationRepository,
                mock(PaymentSplitService.class), masterService, attemptRepository,
                lockCoordinator, mock(PaymentReceiptTokenService.class));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> paymentService.deletePayment(901L));
        assertTrue(ex.getMessage().contains("Ledger-linked payment attempts cannot be deleted"));
        verify(paymentRepository, never()).delete(any());
    }
}
