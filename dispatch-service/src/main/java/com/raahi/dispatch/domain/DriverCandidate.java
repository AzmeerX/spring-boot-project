package com.raahi.dispatch.domain;

import java.math.BigDecimal;

/**
 * A driver that survived the exact-distance filter, together with how far it is
 * from the pickup point. Ordering is always by distance, then driver id — the
 * tie-break makes ranking deterministic when two drivers are the same distance
 * away, which matters both for tests and for repeatability of assignments.
 */
public final class DriverCandidate implements Comparable<DriverCandidate> {

    private final Driver driver;
    private final BigDecimal distanceKm;

    public DriverCandidate(Driver driver, BigDecimal distanceKm) {
        this.driver = driver;
        this.distanceKm = distanceKm;
    }

    public Driver getDriver() {
        return driver;
    }

    public BigDecimal getDistanceKm() {
        return distanceKm;
    }

    @Override
    public int compareTo(DriverCandidate other) {
        int byDistance = this.distanceKm.compareTo(other.distanceKm);
        if (byDistance != 0) {
            return byDistance;
        }
        return this.driver.getDriverId().compareTo(other.driver.getDriverId());
    }

    @Override
    public String toString() {
        return driver.getDriverId() + "@" + distanceKm + "km";
    }
}
