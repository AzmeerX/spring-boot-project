package com.raahi.trip.domain.exception;

/**
 * Thrown when a request is syntactically valid but semantically impossible,
 * e.g. a trip whose pickup and dropoff are the same point.
 * Mapped to HTTP 400 Bad Request.
 */
public class InvalidTripRequestException extends RuntimeException {

    public InvalidTripRequestException(String message) {
        super(message);
    }
}
