package com.raahi.dispatch.domain.exception;

import java.util.UUID;

/** A driver with that id is already registered. Mapped to HTTP 409. */
public class DriverAlreadyExistsException extends RuntimeException {

    public DriverAlreadyExistsException(UUID driverId) {
        super("Driver " + driverId + " is already registered");
    }
}
