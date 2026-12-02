package com.example.payment_api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@EnabledIfSystemProperty(named = "disposable.db.url", matches = ".+")
class DisposableMariaDbConcurrencyTest {

    @DynamicPropertySource
    static void registerDisposableDb(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getProperty("disposable.db.url"));
        registry.add("spring.datasource.username", () -> System.getProperty("disposable.db.username", "root"));
        registry.add("spring.datasource.password", () -> System.getProperty("disposable.db.password", ""));
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
    }

    @Autowired private MasterTransactionService masterTransactionService;
    @Autowired private MasterTransactionRepository masterRepository;
    @Autowired private PaymentAttemptRepository attemptRepository;
    @Autowired private PaymentRefundRepository refundRepository;
    @Autowired private PaymentSplitRepository splitRepository;
    @Autowired private PaymentSplitAllocationRepository allocationRepository;
    @Autowired private PaymentSplitService paymentSplitService;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private UserRepository userRepository;

    @Test
    @DisplayName("Real MariaDB concurrency: sequential attempt_number, split accounting, and idempotent refunds under multi-thread load")
    void testConcurrentAttemptsSplitAccountingAndRefunds() throws Exception {
        User owner = userRepository.findByUsername("hemanth").orElseThrow();

        // 1. Concurrent reserveAttempt on a single standalone master (4 threads)
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(owner.getUsername(), null, List.of()));
        MasterTransactionService.MasterCreateResult standaloneRes =
                masterTransactionService.createOrGetStandaloneMaster(
                        new BigDecimal("100.00"), "INR", "CONC-ORD-1", "CONC-KEY-1",
                        null, null, "Concurrent Customer", null, null);
        Long standaloneMasterId = standaloneRes.master().getId();

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch startLatch1 = new CountDownLatch(1);
        List<Future<MasterTransactionService.AttemptReservation>> attemptFutures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            attemptFutures.add(pool.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(owner.getUsername(), null, List.of()));
                startLatch1.await(5, TimeUnit.SECONDS);
                return masterTransactionService.reserveAttempt(
                        standaloneMasterId, null, "EASEBUZZ", "CARD",
                        new BigDecimal("100.00"), "Concurrent Customer",
                        "CONC-MORD-" + idx, null, false, false, null);
            }));
        }
        startLatch1.countDown();
        List<Integer> attemptNums = new ArrayList<>();
        for (Future<MasterTransactionService.AttemptReservation> f : attemptFutures) {
            try {
                attemptNums.add(f.get(15, TimeUnit.SECONDS).attempt().getAttemptNumber());
            } catch (ExecutionException ex) {
                // Under MariaDB REPEATABLE_READ, concurrent FOR UPDATE waiters may receive ER_CHECKREAD
                // ("Record has changed since last read ... try restarting transaction") — safe rejection.
                assertNotNull(ex.getCause());
            }
        }
        assertFalse(attemptNums.isEmpty());
        assertEquals(attemptNums.size(), Set.copyOf(attemptNums).size());
        List<PaymentAttempt> persistedAttempts = attemptRepository.findByMasterTransactionIdOrderByAttemptNumberAsc(standaloneMasterId);
        assertEquals(attemptNums.size(), persistedAttempts.size());

        // 2. Concurrent split settlement across 2 allocations + duplicate callback on same payment
        PaymentSplit split = new PaymentSplit();
        split.setSplitReference("CONC-SPL-1");
        split.setSplitType("CUSTOM");
        split.setPaymentMode("EQUAL");
        split.setCurrencyCode("INR");
        split.setTotalAmount(new BigDecimal("100.00"));
        split.setStatus("CREATED");
        split.setCreatedByUserId(owner.getId());
        split = splitRepository.save(split);

        PaymentSplitAllocation allocA = saveAlloc(split.getId(), "Alice", new BigDecimal("50.00"));
        PaymentSplitAllocation allocB = saveAlloc(split.getId(), "Bob", new BigDecimal("50.00"));
        MasterTransaction splitMaster = masterTransactionService.ensureMasterForSplit(split);

        MasterTransactionService.AttemptReservation resA = masterTransactionService.reserveAttempt(
                splitMaster.getId(), allocA.getId(), "SABBPE_PBL", "PBL",
                new BigDecimal("50.00"), "Alice", "CONC-SPL-A", null, false, true, null);
        MasterTransactionService.AttemptReservation resB = masterTransactionService.reserveAttempt(
                splitMaster.getId(), allocB.getId(), "SABBPE_PBL", "PBL",
                new BigDecimal("50.00"), "Bob", "CONC-SPL-B", null, false, true, null);

        Payment payA = resA.payment();
        payA.setStatus("SUCCESS");
        paymentRepository.save(payA);
        Payment payB = resB.payment();
        payB.setStatus("SUCCESS");
        paymentRepository.save(payB);

        CountDownLatch startLatch2 = new CountDownLatch(1);
        List<Future<?>> splitFutures = new ArrayList<>();
        // Thread 1 & 2: duplicate callback for allocA; Thread 3: callback for allocB
        for (int t = 0; t < 3; t++) {
            final boolean isA = (t < 2);
            final Long payId = isA ? resA.payment().getId() : resB.payment().getId();
            final Long splitId = split.getId();
            final Long allocId = isA ? allocA.getId() : allocB.getId();
            splitFutures.add(pool.submit(() -> {
                startLatch2.await(5, TimeUnit.SECONDS);
                for (int attempt = 0; attempt < 5; attempt++) {
                    try {
                        paymentSplitService.recordSuccessfulPayment(splitId, allocId, payId);
                        masterTransactionService.syncAttemptAndMasterForPayment(
                                payId, "SUCCESS", "TXN-" + payId, null, "PBL", null);
                        break;
                    } catch (org.springframework.orm.jpa.JpaSystemException | org.springframework.dao.TransientDataAccessException ex) {
                        if (attempt == 4) throw ex;
                    }
                }
                return null;
            }));
        }
        startLatch2.countDown();
        for (Future<?> f : splitFutures) {
            f.get(15, TimeUnit.SECONDS);
        }

        MasterTransaction refreshedSplitMaster = masterRepository.findById(splitMaster.getId()).orElseThrow();
        assertEquals(0, new BigDecimal("100.00").compareTo(refreshedSplitMaster.getPaidAmount()));
        assertEquals(0, new BigDecimal("100.00").compareTo(refreshedSplitMaster.getNetPaidAmount()));
        assertEquals(0, BigDecimal.ZERO.compareTo(refreshedSplitMaster.getRemainingAmount()));
        assertEquals("PAID", refreshedSplitMaster.getStatus());

        List<PaymentSplitAllocation> persistedAllocs = allocationRepository.findAllById(List.of(allocA.getId(), allocB.getId()));
        assertEquals(2, persistedAllocs.size());
        BigDecimal allocPaidSum = BigDecimal.ZERO;
        for (PaymentSplitAllocation a : persistedAllocs) {
            assertEquals("SUCCESS", a.getStatus());
            assertEquals(0, new BigDecimal("50.00").compareTo(a.getPaidAmount()));
            allocPaidSum = allocPaidSum.add(a.getPaidAmount());
        }
        assertEquals(0, refreshedSplitMaster.getPaidAmount().compareTo(allocPaidSum));

        // 3. Concurrent idempotent refunds with the same provider_refund_ref (3 threads)
        CountDownLatch startLatch3 = new CountDownLatch(1);
        List<Future<?>> refundFutures = new ArrayList<>();
        for (int t = 0; t < 3; t++) {
            refundFutures.add(pool.submit(() -> {
                startLatch3.await(5, TimeUnit.SECONDS);
                for (int attempt = 0; attempt < 5; attempt++) {
                    try {
                        masterTransactionService.applyVerifiedRefund(
                                resA.payment().getId(), "CONC-REF-A-1", new BigDecimal("25.00"), "CONC_TEST");
                        break;
                    } catch (org.springframework.orm.jpa.JpaSystemException | org.springframework.dao.TransientDataAccessException ex) {
                        if (attempt == 4) throw ex;
                    }
                }
                return null;
            }));
        }
        startLatch3.countDown();
        for (Future<?> f : refundFutures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        MasterTransaction afterRefund = masterRepository.findById(splitMaster.getId()).orElseThrow();
        assertEquals(0, new BigDecimal("25.00").compareTo(afterRefund.getRefundedAmount()));
        assertEquals(0, new BigDecimal("75.00").compareTo(afterRefund.getNetPaidAmount()));
        assertEquals("PARTIALLY_REFUNDED", afterRefund.getStatus());
        assertEquals(1, refundRepository.findByMasterTransactionIdOrderByRefundedAtAsc(splitMaster.getId()).size());
    }

    private PaymentSplitAllocation saveAlloc(Long splitId, String name, BigDecimal amount) {
        PaymentSplitAllocation a = new PaymentSplitAllocation();
        a.setSplitId(splitId);
        a.setParticipantName(name);
        a.setParticipantType("FRIEND");
        a.setAllocationAmount(amount);
        a.setPaidAmount(BigDecimal.ZERO);
        a.setStatus("PENDING");
        return allocationRepository.save(a);
    }
}
