package com.raahi.payment.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentStatusTest {

    @Test
    @DisplayName("the legal transitions are exactly the documented ones")
    void legalTransitions() {
        assertThat(PaymentStatus.CREATED.canTransitionTo(PaymentStatus.AUTHORIZED)).isTrue();
        assertThat(PaymentStatus.CREATED.canTransitionTo(PaymentStatus.FAILED)).isTrue();
        assertThat(PaymentStatus.AUTHORIZED.canTransitionTo(PaymentStatus.CAPTURED)).isTrue();
        assertThat(PaymentStatus.AUTHORIZED.canTransitionTo(PaymentStatus.VOIDED)).isTrue();
        assertThat(PaymentStatus.AUTHORIZED.canTransitionTo(PaymentStatus.FAILED)).isTrue();
        assertThat(PaymentStatus.CAPTURED.canTransitionTo(PaymentStatus.PARTIALLY_REFUNDED)).isTrue();
        assertThat(PaymentStatus.CAPTURED.canTransitionTo(PaymentStatus.REFUNDED)).isTrue();
        assertThat(PaymentStatus.PARTIALLY_REFUNDED.canTransitionTo(PaymentStatus.REFUNDED)).isTrue();
        assertThat(PaymentStatus.PARTIALLY_REFUNDED.canTransitionTo(PaymentStatus.PARTIALLY_REFUNDED)).isTrue();
    }

    @Test
    @DisplayName("capture is single-shot: no state transitions into CAPTURED except AUTHORIZED")
    void captureIsSingleShot() {
        assertThat(PaymentStatus.CAPTURED.canTransitionTo(PaymentStatus.CAPTURED)).isFalse();
        for (PaymentStatus status : PaymentStatus.values()) {
            if (status != PaymentStatus.AUTHORIZED) {
                assertThat(status.canTransitionTo(PaymentStatus.CAPTURED))
                        .as(status + " -> CAPTURED")
                        .isFalse();
            }
        }
    }

    @Test
    @DisplayName("terminal states allow nothing")
    void terminalStates() {
        for (PaymentStatus terminal : new PaymentStatus[]{
                PaymentStatus.REFUNDED, PaymentStatus.VOIDED, PaymentStatus.FAILED}) {
            assertThat(terminal.isTerminal()).as(terminal.name()).isTrue();
            for (PaymentStatus target : PaymentStatus.values()) {
                assertThat(terminal.canTransitionTo(target))
                        .as(terminal + " -> " + target)
                        .isFalse();
            }
        }
    }

    @Test
    @DisplayName("a voided authorization cannot be captured")
    void voidedCannotBeCaptured() {
        assertThat(PaymentStatus.VOIDED.canTransitionTo(PaymentStatus.CAPTURED)).isFalse();
    }

    @Test
    @DisplayName("refunds only follow a capture, never a failed or voided payment")
    void refundRequiresCapture() {
        assertThat(PaymentStatus.CREATED.canTransitionTo(PaymentStatus.REFUNDED)).isFalse();
        assertThat(PaymentStatus.AUTHORIZED.canTransitionTo(PaymentStatus.REFUNDED)).isFalse();
        assertThat(PaymentStatus.FAILED.canTransitionTo(PaymentStatus.REFUNDED)).isFalse();
    }
}
