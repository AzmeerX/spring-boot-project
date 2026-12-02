package com.raahi.payment.service;

import com.raahi.payment.domain.OperationType;
import com.raahi.payment.domain.Payment;
import com.raahi.payment.domain.PaymentStatus;
import com.raahi.payment.gateway.GatewayResult;
import com.raahi.payment.messaging.EventEnvelope;
import com.raahi.payment.messaging.PaymentEventInbox;
import com.raahi.payment.messaging.PaymentTripCancellations;
import com.raahi.payment.repository.PaymentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Persists the financial effect of a TripCancelled event.
 *
 * <p>Like the capture path, the provider call happens in the consumer, outside
 * any transaction; this class only writes. One transaction covers the guard, the
 * inbox, the operation record and the payment state change, so a crash leaves
 * either "nothing happened" or "the cancellation is fully recorded".</p>
 *
 * <p>Captured money is never reversed here: a CAPTURED or partially refunded
 * payment produces a durable conflict record and the existing refund workflow
 * stays the only way to move those funds.</p>
 */
@Service
public class PaymentCancellationHandler {

    private static final Logger log = LoggerFactory.getLogger(PaymentCancellationHandler.class);

    private final PaymentRepository payments;
    private final PaymentEventInbox inbox;
    private final PaymentTripCancellations cancellations;
    private final IdempotencyService idempotency;
    private final Clock clock;

    public PaymentCancellationHandler(PaymentRepository payments,
                                      PaymentEventInbox inbox,
                                      PaymentTripCancellations cancellations,
                                      IdempotencyService idempotency,
                                      Clock clock) {
        this.payments = payments;
        this.inbox = inbox;
        this.cancellations = cancellations;
        this.idempotency = idempotency;
        this.clock = clock;
    }

    /**
     * @param paymentId the payment for the trip, or {@code null} when none exists
     * @param voidResult the provider's answer for an AUTHORIZED payment, or
     *                   {@code null} when no provider call was needed
     */
    @Transactional
    public Outcome apply(EventEnvelope envelope, UUID tripId, UUID paymentId, GatewayResult voidResult) {
        Instant now = Instant.now(clock);

        Payment payment = paymentId == null ? null
                : payments.findByIdForUpdate(paymentId).orElse(null);

        // The consumer decides "void or not" from a read taken before this
        // transaction opened, and an authorization can win the race in between. In
        // that case there is no provider answer to record and the funds are still
        // held: acknowledging now would strand that authorization forever. Nothing
        // is written (no inbox claim, no guard) so the message is retried, and the
        // retry takes the AUTHORIZED path with a real void.
        if (payment != null && payment.getStatus() == PaymentStatus.AUTHORIZED && voidResult == null) {
            log.info("payment_cancellation_needs_void tripId={} paymentId={} (left on queue)",
                    tripId, paymentId);
            return Outcome.RETRY;
        }

        if (!inbox.claim(envelope.getEventId(), envelope.getEventType(), tripId, now)) {
            log.info("payment_cancellation_duplicate eventId={} tripId={}",
                    envelope.getEventId(), tripId);
            return Outcome.DUPLICATE;
        }

        // The guard is written even when this event is a duplicate of a different
        // delivery: the important fact is "this trip is cancelled", which the HTTP
        // paths must be able to see.
        String reason = envelope.getPayload().path("reason").asText(null);
        boolean firstGuard = cancellations.record(tripId, UUID.fromString(envelope.getEventId()),
                reason, now);
        if (!firstGuard) {
            log.info("payment_cancellation_guard_exists tripId={} eventId={}",
                    tripId, envelope.getEventId());
        }

        Outcome outcome = decide(payment, voidResult, now);
        cancellations.complete(tripId, outcome.name());
        inbox.complete(envelope.getEventId(), paymentId, outcome.name());

        log.info("payment_cancellation_applied tripId={} paymentId={} outcome={} eventId={}",
                tripId, paymentId, outcome, envelope.getEventId());
        return outcome;
    }

    private Outcome decide(Payment payment, GatewayResult voidResult, Instant now) {
        if (payment == null) {
            return Outcome.NO_PAYMENT;
        }
        PaymentStatus status = payment.getStatus();
        switch (status) {
            case CREATED:
                // CREATED has no VOIDED transition; FAILED is the legal terminal
                // state, and the guard is what stops a later authorization.
                payment.fail("TRIP_CANCELLED", now);
                payments.save(payment);
                return Outcome.PAYMENT_FAILED;

            case AUTHORIZED:
                return voidAuthorized(payment, voidResult, now);

            case VOIDED:
                return Outcome.ALREADY_VOIDED;

            case FAILED:
                return Outcome.ALREADY_FAILED;

            case CAPTURED:
            case PARTIALLY_REFUNDED:
                // Money has moved. Reversing it automatically would bypass the
                // refund workflow and its ledger entries, so this is a conflict.
                return Outcome.CONFLICT_CAPTURED;

            case REFUNDED:
                // Fully refunded: nothing left to void, and no money to protect.
                return Outcome.ALREADY_REFUNDED;

            default:
                return Outcome.CONFLICT_CAPTURED;
        }
    }

    private Outcome voidAuthorized(Payment payment, GatewayResult voidResult, Instant now) {
        if (voidResult == null) {
            return Outcome.CONFLICT_PENDING_VOID;
        }
        if (!voidResult.isApproved()) {
            // The provider refused or failed the void. The authorization still
            // stands, so the payment stays AUTHORIZED and the refusal is recorded.
            log.warn("payment_void_not_approved paymentId={} outcome={} code={}",
                    payment.getId(), voidResult.getOutcome(), voidResult.getFailureCode());
            return Outcome.VOID_DECLINED;
        }

        // Stable per trip: a retried cancellation maps onto the same operation row
        // and the same provider reference, so the provider replays its answer.
        String operationKey = "trip-cancelled:" + payment.getTripId();
        BeginResult begin = idempotency.begin(operationKey, OperationType.VOID, payment.getId(),
                RequestFingerprint.of("TRIP_CANCELLED", payment.getTripId().toString()), true);
        if (begin.isReplay()) {
            return Outcome.ALREADY_VOIDED;
        }

        payment.voidAuthorization(now);
        payments.save(payment);
        idempotency.complete(operationKey, payment.getId(), 200, "{\"status\":\"VOIDED\"}");
        return Outcome.VOIDED;
    }

    public enum Outcome {
        /** No payment existed at cancellation time; the guard blocks any later one. */
        NO_PAYMENT,
        /** CREATED -> FAILED; it can never be authorized. */
        PAYMENT_FAILED,
        /** AUTHORIZED -> VOIDED after the provider confirmed the void. */
        VOIDED,
        /** Provider refused or failed the void; the payment stays AUTHORIZED. */
        VOID_DECLINED,
        /** Nothing to do: already void. */
        ALREADY_VOIDED,
        /** Nothing to do: already failed. */
        ALREADY_FAILED,
        /** Nothing to do: fully refunded. */
        ALREADY_REFUNDED,
        /** Captured money must go through the refund workflow, not a void. */
        CONFLICT_CAPTURED,
        /** AUTHORIZED but the void has not been attempted/confirmed yet. */
        CONFLICT_PENDING_VOID,
        /** This event id was already consumed. */
        DUPLICATE,
        /** The payment became AUTHORIZED after the void decision: retry with a void. */
        RETRY
    }
}
