package com.raahi.payment.api.dto;

import com.raahi.payment.domain.Payment;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Public representation of a payment. No token, no provider internals. */
public class PaymentResponse {

    private final UUID id;
    private final UUID tripId;
    private final UUID riderId;
    private final UUID driverId;
    private final BigDecimal amount;
    private final BigDecimal capturedAmount;
    private final BigDecimal refundedAmount;
    private final BigDecimal refundableAmount;
    private final String currency;
    private final String status;
    private final List<String> allowedNextStatuses;
    private final Instant createdAt;
    private final Instant updatedAt;
    private final Instant authorizedAt;
    private final Instant capturedAt;
    private final Instant voidedAt;
    private final Instant failedAt;
    private final long version;

    public PaymentResponse(Payment payment) {
        this.id = payment.getId();
        this.tripId = payment.getTripId();
        this.riderId = payment.getRiderId();
        this.driverId = payment.getDriverId();
        this.amount = payment.getAmount();
        this.capturedAmount = payment.getCapturedAmount();
        this.refundedAmount = payment.getRefundedAmount();
        this.refundableAmount = payment.refundableRemaining();
        this.currency = payment.getCurrency();
        this.status = payment.getStatus().name();
        this.allowedNextStatuses = new ArrayList<>();
        for (com.raahi.payment.domain.PaymentStatus next : payment.getStatus().allowedNext()) {
            this.allowedNextStatuses.add(next.name());
        }
        this.createdAt = payment.getCreatedAt();
        this.updatedAt = payment.getUpdatedAt();
        this.authorizedAt = payment.getAuthorizedAt();
        this.capturedAt = payment.getCapturedAt();
        this.voidedAt = payment.getVoidedAt();
        this.failedAt = payment.getFailedAt();
        this.version = payment.getVersion();
    }

    public UUID getId() {
        return id;
    }

    public UUID getTripId() {
        return tripId;
    }

    public UUID getRiderId() {
        return riderId;
    }

    public UUID getDriverId() {
        return driverId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public BigDecimal getCapturedAmount() {
        return capturedAmount;
    }

    public BigDecimal getRefundedAmount() {
        return refundedAmount;
    }

    public BigDecimal getRefundableAmount() {
        return refundableAmount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getStatus() {
        return status;
    }

    public List<String> getAllowedNextStatuses() {
        return allowedNextStatuses;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getAuthorizedAt() {
        return authorizedAt;
    }

    public Instant getCapturedAt() {
        return capturedAt;
    }

    public Instant getVoidedAt() {
        return voidedAt;
    }

    public Instant getFailedAt() {
        return failedAt;
    }

    public long getVersion() {
        return version;
    }
}
