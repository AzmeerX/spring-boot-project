package com.raahi.dispatch.domain.exception;

import java.math.BigDecimal;

/**
 * Every candidate inside the radius lost the race, or there was no candidate at
 * all. Mapped to HTTP 409 with error code NO_DRIVER_AVAILABLE — the request is
 * valid, the fleet simply cannot satisfy it right now.
 */
public class NoDriverAvailableException extends RuntimeException {

    private final BigDecimal radiusKm;
    private final int candidatesConsidered;

    public NoDriverAvailableException(BigDecimal radiusKm, int candidatesConsidered) {
        super("No available driver could be assigned within " + radiusKm.toPlainString() + " km"
                + " (" + candidatesConsidered + " candidate(s) considered)");
        this.radiusKm = radiusKm;
        this.candidatesConsidered = candidatesConsidered;
    }

    public BigDecimal getRadiusKm() {
        return radiusKm;
    }

    public int getCandidatesConsidered() {
        return candidatesConsidered;
    }
}
