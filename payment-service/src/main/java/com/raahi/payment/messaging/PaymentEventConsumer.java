package com.raahi.payment.messaging;

import com.raahi.payment.domain.Payment;
import com.raahi.payment.domain.PaymentStatus;
import com.raahi.payment.gateway.GatewayOutcome;
import com.raahi.payment.gateway.GatewayResult;
import com.raahi.payment.gateway.PaymentGateway;
import com.raahi.payment.repository.PaymentRepository;
import com.raahi.payment.logging.LogContext;
import com.raahi.payment.metrics.PaymentMessagingMetrics;
import com.raahi.payment.service.PaymentCancellationHandler;
import com.raahi.payment.service.PaymentCaptureHandler;
import com.raahi.payment.service.RequestFingerprint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Consumes the payment queue: {@code TripCompleted} captures, {@code TripCancelled}
 * compensates.
 *
 * <p>Both paths follow the same shape — verify, find the payment, call the
 * provider OUTSIDE any transaction, then persist everything in one transaction
 * and delete the message only after it committed. The provider reference is
 * derived from the payment id, so a retried call is the same provider operation
 * rather than a second charge or a second void.</p>
 */
@Component
public class PaymentEventConsumer {

    private static final Logger log = LoggerFactory.getLogger(PaymentEventConsumer.class);

    private final SqsClient sqs;
    private final MessagingProperties properties;
    private final EventCodec codec;
    private final PaymentRepository payments;
    private final PaymentEventInbox inbox;
    private final PaymentGateway gateway;
    private final PaymentCaptureHandler capture;
    private final PaymentCancellationHandler cancellation;
    private final Clock clock;
    private final PaymentMessagingMetrics metrics;

    public PaymentEventConsumer(SqsClient sqs,
                                MessagingProperties properties,
                                EventCodec codec,
                                PaymentRepository payments,
                                PaymentEventInbox inbox,
                                PaymentGateway gateway,
                                PaymentCaptureHandler capture,
                                PaymentCancellationHandler cancellation,
                                Clock clock,
                                PaymentMessagingMetrics metrics) {
        this.sqs = sqs;
        this.properties = properties;
        this.codec = codec;
        this.payments = payments;
        this.inbox = inbox;
        this.gateway = gateway;
        this.capture = capture;
        this.cancellation = cancellation;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${raahi.messaging.consumer-delay-ms:500}",
            initialDelayString = "${raahi.messaging.consumer-initial-delay-ms:0}")
    public void poll() {
        if (!properties.isEnabled()) {
            return;
        }
        String queueUrl = MessagingConfig.queueUrl(properties.getSqsEndpoint(), properties.getPaymentQueue());
        List<Message> messages;
        try {
            messages = sqs.receiveMessage(ReceiveMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .maxNumberOfMessages(properties.getConsumerMaxMessages())
                    .waitTimeSeconds(properties.getConsumerWaitSeconds())
                    .visibilityTimeout(properties.getVisibilitySeconds())
                    .build()).messages();
        } catch (RuntimeException e) {
            metrics.failed();
            log.warn("payment_queue_receive_failed error={}", e.getMessage());
            return;
        }

        for (Message message : messages) {
            // Cleared first (and again in the finally): consumer threads are reused.
            LogContext.clear();
            try {
                if (handle(message.body())) {
                    metrics.consumed();
                    delete(queueUrl, message);
                } else {
                    metrics.retry();
                }
            } catch (InvalidEventException e) {
                metrics.invalid();
                LogContext.outcome("INVALID");
                log.warn("payment_event_rejected messageId={} reason={} (left on queue for redrive)",
                        message.messageId(), e.getMessage());
            } catch (RuntimeException e) {
                metrics.failed();
                LogContext.outcome("FAILED");
                log.warn("payment_event_failed messageId={} error={} (left on queue)",
                        message.messageId(), e.getMessage());
            } finally {
                LogContext.clear();
            }
        }
    }

    /** @return true when the message has been fully handled and may be deleted */
    private boolean handle(String body) {
        EventEnvelope envelope = codec.decode(body);
        // Correlation comes from the event, not from the thread: the same id the
        // rider's HTTP request got, carried through the outbox.
        LogContext.apply(envelope);
        try {
            return handleDecoded(envelope);
        } finally {
            LogContext.clear();
        }
    }

    private boolean handleDecoded(EventEnvelope envelope) {
        UUID tripId = UUID.fromString(requireText(envelope, "tripId"));

        if (EventTypes.TRIP_CANCELLED.equals(envelope.getEventType())) {
            return handleCancelled(envelope, tripId);
        }
        if (!EventTypes.TRIP_COMPLETED.equals(envelope.getEventType())) {
            throw new InvalidEventException("Unsupported eventType " + envelope.getEventType()
                    + " on the payment queue");
        }
        return handleCompleted(envelope, tripId);
    }

    // ----------------------------------------------------------------- capture

    private boolean handleCompleted(EventEnvelope envelope, UUID tripId) {
        if (inbox.contains(envelope.getEventId())) {
            log.info("payment_event_duplicate eventId={} tripId={}", envelope.getEventId(), tripId);
            return true;
        }

        Payment payment = payments.findByTripId(tripId).orElse(null);
        if (payment == null) {
            // The payment may not exist yet: leave the message for a later attempt.
            log.warn("payment_event_no_payment tripId={} eventId={} (left on queue)",
                    tripId, envelope.getEventId());
            return false;
        }

        verifyIdentity(envelope, payment);

        PaymentStatus status = payment.getStatus();
        if (status == PaymentStatus.CAPTURED
                || status == PaymentStatus.PARTIALLY_REFUNDED
                || status == PaymentStatus.REFUNDED) {
            capture.recordNotCapturable(envelope, tripId, payment.getId(), "ALREADY_CAPTURED");
            return true;
        }
        if (status == PaymentStatus.CREATED) {
            // Not authorized yet. Leave it: an authorization may follow, and
            // capturing an unauthorized payment would bypass the state machine.
            log.warn("payment_not_authorized_yet paymentId={} eventId={} (left on queue)",
                    payment.getId(), envelope.getEventId());
            return false;
        }
        if (status != PaymentStatus.AUTHORIZED) {
            capture.recordNotCapturable(envelope, tripId, payment.getId(),
                    "NOT_CAPTURABLE:" + status.name());
            log.warn("payment_not_capturable paymentId={} status={} eventId={}",
                    payment.getId(), status, envelope.getEventId());
            return true;
        }

        String providerReference = RequestFingerprint.operationReference(payment.getId(), "CAPTURE");
        GatewayResult result = gateway.capture(providerReference, payment.getPaymentMethodToken(),
                payment.getAmount(), payment.getCurrency());

        if (result.getOutcome() == GatewayOutcome.UNKNOWN) {
            log.warn("payment_capture_unknown paymentId={} providerRef={} (left on queue)",
                    payment.getId(), providerReference);
            return false;
        }

        PaymentCaptureHandler.Outcome outcome =
                capture.apply(envelope, payment.getId(), result, providerReference);
        LogContext.outcome(outcome.name());
        log.info("payment_event_handled eventId={} tripId={} outcome={}",
                envelope.getEventId(), tripId, outcome);
        return true;
    }

    // ------------------------------------------------------------ cancellation

    /**
     * A cancellation is never left unrecorded: even "no payment exists" writes a
     * durable guard, so a payment created a second later cannot be authorized.
     */
    private boolean handleCancelled(EventEnvelope envelope, UUID tripId) {
        if (inbox.contains(envelope.getEventId())) {
            log.info("payment_cancellation_duplicate eventId={} tripId={}",
                    envelope.getEventId(), tripId);
            return true;
        }

        Payment payment = payments.findByTripId(tripId).orElse(null);
        GatewayResult voidResult = null;

        if (payment != null && payment.getStatus() == PaymentStatus.AUTHORIZED) {
            String providerReference = RequestFingerprint.operationReference(payment.getId(), "VOID");
            voidResult = gateway.voidAuthorization(providerReference);
            if (voidResult.getOutcome() == GatewayOutcome.UNKNOWN) {
                // No definite answer: do not change financial state. The retry uses
                // the same reference, so the provider replays rather than re-voids.
                log.warn("payment_void_unknown paymentId={} providerRef={} (left on queue)",
                        payment.getId(), providerReference);
                return false;
            }
        }

        PaymentCancellationHandler.Outcome outcome = cancellation.apply(
                envelope, tripId, payment == null ? null : payment.getId(), voidResult);

        if (outcome == PaymentCancellationHandler.Outcome.RETRY) {
            // The authorization landed after we looked. Keep the message: the next
            // attempt voids it instead of acknowledging a stranded authorization.
            return false;
        }
        log.info("payment_cancellation_handled eventId={} tripId={} outcome={}",
                envelope.getEventId(), tripId, outcome);
        return true;
    }

    /**
     * The completion event must describe the payment it claims to pay for: a
     * currency or amount mismatch is a contract violation, not something to
     * reconcile silently.
     */
    private void verifyIdentity(EventEnvelope envelope, Payment payment) {
        String currency = requireText(envelope, "currency");
        if (!payment.getCurrency().equals(currency)) {
            throw new InvalidEventException("TripCompleted currency " + currency
                    + " does not match payment currency " + payment.getCurrency());
        }
        String amount = requireText(envelope, "fareAmount");
        if (new BigDecimal(amount).compareTo(payment.getAmount()) != 0) {
            throw new InvalidEventException("TripCompleted fare " + amount
                    + " does not match authorized amount " + payment.getAmount());
        }
    }

    private static String requireText(EventEnvelope envelope, String field) {
        String value = envelope.getPayload().path(field).asText(null);
        if (value == null || value.isEmpty()) {
            throw new InvalidEventException("payload." + field + " is required");
        }
        return value;
    }

    private void delete(String queueUrl, Message message) {
        sqs.deleteMessage(DeleteMessageRequest.builder()
                .queueUrl(queueUrl)
                .receiptHandle(message.receiptHandle())
                .build());
    }
}
