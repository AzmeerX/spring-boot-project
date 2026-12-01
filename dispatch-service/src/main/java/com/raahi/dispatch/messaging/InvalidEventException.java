package com.raahi.dispatch.messaging;

/** An event that cannot be parsed, verified or validated. Never acknowledged. */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String message) {
        super(message);
    }
}
