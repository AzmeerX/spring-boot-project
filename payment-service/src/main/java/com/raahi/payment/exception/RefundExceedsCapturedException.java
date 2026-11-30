package com.raahi.payment.exception;

import java.math.BigDecimal;
import java.util.UUID;

public class RefundExceedsCapturedException extends PaymentException {

    public RefundExceedsCapturedException(UUID paymentId, BigDecimal remaining, BigDecimal requested) {
        super("REFUND_EXCEEDS_CAPTURED", 409,
                "Refund of " + requested.toPlainString() + " exceeds the "
                        + remaining.toPlainString() + " still refundable on payment " + paymentId);
    }
}
