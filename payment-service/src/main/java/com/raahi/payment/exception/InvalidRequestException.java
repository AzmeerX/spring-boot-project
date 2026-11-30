package com.raahi.payment.exception;

public class InvalidRequestException extends PaymentException {

    public InvalidRequestException(String message) {
        super("INVALID_REQUEST", 400, message);
    }
}
