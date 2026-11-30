package com.raahi.payment.exception;

public class MissingIdempotencyKeyException extends PaymentException {

    public MissingIdempotencyKeyException() {
        super("MISSING_IDEMPOTENCY_KEY", 400,
                "Every mutating payment request must carry an Idempotency-Key header");
    }
}
