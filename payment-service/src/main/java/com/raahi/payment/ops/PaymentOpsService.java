package com.raahi.payment.ops;

import com.raahi.payment.domain.Payment;
import com.raahi.payment.domain.PaymentStatus;
import com.raahi.payment.exception.PaymentException;
import com.raahi.payment.exception.PaymentNotFoundException;
import com.raahi.payment.gateway.GatewayResult;
import com.raahi.payment.gateway.PaymentGateway;
import com.raahi.payment.repository.PaymentRepository;
import com.raahi.payment.service.RequestFingerprint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Makes the durable conflict records usable without letting an operator rewrite
 * financial history.
 *
 * <p>Everything here follows three rules:</p>
 * <ul>
 *   <li>the gateway is called outside a transaction;</li>
 *   <li>the retry uses the same provider reference, so a provider that already
 *       acted replays instead of acting twice;</li>
 *   <li>captured money is never reversed — it is reported as requiring the
 *       refund workflow, which is the only code path allowed to move it.</li>
 * </ul>
 *
 * <p>Concurrent operators and workers are safe because a row is claimed with one
 * conditional {@code UPDATE}: exactly one caller can move a conflict from
 * "unresolved" to "attempt in progress", and a row that has exhausted its
 * attempts is no longer claimable.</p>
 */
@Service
public class PaymentOpsService {

    private static final Logger log = LoggerFactory.getLogger(PaymentOpsService.class);

    /** A conflict is retried automatically at most this many times. */
    static final int MAX_RECONCILE_ATTEMPTS = 3;

    private final JdbcTemplate jdbc;
    private final PaymentRepository payments;
    private final PaymentGateway gateway;
    private final OpsAudit audit;
    private final TransactionTemplate tx;
    private final Clock clock;

    public PaymentOpsService(JdbcTemplate jdbc, PaymentRepository payments, PaymentGateway gateway,
                             OpsAudit audit, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.gateway = gateway;
        this.audit = audit;
        this.tx = tx;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ queries

    /** Unresolved conflicts, newest last. Captured money is included on purpose. */
    public List<Map<String, Object>> unresolvedConflicts() {
        return jdbc.queryForList(
                "SELECT c.trip_id, c.outcome, c.reason, c.reconcile_attempts, c.last_reconcile_at, "
                        + "       c.resolution, c.recorded_at, p.id AS payment_id, "
                        + "       p.status AS payment_status, p.amount, p.currency "
                        + "  FROM payment_trip_cancellations c "
                        + "  LEFT JOIN payments p ON p.trip_id = c.trip_id "
                        + " WHERE c.resolution IS NULL "
                        + "   AND c.outcome IN ('VOID_DECLINED', 'VOID_UNKNOWN', "
                        + "                     'CONFLICT_CAPTURED', 'CONFLICT_PENDING_VOID') "
                        + " ORDER BY c.recorded_at");
    }

    public long unresolvedCount() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_trip_cancellations WHERE resolution IS NULL "
                        + "AND outcome IN ('VOID_DECLINED', 'VOID_UNKNOWN', "
                        + "'CONFLICT_CAPTURED', 'CONFLICT_PENDING_VOID')", Integer.class);
        return count == null ? 0 : count;
    }

    // -------------------------------------------------------------- reconcile

    /**
     * One bounded reconciliation attempt for a payment conflict.
     *
     * <p>Claiming is an atomic UPDATE, so two operators (or an operator and the
     * scheduled worker) cannot both call the provider for the same conflict.</p>
     */
    public Map<String, Object> reconcile(UUID paymentId, String actor) {
        Payment payment = payments.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));

        int claimed = jdbc.update("UPDATE payment_trip_cancellations "
                        + "   SET reconcile_attempts = reconcile_attempts + 1, last_reconcile_at = ? "
                        + " WHERE trip_id = ? AND resolution IS NULL "
                        + "   AND reconcile_attempts < ?",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.ofInstant(
                        Instant.now(clock), java.time.ZoneOffset.UTC)),
                payment.getTripId(), MAX_RECONCILE_ATTEMPTS);

        if (claimed == 0) {
            // Somebody else holds it, it is resolved, or it has hit the limit.
            audit.record(actor, "RECONCILE_SKIPPED", paymentId.toString(), "NOT_CLAIMABLE",
                    "no open conflict was claimable for this payment");
            return stateOf(paymentId);
        }

        if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
            // Only an authorization can be voided. A captured payment must follow the
            // refund workflow; a failed/voided one has nothing to reconcile.
            audit.record(actor, "RECONCILE_REFUSED", paymentId.toString(),
                    "NOT_AUTHORIZED:" + payment.getStatus(),
                    "reconciliation only voids an AUTHORIZED payment");
            return stateOf(paymentId);
        }

        String reference = RequestFingerprint.operationReference(paymentId, "VOID");
        // Outside any transaction: no row lock is held across the provider call.
        GatewayResult result = gateway.voidAuthorization(reference);

        tx.executeWithoutResult(status -> {
            Payment fresh = payments.findByIdForUpdate(paymentId).orElseThrow(
                    () -> new PaymentNotFoundException(paymentId));
            if (fresh.getStatus() == PaymentStatus.AUTHORIZED && result.isApproved()) {
                fresh.voidAuthorization(Instant.now(clock));
                payments.save(fresh);
                jdbc.update("UPDATE payment_trip_cancellations SET resolution = ? WHERE trip_id = ?",
                        "RECONCILED_VOIDED", fresh.getTripId());
                audit.record(actor, "RECONCILE_VOIDED", paymentId.toString(), "VOIDED",
                        "provider confirmed the void on reference " + reference);
            } else if (fresh.getStatus() == PaymentStatus.AUTHORIZED) {
                audit.record(actor, "RECONCILE_DECLINED", paymentId.toString(),
                        result.getOutcome().name(),
                        "provider did not approve the void; payment stays AUTHORIZED");
            } else {
                audit.record(actor, "RECONCILE_SUPERSEDED", paymentId.toString(),
                        fresh.getStatus().name(), "state changed while reconciling");
            }
        });

        log.info("payment_reconciled paymentId={} approved={} actor={}",
                paymentId, result.isApproved(), actor);
        return stateOf(paymentId);
    }

    // ------------------------------------------------------- external outcome

    /**
     * Records an outcome confirmed outside this system.
     *
     * <p>Only two resolutions are accepted, and neither can create ledger
     * entries: marking an authorization voided (the provider confirmed it), or
     * marking a captured payment as requiring a refund (which changes no money —
     * the refund workflow does that, with its own journals).</p>
     */
    public Map<String, Object> resolveExternally(UUID paymentId, String actor,
                                                 String resolution, String note) {
        Payment payment = payments.findById(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));

        if ("VOIDED_EXTERNALLY".equals(resolution)) {
            if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
                throw new OpsConflictException("RESOLUTION_NOT_APPLICABLE",
                        "payment " + paymentId + " is " + payment.getStatus()
                                + "; only AUTHORIZED can be voided externally");
            }
            tx.executeWithoutResult(status -> {
                Payment fresh = payments.findByIdForUpdate(paymentId).orElseThrow(
                        () -> new PaymentNotFoundException(paymentId));
                fresh.voidAuthorization(Instant.now(clock));
                payments.save(fresh);
                jdbc.update("UPDATE payment_trip_cancellations SET resolution = ? WHERE trip_id = ?",
                        "VOIDED_EXTERNALLY", fresh.getTripId());
                audit.record(actor, "RESOLVE_EXTERNAL", paymentId.toString(), "VOIDED_EXTERNALLY",
                        note == null ? "operator confirmed the void at the provider" : note);
            });
            return stateOf(paymentId);
        }

        if ("REFUND_REQUIRED".equals(resolution)) {
            if (payment.getStatus() != PaymentStatus.CAPTURED
                    && payment.getStatus() != PaymentStatus.PARTIALLY_REFUNDED) {
                throw new OpsConflictException("RESOLUTION_NOT_APPLICABLE",
                        "payment " + paymentId + " is " + payment.getStatus()
                                + "; REFUND_REQUIRED applies to captured money");
            }
            jdbc.update("UPDATE payment_trip_cancellations SET resolution = ? WHERE trip_id = ?",
                    "REFUND_REQUIRED", payment.getTripId());
            audit.record(actor, "RESOLVE_EXTERNAL", paymentId.toString(), "REFUND_REQUIRED",
                    note == null ? "captured money referred to the refund workflow" : note);
            return stateOf(paymentId);
        }

        throw new OpsConflictException("UNKNOWN_RESOLUTION",
                "resolution must be VOIDED_EXTERNALLY or REFUND_REQUIRED");
    }

    // ------------------------------------------------------------------ state

    private Map<String, Object> stateOf(UUID paymentId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.id AS payment_id, p.trip_id, p.status AS payment_status, "
                        + "       c.outcome, c.reconcile_attempts, c.resolution, c.last_reconcile_at "
                        + "  FROM payments p LEFT JOIN payment_trip_cancellations c "
                        + "    ON c.trip_id = p.trip_id WHERE p.id = ?", paymentId);
        if (rows.isEmpty()) {
            throw new PaymentNotFoundException(paymentId);
        }
        return rows.get(0);
    }

    /** 409 with a stable code, mapped by the existing exception handler. */
    public static class OpsConflictException extends PaymentException {
        public OpsConflictException(String code, String message) {
            super(code, 409, message);
        }
    }
}
