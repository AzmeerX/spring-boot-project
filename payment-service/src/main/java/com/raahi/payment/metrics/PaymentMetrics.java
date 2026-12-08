package com.raahi.payment.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Money-movement counters and the two backlog gauges operators care about.
 *
 * <p>Outcomes are a fixed set of labels ({@code success}/{@code failure}); no
 * payment, trip or provider id ever becomes a label. The backlog is a database
 * count refreshed on a schedule, not per scrape: a monitoring read must not add
 * query load proportional to Prometheus's scrape interval.</p>
 */
@Component
public class PaymentMetrics {

    private static final Logger log = LoggerFactory.getLogger(PaymentMetrics.class);

    /** Mirrors PaymentOpsService.MAX_RECONCILE_ATTEMPTS. */
    private static final int MAX_RECONCILE_ATTEMPTS = 3;

    private final Counter authorizationSuccess;
    private final Counter authorizationFailure;
    private final Counter captureSuccess;
    private final Counter captureFailure;
    private final Counter voidSuccess;
    private final Counter voidFailure;
    private final AtomicLong reconciliationBacklog = new AtomicLong(0L);
    private final AtomicLong outstandingConflicts = new AtomicLong(0L);
    private final JdbcTemplate jdbc;

    public PaymentMetrics(MeterRegistry registry, JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.authorizationSuccess = operation(registry, "authorize", "success");
        this.authorizationFailure = operation(registry, "authorize", "failure");
        this.captureSuccess = operation(registry, "capture", "success");
        this.captureFailure = operation(registry, "capture", "failure");
        this.voidSuccess = operation(registry, "void", "success");
        this.voidFailure = operation(registry, "void", "failure");

        Gauge.builder("raahi.payment.reconciliation.backlog", reconciliationBacklog, AtomicLong::doubleValue)
                .description("Unresolved payment conflicts with a durable record")
                .register(registry);
        Gauge.builder("raahi.payment.conflicts.outstanding", outstandingConflicts, AtomicLong::doubleValue)
                .description("Unresolved conflicts that exhausted automatic reconciliation")
                .register(registry);
    }

    private static Counter operation(MeterRegistry registry, String operation, String outcome) {
        return Counter.builder("raahi.payment.operations")
                .tag("operation", operation)
                .tag("outcome", outcome)
                .description("Payment operations by bounded outcome")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${raahi.observability.payment-backlog-refresh-ms:30000}",
            initialDelayString = "${raahi.observability.payment-backlog-initial-delay-ms:10000}")
    public void refreshBacklog() {
        try {
            Long backlog = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM payment_trip_cancellations WHERE resolution IS NULL "
                            + "AND outcome IN ('VOID_DECLINED','VOID_UNKNOWN','CONFLICT_CAPTURED',"
                            + "'CONFLICT_PENDING_VOID')", Long.class);
            Long exhausted = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM payment_trip_cancellations WHERE resolution IS NULL "
                            + "AND reconcile_attempts >= ? "
                            + "AND outcome IN ('VOID_DECLINED','VOID_UNKNOWN','CONFLICT_CAPTURED',"
                            + "'CONFLICT_PENDING_VOID')", Long.class, MAX_RECONCILE_ATTEMPTS);
            reconciliationBacklog.set(backlog == null ? 0L : backlog);
            outstandingConflicts.set(exhausted == null ? 0L : exhausted);
        } catch (RuntimeException e) {
            // Keep the last values: a query failure is a database problem, which
            // the readiness group already reports; zeroing the backlog here would
            // falsely read as "all conflicts resolved".
            log.debug("payment_backlog_refresh_failed error={}", e.getMessage());
        }
    }

    public void authorizationSucceeded() {
        authorizationSuccess.increment();
    }

    public void authorizationFailed() {
        authorizationFailure.increment();
    }

    public void captureSucceeded() {
        captureSuccess.increment();
    }

    public void captureFailed() {
        captureFailure.increment();
    }

    public void voidSucceeded() {
        voidSuccess.increment();
    }

    public void voidFailed() {
        voidFailure.increment();
    }
}
