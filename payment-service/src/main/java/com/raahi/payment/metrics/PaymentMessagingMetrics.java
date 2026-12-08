package com.raahi.payment.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/** Consumer-side counters for the payment queue. */
@Component
public class PaymentMessagingMetrics {

    private final Counter consumed;
    private final Counter duplicates;
    private final Counter invalid;
    private final Counter failed;
    private final Counter retries;

    public PaymentMessagingMetrics(MeterRegistry registry) {
        this.consumed = Counter.builder("raahi.payment.consumer.consumed")
                .description("Payment events fully handled and acknowledged").register(registry);
        this.duplicates = Counter.builder("raahi.payment.consumer.duplicates")
                .description("Payment events already in the inbox").register(registry);
        this.invalid = Counter.builder("raahi.payment.consumer.invalid")
                .description("Payment events rejected as malformed or unsigned").register(registry);
        this.failed = Counter.builder("raahi.payment.consumer.failed")
                .description("Payment events whose processing threw and will be redelivered").register(registry);
        this.retries = Counter.builder("raahi.payment.consumer.retries")
                .description("Deliveries left on the queue for a later attempt").register(registry);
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

    public void retry() {
        retries.increment();
    }
}
