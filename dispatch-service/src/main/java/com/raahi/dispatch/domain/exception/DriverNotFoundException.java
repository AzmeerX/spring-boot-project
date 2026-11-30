package com.raahi.dispatch.domain.exception;

import java.util.UUID;

/** No driver with that id. Mapped to HTTP 404. */
public class DriverNotFoundException extends RuntimeException {

    private final UUID driverId;

    public DriverNotFoundException(UUID driverId) {
        super("Driver " + driverId + " was not found");
        this.driverId = driverId;
    }

    public UUID getDriverId() {
        return driverId;
    }
}
