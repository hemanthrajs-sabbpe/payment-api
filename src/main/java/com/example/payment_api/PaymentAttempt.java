package com.example.payment_api;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;

@Entity
@Table(name = "payment_attempts")
public class PaymentAttempt {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "master_transaction_id", nullable = false)
    private Long masterTransactionId;

    @Column(name = "allocation_id")
    private Long allocationId;

    @Column(name = "payment_id", nullable = false, unique = true)
    private Long paymentId;

    @Column(name = "parent_attempt_id")
    private Long parentAttemptId;

    @Column(name = "attempt_number", nullable = false)
    private Integer attemptNumber;

    @Column(name = "gateway_provider", length = 50)
    private String gatewayProvider;

    @Column(name = "payment_method", length = 50)
    private String paymentMethod;

    @Column(name = "attempt_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal attemptAmount;

    @Column(name = "refunded_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal refundedAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

    @Column(name = "status", nullable = false, length = 30)
    private String status;

    @Column(name = "merchant_order_ref", length = 255)
    private String merchantOrderRef;

    @Column(name = "provider_transaction_ref", length = 255)
    private String providerTransactionRef;

    @Column(name = "provider_master_ref", length = 255)
    private String providerMasterRef;

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "record_source", nullable = false, length = 30)
    private String recordSource = "RUNTIME";

    @Column(name = "initiated_at")
    private LocalDateTime initiatedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public PaymentAttempt() {
    }

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (this.createdAt == null) {
            this.createdAt = now;
        }
        this.updatedAt = now;
        if (this.initiatedAt == null && "RUNTIME".equals(this.recordSource)) {
            this.initiatedAt = this.createdAt;
        }
        if (this.attemptAmount != null) {
            this.attemptAmount = this.attemptAmount.setScale(2, RoundingMode.HALF_UP);
        }
        if (this.refundedAmount == null) {
            this.refundedAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        } else {
            this.refundedAmount = this.refundedAmount.setScale(2, RoundingMode.HALF_UP);
        }
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
        if (this.attemptAmount != null) {
            this.attemptAmount = this.attemptAmount.setScale(2, RoundingMode.HALF_UP);
        }
        if (this.refundedAmount != null) {
            this.refundedAmount = this.refundedAmount.setScale(2, RoundingMode.HALF_UP);
        }
    }

    public Long getId() { return id; }
    public Long getMasterTransactionId() { return masterTransactionId; }
    public void setMasterTransactionId(Long masterTransactionId) { this.masterTransactionId = masterTransactionId; }
    public Long getAllocationId() { return allocationId; }
    public void setAllocationId(Long allocationId) { this.allocationId = allocationId; }
    public Long getPaymentId() { return paymentId; }
    public void setPaymentId(Long paymentId) { this.paymentId = paymentId; }
    public Long getParentAttemptId() { return parentAttemptId; }
    public void setParentAttemptId(Long parentAttemptId) { this.parentAttemptId = parentAttemptId; }
    public Integer getAttemptNumber() { return attemptNumber; }
    public void setAttemptNumber(Integer attemptNumber) { this.attemptNumber = attemptNumber; }
    public String getGatewayProvider() { return gatewayProvider; }
    public void setGatewayProvider(String gatewayProvider) { this.gatewayProvider = gatewayProvider; }
    public String getPaymentMethod() { return paymentMethod; }
    public void setPaymentMethod(String paymentMethod) { this.paymentMethod = paymentMethod; }
    public BigDecimal getAttemptAmount() { return attemptAmount; }
    public void setAttemptAmount(BigDecimal attemptAmount) { this.attemptAmount = attemptAmount; }
    public BigDecimal getRefundedAmount() { return refundedAmount; }
    public void setRefundedAmount(BigDecimal refundedAmount) { this.refundedAmount = refundedAmount; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getMerchantOrderRef() { return merchantOrderRef; }
    public void setMerchantOrderRef(String merchantOrderRef) { this.merchantOrderRef = merchantOrderRef; }
    public String getProviderTransactionRef() { return providerTransactionRef; }
    public void setProviderTransactionRef(String providerTransactionRef) { this.providerTransactionRef = providerTransactionRef; }
    public String getProviderMasterRef() { return providerMasterRef; }
    public void setProviderMasterRef(String providerMasterRef) { this.providerMasterRef = providerMasterRef; }
    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason; }
    public String getRecordSource() { return recordSource; }
    public void setRecordSource(String recordSource) { this.recordSource = recordSource; }
    public LocalDateTime getInitiatedAt() { return initiatedAt; }
    public void setInitiatedAt(LocalDateTime initiatedAt) { this.initiatedAt = initiatedAt; }
    public LocalDateTime getCompletedAt() { return completedAt; }
    public void setCompletedAt(LocalDateTime completedAt) { this.completedAt = completedAt; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
}
