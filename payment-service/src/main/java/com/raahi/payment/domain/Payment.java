package com.raahi.payment.domain;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.EnumType;
import javax.persistence.Enumerated;
import javax.persistence.Id;
import javax.persistence.Table;
import javax.persistence.Version;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

/**
 * A payment for one trip, and the aggregate that owns its lifecycle.
 *
 * <p>Money is always {@link BigDecimal} with scale 2. Mutations validate their
 * own preconditions and throw {@link com.raahi.payment.exception.InvalidPaymentStateException}
 * (409) rather than relying on the service layer to remember the rules.</p>
 *
 * <p>{@code refundedAmount} is the reserved-plus-applied refund total: a refund
 * reserves its amount before the provider is called, so two concurrent refunds
 * can never both pass the "remaining" check. A provider failure releases the
 * reservation.</p>
 */
@Entity
@Table(name = "payments")
public class Payment {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "trip_id", nullable = false, unique = true)
    private UUID tripId;

    @Column(name = "rider_id", nullable = false)
    private UUID riderId;

    @Column(name = "driver_id", nullable = false)
    private UUID driverId;

    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "captured_amount", nullable = false)
    private BigDecimal capturedAmount;

    @Column(name = "refunded_amount", nullable = false)
    private BigDecimal refundedAmount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private PaymentStatus status;

    @Column(name = "payment_method_token", length = 64)
    private String paymentMethodToken;

    @Column(name = "provider_reference", length = 80)
    private String providerReference;

    @Column(name = "failure_code", length = 64)
    private String failureCode;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "authorized_at")
    private Instant authorizedAt;

    @Column(name = "provider_capture_reference", length = 120)
    private String providerCaptureReference;

    @Column(name = "capture_journal_id")
    private UUID captureJournalId;

    @Column(name = "captured_at")
    private Instant capturedAt;

    @Column(name = "voided_at")
    private Instant voidedAt;

    @Column(name = "failed_at")
    private Instant failedAt;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    /** JPA only. */
    protected Payment() {
    }

    private Payment(UUID id,
                    UUID tripId,
                    UUID riderId,
                    UUID driverId,
                    BigDecimal amount,
                    String currency,
                    Instant now) {
        this.id = id;
        this.tripId = tripId;
        this.riderId = riderId;
        this.driverId = driverId;
        this.amount = amount;
        this.currency = currency;
        this.capturedAmount = zero();
        this.refundedAmount = zero();
        this.status = PaymentStatus.CREATED;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static Payment create(UUID id,
                                 UUID tripId,
                                 UUID riderId,
                                 UUID driverId,
                                 BigDecimal amount,
                                 String currency,
                                 Instant now) {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("Payment amount must be positive");
        }
        BigDecimal normalised = amount.setScale(2, RoundingMode.HALF_UP);
        if (normalised.signum() <= 0) {
            throw new IllegalArgumentException("Payment amount rounds to zero");
        }
        return new Payment(id, tripId, riderId, driverId, normalised, currency, now);
    }

    // ---------------------------------------------------------------- lifecycle

    /**
     * Records a successful authorization. The token is stored, the card is not
     * (there is no card: only a provider-issued token ever reaches this layer).
     */
    public void authorize(String paymentMethodToken, String providerReference, Instant now) {
        transition(PaymentStatus.AUTHORIZED, now);
        this.paymentMethodToken = paymentMethodToken;
        this.providerReference = providerReference;
        this.authorizedAt = now;
    }

    /** Authorization or capture was declined by the provider. */
    public void fail(String failureCode, Instant now) {
        transition(PaymentStatus.FAILED, now);
        this.failureCode = failureCode;
        this.failedAt = now;
    }

    /** Captures the full authorized amount. */
    public void capture(Instant now) {
        capture(null, null, now);
    }

    /**
     * Captures the authorized amount, recording the provider reference and the
     * ledger journal that booked it.
     *
     * <p>The provider reference is the idempotency key at the provider boundary;
     * the journal id is what makes "exactly one capture journal" checkable after
     * the fact rather than only enforced at insert time.</p>
     */
    public void capture(String providerCaptureReference, UUID captureJournalId, Instant now) {
        transition(PaymentStatus.CAPTURED, now);
        this.capturedAmount = this.amount;
        this.capturedAt = now;
        this.providerCaptureReference = providerCaptureReference;
        this.captureJournalId = captureJournalId;
    }

    /** Releases an authorization without moving money. */
    public void voidAuthorization(Instant now) {
        transition(PaymentStatus.VOIDED, now);
        this.voidedAt = now;
    }

    /**
     * Reserves part of the captured amount for a refund that is about to be
     * attempted against the provider. Rejecting here is what makes concurrent
     * refunds safe: the second request sees the first one's reservation.
     */
    public void reserveRefund(BigDecimal refundAmount) {
        requireStatus(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED);
        BigDecimal requested = refundAmount.setScale(2, RoundingMode.HALF_UP);
        if (requested.signum() <= 0) {
            throw new IllegalArgumentException("Refund amount must be positive");
        }
        BigDecimal available = refundableRemaining();
        if (requested.compareTo(available) > 0) {
            throw new com.raahi.payment.exception.RefundExceedsCapturedException(
                    id, available, requested);
        }
        this.refundedAmount = this.refundedAmount.add(requested);
    }

    /** Applies the refund that was reserved, moving the status when the money is all back. */
    public void applyRefund(Instant now) {
        requireStatus(PaymentStatus.CAPTURED, PaymentStatus.PARTIALLY_REFUNDED);
        this.updatedAt = now;
        this.status = refundedAmount.compareTo(capturedAmount) == 0
                ? PaymentStatus.REFUNDED
                : PaymentStatus.PARTIALLY_REFUNDED;
    }

    /** Releases a reservation whose provider call failed, restoring the remaining amount. */
    public void releaseRefund(BigDecimal refundAmount) {
        BigDecimal requested = refundAmount.setScale(2, RoundingMode.HALF_UP);
        BigDecimal updated = this.refundedAmount.subtract(requested);
        this.refundedAmount = updated.signum() < 0 ? zero() : updated;
        this.updatedAt = Instant.now();
    }

    public BigDecimal refundableRemaining() {
        return capturedAmount.subtract(refundedAmount).setScale(2, RoundingMode.HALF_UP);
    }

    // ---------------------------------------------------------------- helpers

    private void transition(PaymentStatus target, Instant now) {
        if (!status.canTransitionTo(target)) {
            throw new com.raahi.payment.exception.InvalidPaymentStateException(
                    id, status, target);
        }
        this.status = target;
        this.updatedAt = now;
    }

    private void requireStatus(PaymentStatus... allowed) {
        for (PaymentStatus candidate : allowed) {
            if (status == candidate) {
                return;
            }
        }
        throw new com.raahi.payment.exception.InvalidPaymentStateException(
                id, status, null);
    }

    private static BigDecimal zero() {
        return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    }

    // ---------------------------------------------------------------- getters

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

    public String getCurrency() {
        return currency;
    }

    public BigDecimal getCapturedAmount() {
        return capturedAmount;
    }

    public BigDecimal getRefundedAmount() {
        return refundedAmount;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getPaymentMethodToken() {
        return paymentMethodToken;
    }

    public String getProviderReference() {
        return providerReference;
    }

    public String getFailureCode() {
        return failureCode;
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

    public String getProviderCaptureReference() {
        return providerCaptureReference;
    }

    public UUID getCaptureJournalId() {
        return captureJournalId;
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
