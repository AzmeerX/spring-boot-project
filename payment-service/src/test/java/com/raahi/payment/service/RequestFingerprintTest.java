package com.raahi.payment.service;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RequestFingerprintTest {

    @Test
    void isStableForTheSamePayload() {
        UUID id = UUID.fromString("11111111-1111-4111-8111-111111111111");
        String first = RequestFingerprint.of("CREATE", id.toString(), "100.00", "AED");
        String second = RequestFingerprint.of("CREATE", id.toString(), "100.00", "AED");
        assertThat(first).isEqualTo(second).hasSize(64);
    }

    @Test
    void differsWhenAnyPartDiffers() {
        String base = RequestFingerprint.of("REFUND", "pay-1", "10.00", "damaged");
        assertThat(RequestFingerprint.of("REFUND", "pay-1", "10.01", "damaged")).isNotEqualTo(base);
        assertThat(RequestFingerprint.of("REFUND", "pay-1", "10.00", "other")).isNotEqualTo(base);
        assertThat(RequestFingerprint.of("CAPTURE", "pay-1", "10.00", "damaged")).isNotEqualTo(base);
    }

    @Test
    void refundReferenceIsDeterministicPerKeyAndFitsTheColumn() {
        String first = RequestFingerprint.refundReference("client-key-1");
        String second = RequestFingerprint.refundReference("client-key-1");
        String other = RequestFingerprint.refundReference("client-key-2");

        assertThat(first).isEqualTo(second).startsWith("refund-");
        assertThat(first).hasSizeLessThanOrEqualTo(80);
        assertThat(other).isNotEqualTo(first);
    }

    @Test
    void operationReferenceNamesThePaymentAndTheOperation() {
        UUID paymentId = UUID.fromString("22222222-2222-4222-8222-222222222222");
        assertThat(RequestFingerprint.operationReference(paymentId, "CAPTURE"))
                .isEqualTo("pay-" + paymentId + "-capture");
    }
}
