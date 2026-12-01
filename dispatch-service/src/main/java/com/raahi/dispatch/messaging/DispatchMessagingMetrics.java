package com.raahi.dispatch.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Operational counters for the dispatch side of the workflow. */
@Component
public class DispatchMessagingMetrics {

    private final Counter published;
    private final Counter retries;
    private final Counter processed;
    private final Counter duplicates;
    private final Counter invalid;
    private final Counter failed;

    public DispatchMessagingMetrics(MeterRegistry registry, DispatchOutboxStore outboxStore) {
        this.published = Counter.builder("raahi.dispatch.outbox.published")
                .description("Dispatch events sent to raahi-trip-events").register(registry);
        this.retries = Counter.builder("raahi.dispatch.outbox.retries")
                .description("Dispatch outbox sends that failed").register(registry);
        this.processed = Counter.builder("raahi.dispatch.consumer.processed")
                .description("TripRequested commands applied").register(registry);
        this.duplicates = Counter.builder("raahi.dispatch.consumer.duplicates")
                .description("TripRequested commands already in the inbox").register(registry);
        this.invalid = Counter.builder("raahi.dispatch.consumer.invalid")
                .description("Commands rejected as malformed or unsigned").register(registry);
        this.failed = Counter.builder("raahi.dispatch.consumer.failed")
                .description("Commands whose processing failed and will be retried").register(registry);
        Gauge.builder("raahi.dispatch.outbox.pending", outboxStore, DispatchOutboxStore::pendingCount)
                .description("Dispatch outbox rows waiting to be published").register(registry);
    }

    public void published() {
        published.increment();
    }

    public void retry() {
        retries.increment();
    }

    public void processed() {
        processed.increment();
    }

    public void duplicate() {
        duplicates.increment();
    }

    public void invalid() {
        invalid.increment();
    }

    public void failed() {
        failed.increment();
    }
}
