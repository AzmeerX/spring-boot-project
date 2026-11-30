package com.raahi.dispatch.service;

import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.Driver;

import java.math.BigDecimal;

/**
 * What the caller gets back: the assignment, the driver it holds and how far
 * that driver was from the pickup point at dispatch time.
 */
public final class DispatchResult {

    private final Assignment assignment;
    private final Driver driver;
    private final BigDecimal distanceKm;
    private final boolean replayed;

    private DispatchResult(Assignment assignment, Driver driver, BigDecimal distanceKm, boolean replayed) {
        this.assignment = assignment;
        this.driver = driver;
        this.distanceKm = distanceKm;
        this.replayed = replayed;
    }

    public static DispatchResult assigned(Assignment assignment, Driver driver, BigDecimal distanceKm) {
        return new DispatchResult(assignment, driver, distanceKm, false);
    }

    public static DispatchResult replayed(Assignment assignment, Driver driver, BigDecimal distanceKm) {
        return new DispatchResult(assignment, driver, distanceKm, true);
    }

    public static DispatchResult transitioned(Assignment assignment, Driver driver, BigDecimal distanceKm) {
        return new DispatchResult(assignment, driver, distanceKm, false);
    }

    /** A read-only view (GET), where "replayed" has no meaning. */
    public static DispatchResult view(Assignment assignment, Driver driver, BigDecimal distanceKm) {
        return new DispatchResult(assignment, driver, distanceKm, false);
    }

    public Assignment getAssignment() {
        return assignment;
    }

    public Driver getDriver() {
        return driver;
    }

    public BigDecimal getDistanceKm() {
        return distanceKm;
    }

    public boolean isReplayed() {
        return replayed;
    }
}
