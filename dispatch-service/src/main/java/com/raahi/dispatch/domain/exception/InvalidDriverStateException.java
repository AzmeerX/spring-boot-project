package com.raahi.dispatch.domain.exception;

/**
 * The driver cannot perform the requested transition in its current state
 * (e.g. going OFFLINE while RESERVED). Mapped to HTTP 409.
 */
public class InvalidDriverStateException extends RuntimeException {

    public InvalidDriverStateException(String message) {
        super(message);
    }
}
