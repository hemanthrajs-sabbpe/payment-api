
package com.example.payment_api;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.math.BigDecimal;

public class EasebuzzPaymentRequest {

    @NotNull
    @DecimalMin(value = "1.00")
    private BigDecimal amount;

    @NotBlank
    private String productinfo;

    @NotBlank
    private String firstname;

    @NotBlank
    @Email
    private String email;

    @NotBlank
    @Pattern(regexp = "[0-9]{10}",
             message = "Phone must contain 10 digits")
    private String phone;

    private Long masterTransactionId;
    private String masterRef;
    private String originalOrderRef;
    private String idempotencyKey;
    private String organizationId;
    private Boolean supersedePending;

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public String getProductinfo() {
        return productinfo;
    }

    public void setProductinfo(String productinfo) {
        this.productinfo = productinfo;
    }

    public String getFirstname() {
        return firstname;
    }

    public void setFirstname(String firstname) {
        this.firstname = firstname;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public String getPhone() {
        return phone;
    }

    public void setPhone(String phone) {
        this.phone = phone;
    }

    public Long getMasterTransactionId() { return masterTransactionId; }
    public void setMasterTransactionId(Long masterTransactionId) { this.masterTransactionId = masterTransactionId; }
    public String getMasterRef() { return masterRef; }
    public void setMasterRef(String masterRef) { this.masterRef = masterRef; }
    public String getOriginalOrderRef() { return originalOrderRef; }
    public void setOriginalOrderRef(String originalOrderRef) { this.originalOrderRef = originalOrderRef; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
    public String getOrganizationId() { return organizationId; }
    public void setOrganizationId(String organizationId) { this.organizationId = organizationId; }
    public Boolean getSupersedePending() { return supersedePending; }
    public void setSupersedePending(Boolean supersedePending) { this.supersedePending = supersedePending; }
}
