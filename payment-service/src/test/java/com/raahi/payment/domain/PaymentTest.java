package com.raahi.payment.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentTest {

    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");

    private Payment newPayment() {
        return Payment.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), new BigDecimal("1000.00"), "AED", NOW);
    }

    private Payment capturedPayment() {
        Payment payment = newPayment();
        payment.authorize("tok_test", "pay-1-authorize", NOW);
        payment.capture(NOW);
        return payment;
    }

    @Test
    @DisplayName("a new payment starts CREATED with zero captured and refunded amounts")
    void createsInCreatedState() {
        Payment payment = newPayment();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(payment.getCapturedAmount()).isEqualByComparingTo("0.00");
        assertThat(payment.getRefundedAmount()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("non-positive amounts are rejected at construction")
    void rejectsNonPositiveAmount() {
        assertThatThrownBy(() -> Payment.create(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), BigDecimal.ZERO, "AED", NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Payment.create(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("-1.00"), "AED", NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a payment cannot be captured twice")
    void cannotCaptureTwice() {
        Payment payment = capturedPayment();
        assertThatThrownBy(() -> payment.capture(NOW))
                .isInstanceOf(com.raahi.payment.exception.InvalidPaymentStateException.class);
    }

    @Test
    @DisplayName("a voided authorization cannot be captured")
    void voidedCannotBeCaptured() {
        Payment payment = newPayment();
        payment.authorize("tok_test", "pay-1-authorize", NOW);
        payment.voidAuthorization(NOW);
        assertThatThrownBy(() -> payment.capture(NOW))
                .isInstanceOf(com.raahi.payment.exception.InvalidPaymentStateException.class);
    }

    @Test
    @DisplayName("refunds cannot exceed the captured amount")
    void refundCannotExceedCaptured() {
        Payment payment = capturedPayment();
        assertThatThrownBy(() -> payment.reserveRefund(new BigDecimal("1000.01")))
                .isInstanceOf(com.raahi.payment.exception.RefundExceedsCapturedException.class);
    }

    @Test
    @DisplayName("partial refunds accumulate to REFUNDED and then refuse more")
    void partialThenFullRefund() {
        Payment payment = capturedPayment();

        payment.reserveRefund(new BigDecimal("400.00"));
        payment.applyRefund(NOW);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PARTIALLY_REFUNDED);
        assertThat(payment.refundableRemaining()).isEqualByComparingTo("600.00");

        payment.reserveRefund(new BigDecimal("600.00"));
        payment.applyRefund(NOW);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(payment.refundableRemaining()).isEqualByComparingTo("0.00");

        assertThatThrownBy(() -> payment.reserveRefund(new BigDecimal("0.01")))
                .isInstanceOf(com.raahi.payment.exception.InvalidPaymentStateException.class);
    }

    @Test
    @DisplayName("a released refund reservation restores the refundable amount")
    void releasingReservationRestoresAmount() {
        Payment payment = capturedPayment();
        payment.reserveRefund(new BigDecimal("250.00"));
        assertThat(payment.refundableRemaining()).isEqualByComparingTo("750.00");

        payment.releaseRefund(new BigDecimal("250.00"));
        assertThat(payment.refundableRemaining()).isEqualByComparingTo("1000.00");
    }

    @Test
    @DisplayName("an unrefundable payment rejects refunds in the domain")
    void refundRequiresCaptured() {
        Payment payment = newPayment();
        assertThatThrownBy(() -> payment.reserveRefund(BigDecimal.ONE))
                .isInstanceOf(com.raahi.payment.exception.InvalidPaymentStateException.class);
    }
}
