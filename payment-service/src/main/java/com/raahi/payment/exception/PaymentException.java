package com.raahi.payment.exception;

/**
 * Base class for every failure this service reports with a stable API code.
 * Kept in {@code com.raahi.payment.exception} so domain and service code can
 * throw it without depending on the web layer.
 */
public abstract class PaymentException extends RuntimeException {

    private final String code;
    private final int status;

    protected PaymentException(String code, int status, String message) {
        super(message);
        this.code = code;
        this.status = status;
    }

    public String getCode() {
        return code;
    }

    public int getStatus() {
        return status;
    }
}
