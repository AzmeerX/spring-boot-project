package com.raahi.payment.messaging;

/** An event that cannot be parsed, verified or validated. Never acknowledged. */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String message) {
        super(message);
    }
}
