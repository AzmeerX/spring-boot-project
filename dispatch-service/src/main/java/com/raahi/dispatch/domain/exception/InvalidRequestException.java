package com.raahi.dispatch.domain.exception;

/**
 * The request is well-formed but cannot be honoured as sent — an unknown radius,
 * a blank name, a missing location. Mapped to HTTP 400.
 */
public class InvalidRequestException extends RuntimeException {

    public InvalidRequestException(String message) {
        super(message);
    }
}
