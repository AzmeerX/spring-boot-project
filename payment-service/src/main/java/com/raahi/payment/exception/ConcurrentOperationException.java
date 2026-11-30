package com.raahi.payment.exception;

/**
 * Another request is currently executing this exact idempotent operation and
 * has not committed its result yet. The client should retry; no financial
 * operation was performed twice.
 */
public class ConcurrentOperationException extends PaymentException {

    public ConcurrentOperationException(String message) {
        super("CONCURRENT_OPERATION", 409, message);
    }
}
