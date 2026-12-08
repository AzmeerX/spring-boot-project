package com.raahi.payment.ops;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Bounded automatic reconciliation of open payment conflicts.
 *
 * <p>It does exactly what an operator would do through the endpoint — one
 * {@link PaymentOpsService#reconcile} per conflict — so there is no second code
 * path that could drift from the manual one. Safety comes from the claim inside
 * that method: this worker and a human clicking reconcile at the same time cannot
 * both call the provider.</p>
 *
 * <p>The batch is small and the retry count is capped, so a provider that keeps
 * declining stops being retried instead of being hammered.</p>
 */
@Component
public class PaymentReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciliationJob.class);

    private final JdbcTemplate jdbc;
    private final PaymentOpsService paymentOps;
    private final int batchSize;

    public PaymentReconciliationJob(JdbcTemplate jdbc, PaymentOpsService paymentOps,
                                    @org.springframework.beans.factory.annotation.Value(
                                            "${raahi.ops.reconcile-batch-size:10}") int batchSize) {
        this.jdbc = jdbc;
        this.paymentOps = paymentOps;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${raahi.ops.reconcile-delay-ms:60000}",
            initialDelayString = "${raahi.ops.reconcile-initial-delay-ms:300000}")
    public void reconcileOpenConflicts() {
        List<UUID> paymentIds = jdbc.queryForList(
                "SELECT p.id FROM payment_trip_cancellations c "
                        + "  JOIN payments p ON p.trip_id = c.trip_id "
                        + " WHERE c.resolution IS NULL "
                        + "   AND c.outcome IN ('VOID_DECLINED', 'VOID_UNKNOWN') "
                        + "   AND c.reconcile_attempts < ? "
                        + " ORDER BY c.recorded_at LIMIT ?",
                UUID.class, PaymentOpsService.MAX_RECONCILE_ATTEMPTS, batchSize);

        for (UUID paymentId : paymentIds) {
            try {
                paymentOps.reconcile(paymentId, "system:reconciliation");
            } catch (RuntimeException e) {
                // One bad row must not stop the batch.
                log.warn("reconciliation_failed paymentId={} error={}", paymentId, e.getMessage());
            }
        }
        if (!paymentIds.isEmpty()) {
            log.info("reconciliation_batch size={}", paymentIds.size());
        }
    }
}
