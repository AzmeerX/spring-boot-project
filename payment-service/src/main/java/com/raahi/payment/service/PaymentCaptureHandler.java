package com.raahi.payment.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.raahi.payment.api.dto.PaymentResponse;
import com.raahi.payment.domain.LedgerJournal;
import com.raahi.payment.domain.OperationType;
import com.raahi.payment.domain.Payment;
import com.raahi.payment.domain.PaymentStatus;
import com.raahi.payment.exception.PaymentNotFoundException;
import com.raahi.payment.gateway.GatewayResult;
import com.raahi.payment.messaging.EventEnvelope;
import com.raahi.payment.messaging.PaymentEventInbox;
import com.raahi.payment.repository.PaymentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

/**
 * Persists the financial effect of a TripCompleted event.
 *
 * <p>The provider call happens in the consumer, outside any transaction; this
 * class only writes. Everything it writes — inbox row, payment state, capture
 * journal, ledger postings, operation record — commits together or not at all,
 * so a crash at any point leaves either "no capture" or "one capture, fully
 * booked".</p>
 *
 * <p>The payment row is locked first, which serialises two concurrent deliveries
 * of the same event: the loser blocks, then finds the inbox row already claimed
 * (or the payment already captured) and does nothing financial.</p>
 */
@Service
public class PaymentCaptureHandler {

    private static final Logger log = LoggerFactory.getLogger(PaymentCaptureHandler.class);

    private final PaymentRepository payments;
    private final PaymentEventInbox inbox;
    private final LedgerService ledger;
    private final IdempotencyService idempotency;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public PaymentCaptureHandler(PaymentRepository payments,
                                 PaymentEventInbox inbox,
                                 LedgerService ledger,
                                 IdempotencyService idempotency,
                                 ObjectMapper objectMapper,
                                 Clock clock) {
        this.payments = payments;
        this.inbox = inbox;
        this.ledger = ledger;
        this.idempotency = idempotency;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public Outcome apply(EventEnvelope envelope, UUID paymentId, GatewayResult result,
                         String providerReference) {
        Instant now = Instant.now(clock);
        UUID tripId = UUID.fromString(envelope.getPayload().get("tripId").asText());

        Payment payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new PaymentNotFoundException(paymentId));

        if (!inbox.claim(envelope.getEventId(), envelope.getEventType(), tripId, now)) {
            log.info("payment_event_duplicate eventId={} paymentId={}", envelope.getEventId(), paymentId);
            return Outcome.DUPLICATE;
        }

        if (isCaptured(payment.getStatus())) {
            // Reached only when the event id is new but the money already moved,
            // e.g. a producer that re-emitted the completion under a fresh id.
            inbox.complete(envelope.getEventId(), paymentId, "ALREADY_CAPTURED");
            log.warn("payment_already_captured paymentId={} status={} eventId={}",
                    paymentId, payment.getStatus(), envelope.getEventId());
            return Outcome.ALREADY_CAPTURED;
        }

        if (payment.getStatus() != PaymentStatus.AUTHORIZED) {
            // FAILED / VOIDED / CREATED: capture would bypass the state machine.
            inbox.complete(envelope.getEventId(), paymentId, "NOT_CAPTURABLE");
            log.warn("payment_not_capturable paymentId={} status={} eventId={}",
                    paymentId, payment.getStatus(), envelope.getEventId());
            return Outcome.NOT_CAPTURABLE;
        }

        if (!result.isApproved()) {
            payment.fail(result.getFailureCode(), now);
            payments.save(payment);
            inbox.complete(envelope.getEventId(), paymentId, "NOT_CAPTURABLE");
            log.warn("payment_capture_declined paymentId={} code={} eventId={}",
                    paymentId, result.getFailureCode(), envelope.getEventId());
            return Outcome.GATEWAY_FAILED;
        }

        // Stable per trip, not per event: a second completion for the same trip
        // maps onto the same operation row rather than creating another capture.
        String operationKey = operationKey(tripId);
        BeginResult begin = idempotency.begin(operationKey, OperationType.CAPTURE, paymentId,
                RequestFingerprint.of("TRIP_COMPLETED", tripId.toString()), true);
        if (begin.isReplay()) {
            inbox.complete(envelope.getEventId(), paymentId, "ALREADY_CAPTURED");
            return Outcome.ALREADY_CAPTURED;
        }

        LedgerJournal journal = ledger.postCapture(payment);
        payment.capture(providerReference, journal.getId(), now);
        payments.save(payment);
        idempotency.complete(operationKey, paymentId, 200, json(new PaymentResponse(payment)));
        inbox.complete(envelope.getEventId(), paymentId, "CAPTURED");

        log.info("payment_captured paymentId={} tripId={} journal={} providerRef={} eventId={}",
                paymentId, tripId, journal.getId(), providerReference, envelope.getEventId());
        return Outcome.CAPTURED;
    }

    /**
     * Marks an event consumed without moving money (payment missing or in a state
     * that must not be captured), so the message is acknowledged and retried no
     * further.
     */
    @Transactional
    public void recordNotCapturable(EventEnvelope envelope, UUID tripId, UUID paymentId, String outcome) {
        inbox.claim(envelope.getEventId(), envelope.getEventType(), tripId, Instant.now(clock));
        inbox.complete(envelope.getEventId(), paymentId, outcome);
    }

    private static boolean isCaptured(PaymentStatus status) {
        return status == PaymentStatus.CAPTURED
                || status == PaymentStatus.PARTIALLY_REFUNDED
                || status == PaymentStatus.REFUNDED;
    }

    private static String operationKey(UUID tripId) {
        return "trip-completed:" + tripId;
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialise payment response", e);
        }
    }

    public enum Outcome {
        /** This delivery performed the capture. */
        CAPTURED,
        /** The money had already moved for this trip. */
        ALREADY_CAPTURED,
        /** The same event id was already consumed. */
        DUPLICATE,
        /** The payment was not in a capturable state; nothing was captured. */
        NOT_CAPTURABLE,
        /** The provider declined or failed the capture. */
        GATEWAY_FAILED
    }
}
