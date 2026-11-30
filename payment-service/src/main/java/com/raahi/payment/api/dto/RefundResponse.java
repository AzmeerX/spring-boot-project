package com.raahi.payment.api.dto;

import com.raahi.payment.domain.Refund;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public class RefundResponse {

    private final UUID id;
    private final UUID paymentId;
    private final BigDecimal amount;
    private final String currency;
    private final String reason;
    private final String status;
    private final BigDecimal driverShare;
    private final BigDecimal commissionShare;
    private final Instant createdAt;
    private final Instant completedAt;

    public RefundResponse(Refund refund) {
        this.id = refund.getId();
        this.paymentId = refund.getPaymentId();
        this.amount = refund.getAmount();
        this.currency = refund.getCurrency();
        this.reason = refund.getReason();
        this.status = refund.getStatus().name();
        this.driverShare = refund.getDriverShare();
        this.commissionShare = refund.getCommissionShare();
        this.createdAt = refund.getCreatedAt();
        this.completedAt = refund.getCompletedAt();
    }

    public UUID getId() {
        return id;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getReason() {
        return reason;
    }

    public String getStatus() {
        return status;
    }

    public BigDecimal getDriverShare() {
        return driverShare;
    }

    public BigDecimal getCommissionShare() {
        return commissionShare;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }
}
