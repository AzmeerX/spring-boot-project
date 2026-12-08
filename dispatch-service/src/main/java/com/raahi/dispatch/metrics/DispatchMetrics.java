package com.raahi.dispatch.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Dispatch-quality counters.
 *
 * <p>These answer the operational questions an on-call engineer actually asks:
 * is the search finding anyone, are reservations losing races, and is the
 * assignment path succeeding? None of them carries a driver or trip id as a
 * label — that would create one series per ride.</p>
 */
@Component
public class DispatchMetrics {

    private final Counter nearbySearches;
    private final Counter noDriverAvailable;
    private final Counter assignmentSuccesses;
    private final Counter assignmentFailures;
    private final Counter reservationConflicts;

    public DispatchMetrics(MeterRegistry registry) {
        this.nearbySearches = Counter.builder("raahi.dispatch.nearby.searches")
                .description("Nearby-driver searches performed").register(registry);
        this.noDriverAvailable = Counter.builder("raahi.dispatch.no_driver")
                .description("Assignments that found no free driver in radius").register(registry);
        this.assignmentSuccesses = Counter.builder("raahi.dispatch.assignment.successes")
                .description("Reservations that were committed").register(registry);
        this.assignmentFailures = Counter.builder("raahi.dispatch.assignment.failures")
                .description("Assignment attempts that ended without a driver").register(registry);
        this.reservationConflicts = Counter.builder("raahi.dispatch.reservation.conflicts")
                .description("Reservation attempts the driver's conditional write rejected").register(registry);
    }

    public void nearbySearch() {
        nearbySearches.increment();
    }

    public void noDriver() {
        noDriverAvailable.increment();
        assignmentFailures.increment();
    }

    public void assigned() {
        assignmentSuccesses.increment();
    }

    public void assignmentFailed() {
        assignmentFailures.increment();
    }

    public void reservationConflict() {
        reservationConflicts.increment();
    }
}
