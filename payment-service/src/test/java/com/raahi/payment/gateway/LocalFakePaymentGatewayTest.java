package com.raahi.payment.gateway;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class LocalFakePaymentGatewayTest {

    private final LocalFakePaymentGateway gateway = new LocalFakePaymentGateway();

    @Test
    void approvesByDefaultAndReplaysTheSameTransaction() {
        GatewayResult first = gateway.authorize("pay-1-authorize", "tok_ok",
                new BigDecimal("100.00"), "AED");
        GatewayResult second = gateway.authorize("pay-1-authorize", "tok_ok",
                new BigDecimal("100.00"), "AED");

        assertThat(first.getOutcome()).isEqualTo(GatewayOutcome.APPROVED);
        assertThat(second.getProviderTransactionId()).isEqualTo(first.getProviderTransactionId());
    }

    @Test
    void declinesTheDeclinedToken() {
        GatewayResult result = gateway.authorize("pay-2-authorize", "tok_declined",
                new BigDecimal("100.00"), "AED");
        assertThat(result.getOutcome()).isEqualTo(GatewayOutcome.DECLINED);
        assertThat(result.getFailureCode()).isEqualTo("CARD_DECLINED");
    }

    @Test
    void timesOutConsistentlyForTheTimeoutToken() {
        GatewayResult first = gateway.authorize("pay-3-authorize", "tok_timeout",
                new BigDecimal("100.00"), "AED");
        GatewayResult second = gateway.authorize("pay-3-authorize", "tok_timeout",
                new BigDecimal("100.00"), "AED");
        assertThat(first.getOutcome()).isEqualTo(GatewayOutcome.UNKNOWN);
        assertThat(second.getOutcome()).isEqualTo(GatewayOutcome.UNKNOWN);
    }

    @Test
    void resolvesATimeoutOnRetryWithTheSameReference() {
        GatewayResult first = gateway.authorize("pay-4-authorize", "tok_timeout_then_ok",
                new BigDecimal("100.00"), "AED");
        GatewayResult second = gateway.authorize("pay-4-authorize", "tok_timeout_then_ok",
                new BigDecimal("100.00"), "AED");

        assertThat(first.getOutcome()).isEqualTo(GatewayOutcome.UNKNOWN);
        assertThat(second.getOutcome()).isEqualTo(GatewayOutcome.APPROVED);
        assertThat(second.getProviderTransactionId()).isEqualTo("txn-pay-4-authorize");
    }

    @Test
    void failsCaptureForTheCaptureFailureToken() {
        assertThat(gateway.authorize("pay-5-authorize", "tok_capture_fails",
                new BigDecimal("100.00"), "AED").getOutcome()).isEqualTo(GatewayOutcome.APPROVED);
        assertThat(gateway.capture("pay-5-capture", "tok_capture_fails",
                new BigDecimal("100.00"), "AED").getOutcome()).isEqualTo(GatewayOutcome.FAILED);
    }

    @Test
    void refundAndVoidAreIdempotentPerReference() {
        GatewayResult refund1 = gateway.refund("refund-abc", new BigDecimal("10.00"), "AED");
        GatewayResult refund2 = gateway.refund("refund-abc", new BigDecimal("10.00"), "AED");
        GatewayResult void1 = gateway.voidAuthorization("pay-6-void");
        GatewayResult void2 = gateway.voidAuthorization("pay-6-void");

        assertThat(refund1.getOutcome()).isEqualTo(GatewayOutcome.APPROVED);
        assertThat(refund2.getProviderTransactionId()).isEqualTo(refund1.getProviderTransactionId());
        assertThat(void1.getProviderTransactionId()).isEqualTo(void2.getProviderTransactionId());
    }
}
