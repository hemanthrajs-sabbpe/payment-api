package com.example.payment_api;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;

@Entity
@Table(name = "payment_refunds")
public class PaymentRefund {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "master_transaction_id", nullable = false)
    private Long masterTransactionId;

    @Column(name = "payment_attempt_id", nullable = false)
    private Long paymentAttemptId;

    @Column(name = "payment_id", nullable = false)
    private Long paymentId;

    @Column(name = "provider_refund_ref", nullable = false, length = 150)
    private String providerRefundRef;

    @Column(name = "refund_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal refundAmount;

    @Column(name = "refund_status", nullable = false, length = 30)
    private String refundStatus = "VERIFIED";

    @Column(name = "verification_source", nullable = false, length = 50)
    private String verificationSource;

    @Column(name = "refunded_at", nullable = false)
    private LocalDateTime refundedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    public PaymentRefund() {
    }

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        if (this.refundedAt == null) {
            this.refundedAt = now;
        }
        if (this.refundAmount != null) {
            this.refundAmount = this.refundAmount.setScale(2, RoundingMode.HALF_UP);
        }
    }

    public Long getId() { return id; }
    public Long getMasterTransactionId() { return masterTransactionId; }
    public void setMasterTransactionId(Long masterTransactionId) { this.masterTransactionId = masterTransactionId; }
    public Long getPaymentAttemptId() { return paymentAttemptId; }
    public void setPaymentAttemptId(Long paymentAttemptId) { this.paymentAttemptId = paymentAttemptId; }
    public Long getPaymentId() { return paymentId; }
    public void setPaymentId(Long paymentId) { this.paymentId = paymentId; }
    public String getProviderRefundRef() { return providerRefundRef; }
    public void setProviderRefundRef(String providerRefundRef) { this.providerRefundRef = providerRefundRef; }
    public BigDecimal getRefundAmount() { return refundAmount; }
    public void setRefundAmount(BigDecimal refundAmount) { this.refundAmount = refundAmount; }
    public String getRefundStatus() { return refundStatus; }
    public void setRefundStatus(String refundStatus) { this.refundStatus = refundStatus; }
    public String getVerificationSource() { return verificationSource; }
    public void setVerificationSource(String verificationSource) { this.verificationSource = verificationSource; }
    public LocalDateTime getRefundedAt() { return refundedAt; }
    public void setRefundedAt(LocalDateTime refundedAt) { this.refundedAt = refundedAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
