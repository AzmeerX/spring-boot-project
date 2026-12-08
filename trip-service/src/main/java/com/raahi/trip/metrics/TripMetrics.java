package com.raahi.trip.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Trip-lifecycle counters.
 *
 * <p>Only bounded dimensions are used: every meter is a single series (or a
 * series per a fixed enum value such as the dispatch outcome). Trip, rider and
 * driver ids are deliberately absent — one series per id would make Prometheus
 * cardinality grow with traffic.</p>
 */
@Component
public class TripMetrics {

    private final Counter created;
    private final Counter completed;
    private final Counter cancelled;
    private final Counter dispatchAssigned;
    private final Counter dispatchUnavailable;
    private final Counter idempotentReplays;

    public TripMetrics(MeterRegistry registry) {
        this.created = Counter.builder("raahi.trip.created")
                .description("Trips created by a new request (replays excluded)").register(registry);
        this.completed = Counter.builder("raahi.trip.completed")
                .description("Trips whose assignment was completed").register(registry);
        this.cancelled = Counter.builder("raahi.trip.cancelled")
                .description("Trips cancelled while still cancellable").register(registry);
        this.dispatchAssigned = Counter.builder("raahi.trip.dispatch.outcomes")
                .tag("outcome", "assigned")
                .description("Dispatch outcomes applied by the Trip Service").register(registry);
        this.dispatchUnavailable = Counter.builder("raahi.trip.dispatch.outcomes")
                .tag("outcome", "unavailable")
                .register(registry);
        this.idempotentReplays = Counter.builder("raahi.trip.idempotent.replays")
                .description("Create requests answered from an idempotency key").register(registry);
    }

    public void created() {
        created.increment();
    }

    public void completed() {
        completed.increment();
    }

    public void cancelled() {
        cancelled.increment();
    }

    public void dispatchAssigned() {
        dispatchAssigned.increment();
    }

    public void dispatchUnavailable() {
        dispatchUnavailable.increment();
    }

    public void idempotentReplay() {
        idempotentReplays.increment();
    }
}
