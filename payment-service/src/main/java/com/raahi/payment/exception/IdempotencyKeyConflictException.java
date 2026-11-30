package com.raahi.payment.exception;

public class IdempotencyKeyConflictException extends PaymentException {

    public IdempotencyKeyConflictException(String key) {
        super("IDEMPOTENCY_KEY_CONFLICT", 409,
                "Idempotency-Key '" + key + "' was already used for a different request");
    }
}
