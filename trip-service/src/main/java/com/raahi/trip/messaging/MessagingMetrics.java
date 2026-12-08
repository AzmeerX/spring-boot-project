package com.raahi.trip.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Operational counters. Exposed through Actuator/Prometheus-compatible
 * Micrometer meters; no external monitoring service is involved.
 */
@Component
public class MessagingMetrics {

    private final Counter outboxPublished;
    private final Counter outboxRetries;
    private final Counter outboxPublishFailures;
    private final Counter consumed;
    private final Counter duplicates;
    private final Counter invalid;
    private final Counter failed;

    public MessagingMetrics(MeterRegistry registry, OutboxStore outboxStore) {
        this.outboxPublished = Counter.builder("raahi.outbox.published")
                .description("Outbox events sent to the broker").register(registry);
        this.outboxRetries = Counter.builder("raahi.outbox.retries")
                .description("Outbox send attempts that failed and were re-scheduled").register(registry);
        this.outboxPublishFailures = Counter.builder("raahi.outbox.publish.failures")
                .description("Outbox send attempts that failed").register(registry);
        this.consumed = Counter.builder("raahi.messaging.consumed")
                .description("Events applied by this consumer").register(registry);
        this.duplicates = Counter.builder("raahi.messaging.duplicates")
                .description("Events already applied (inbox hit)").register(registry);
        this.invalid = Counter.builder("raahi.messaging.invalid")
                .description("Events rejected as malformed or unsigned").register(registry);
        this.failed = Counter.builder("raahi.messaging.failed")
                .description("Events whose processing failed and will be retried").register(registry);
        Gauge.builder("raahi.outbox.pending", outboxStore, OutboxStore::pendingCount)
                .description("Outbox rows waiting to be published").register(registry);
    }

    public void published() {
        outboxPublished.increment();
    }

    public void retry() {
        outboxRetries.increment();
    }

    public void publishFailed() {
        outboxPublishFailures.increment();
    }

    public void consumed() {
        consumed.increment();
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
