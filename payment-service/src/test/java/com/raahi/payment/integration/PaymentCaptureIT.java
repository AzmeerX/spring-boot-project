package com.raahi.payment.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.raahi.payment.gateway.GatewayResult;
import com.raahi.payment.gateway.PaymentGateway;
import com.raahi.payment.messaging.EventCodec;
import com.raahi.payment.messaging.EventEnvelope;
import com.raahi.payment.messaging.EventTypes;
import com.raahi.payment.messaging.MessagingConfig;
import com.raahi.payment.messaging.MessagingProperties;
import com.raahi.payment.messaging.PaymentEventConsumer;
import com.raahi.payment.service.PaymentCaptureHandler;
import com.raahi.payment.service.RequestFingerprint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.PurgeQueueRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Reactor: a TripCompleted event captures the authorized payment exactly
 * once, with real PostgreSQL, real ElasticMQ and the real fake provider.
 *
 * <p>Every assertion is persisted state — payment status, journal count, ledger
 * balance, provider reference, inbox row — never "the handler was called".</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // The tests own the schedule: the first tick must not drain the queue.
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000",
        "raahi.messaging.visibility-seconds=1"})
class PaymentCaptureIT extends AbstractPaymentIT {

    @Autowired
    private SqsClient sqs;

    @Autowired
    private MessagingProperties messaging;

    @Autowired
    private EventCodec codec;

    @Autowired
    private PaymentEventConsumer consumer;

    @Autowired
    private PaymentCaptureHandler handler;

    @Autowired
    private PaymentGateway gateway;

    @Autowired
    private ObjectMapper mapper;

    private String queueUrl;

    @BeforeEach
    void resetQueue() {
        queueUrl = MessagingConfig.queueUrl(messaging.getSqsEndpoint(), messaging.getPaymentQueue());
        purge(queueUrl);
        purge(queueUrl + "-dlq");
    }

    // ------------------------------------------------------------------ helpers

    private String tripCompleted(UUID tripId, String fare, String currency) {
        return tripCompleted(tripId, fare, currency, tripId.toString());
    }

    private String tripCompleted(UUID tripId, String fare, String currency, String correlationId) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("riderId", "3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");
        payload.put("driverId", "9a7b6c5d-4e3f-4210-8a9b-0c1d2e3f4a5b");
        payload.put("fareAmount", new BigDecimal(fare));
        payload.put("currency", currency);
        payload.put("requestedAt", Instant.now().toString());
        payload.put("completedAt", Instant.now().toString());
        EventEnvelope envelope = codec.event(EventTypes.TRIP_COMPLETED, tripId, 5,
                correlationId, null, payload, Instant.now());
        return codec.encode(envelope);
    }

    private String tripCompleted(UUID tripId) {
        return tripCompleted(tripId, "1000.00", "AED");
    }

    private UUID paymentFor(UUID tripId) {
        JsonNode body = post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody();
        return UUID.fromString(body.get("id").asText());
    }

    private UUID authorizedPaymentFor(UUID tripId) {
        UUID paymentId = paymentFor(tripId);
        assertThat(authorize(paymentId, "tok_ok", UUID.randomUUID().toString()).getStatusCodeValue())
                .isEqualTo(200);
        return paymentId;
    }

    private void send(String body) {
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl).messageBody(body).build());
    }

    private void purge(String url) {
        sqs.purgeQueue(PurgeQueueRequest.builder().queueUrl(url).build());
    }

    private long countRows(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private String status(UUID paymentId) {
        return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId);
    }

    private long captureJournals(UUID paymentId) {
        return countRows("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? AND operation = 'CAPTURE'",
                paymentId);
    }

    private long visible(String url) {
        return Long.parseLong(sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                .queueUrl(url).attributeNamesWithStrings("ApproximateNumberOfMessages").build())
                .attributesAsStrings().get("ApproximateNumberOfMessages"));
    }

    private long inFlight(String url) {
        return Long.parseLong(sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                .queueUrl(url)
                .attributeNamesWithStrings("ApproximateNumberOfMessagesNotVisible").build())
                .attributesAsStrings().get("ApproximateNumberOfMessagesNotVisible"));
    }

    // -------------------------------------------------------------------- tests

    @Test
    @DisplayName("Correlation: TripCompleted is handled under the producer's correlation id, then the MDC is cleared")
    void correlationSurvivesTripCompletedAndMdcIsCleared() {
        UUID tripId = UUID.randomUUID();
        authorizedPaymentFor(tripId);

        ch.qos.logback.classic.Logger consumerLogger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(PaymentEventConsumer.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        consumerLogger.addAppender(appender);

        try {
            send(tripCompleted(tripId, "1000.00", "AED", "corr-payment-0001"));
            consumer.poll();
        } finally {
            consumerLogger.detachAppender(appender);
        }

        assertThat(appender.list)
                .as("the handler logged under the event's correlation id")
                .anyMatch(event -> "corr-payment-0001"
                        .equals(event.getMDCPropertyMap().get("correlationId")));
        assertThat(appender.list)
                .anyMatch(event -> "TripCompleted"
                        .equals(event.getMDCPropertyMap().get("eventType")));
        // The consumer thread is pooled: nothing may survive the message.
        assertThat(org.slf4j.MDC.get("correlationId")).isNull();
    }

    @Test
    @DisplayName("D/E: TripCompleted captures the authorized payment and books one balanced journal")
    void consumesTripCompletedAndCaptures() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = authorizedPaymentFor(tripId);
        send(tripCompleted(tripId));

        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("CAPTURED");
        assertThat(captureJournals(paymentId)).isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox WHERE outcome = 'CAPTURED'"))
                .isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM payment_operations WHERE operation = 'CAPTURE'"))
                .isEqualTo(1);

        // The journal balances and its postings match the commission split.
        assertThat(countRows("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? "
                + "AND total_debit = total_credit AND total_debit = 1000.00", paymentId)).isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM ledger_entries e JOIN ledger_journals j "
                + "ON e.journal_id = j.id WHERE j.payment_id = ?", paymentId)).isEqualTo(3);
        assertThat(visible(queueUrl) + inFlight(queueUrl)).isZero();
    }

    @Test
    @DisplayName("F: a payment that is not AUTHORIZED is never captured")
    void doesNotCapturePaymentInInvalidState() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = authorizedPaymentFor(tripId);
        // Void it: AUTHORIZED -> VOIDED is legal, capture no longer is.
        assertThat(post("/api/v1/payments/" + paymentId + "/void",
                UUID.randomUUID().toString(), null).getStatusCodeValue()).isEqualTo(200);
        assertThat(status(paymentId)).isEqualTo("VOIDED");

        send(tripCompleted(tripId));
        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("VOIDED");
        assertThat(captureJournals(paymentId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox WHERE outcome LIKE 'NOT_CAPTURABLE%'"))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("G: a duplicate TripCompleted produces no second capture")
    void duplicateDeliveryDoesNotCaptureTwice() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = authorizedPaymentFor(tripId);
        String body = tripCompleted(tripId);
        send(body);
        send(body);

        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("CAPTURED");
        assertThat(captureJournals(paymentId)).isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox")).isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM payment_operations WHERE operation = 'CAPTURE'"))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("H: provider succeeded, application crashed before commit, retry recovers safely")
    void gatewaySucceededButCommitCrashedThenRecovers() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = authorizedPaymentFor(tripId);
        String body = tripCompleted(tripId);
        String providerReference = RequestFingerprint.operationReference(paymentId, "CAPTURE");

        // The consumer's provider call, then the process "dies" before the commit.
        GatewayResult firstCharge = gateway.capture(providerReference, "tok_ok",
                new BigDecimal("1000.00"), "AED");
        assertThat(firstCharge.isApproved()).isTrue();

        // Nothing was persisted: this is the crash window.
        assertThat(status(paymentId)).isEqualTo("AUTHORIZED");
        assertThat(captureJournals(paymentId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox")).isZero();

        send(body);
        consumer.poll();

        // The retry re-used the identical provider reference and the provider
        // replayed its approved result rather than charging again.
        GatewayResult replay = gateway.capture(providerReference, "tok_ok",
                new BigDecimal("1000.00"), "AED");
        assertThat(replay.getProviderTransactionId())
                .isEqualTo(firstCharge.getProviderTransactionId());

        assertThat(status(paymentId)).isEqualTo("CAPTURED");
        assertThat(captureJournals(paymentId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT provider_capture_reference FROM payments WHERE id = ?",
                String.class, paymentId)).isEqualTo(providerReference);
        // One capture journal id recorded on the payment, matching the only journal.
        assertThat(jdbc.queryForObject(
                "SELECT (SELECT capture_journal_id FROM payments WHERE id = ?) = "
                        + "(SELECT id FROM ledger_journals WHERE payment_id = ? AND operation = 'CAPTURE')",
                Boolean.class, paymentId, paymentId)).isTrue();
    }

    @Test
    @DisplayName("I: commit succeeded, delete never happened, redelivery is harmless")
    void commitBeforeDeleteIsAbsorbedOnRedelivery() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = authorizedPaymentFor(tripId);
        String body = tripCompleted(tripId);
        send(body);

        // Receive, commit the work, then "crash" before DeleteMessage.
        List<Message> received = sqs.receiveMessage(ReceiveMessageRequest.builder()
                .queueUrl(queueUrl).maxNumberOfMessages(1)
                .waitTimeSeconds(1).visibilityTimeout(1).build()).messages();
        assertThat(received).hasSize(1);
        EventEnvelope envelope = codec.decode(received.get(0).body());
        String providerReference = RequestFingerprint.operationReference(paymentId, "CAPTURE");
        GatewayResult result = gateway.capture(providerReference, "tok_ok",
                new BigDecimal("1000.00"), "AED");
        assertThat(handler.apply(envelope, paymentId, result, providerReference))
                .isEqualTo(PaymentCaptureHandler.Outcome.CAPTURED);

        // The message comes back and is acknowledged without a second capture.
        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("CAPTURED");
        assertThat(captureJournals(paymentId)).isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox")).isEqualTo(1);
        assertThat(visible(queueUrl) + inFlight(queueUrl)).isZero();
    }

    @Test
    @DisplayName("J: two concurrent deliveries produce one capture and one journal")
    void concurrentDeliveriesCaptureOnce() throws Exception {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = authorizedPaymentFor(tripId);
        String body = tripCompleted(tripId);
        send(body);
        send(body);

        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        Thread first = new Thread(() -> {
            await(start);
            consumer.poll();
        });
        Thread second = new Thread(() -> {
            await(start);
            consumer.poll();
        });
        first.start();
        second.start();
        start.countDown();
        first.join(30_000);
        second.join(30_000);

        assertThat(status(paymentId)).isEqualTo("CAPTURED");
        assertThat(captureJournals(paymentId)).isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ?", paymentId))
                .isEqualTo(1);
        // Both copies carry one event id, so exactly one inbox row exists.
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox")).isEqualTo(1);
    }

    @Test
    @DisplayName("K: a tampered signature is never acknowledged and never captures")
    void invalidSignatureIsRejected() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = authorizedPaymentFor(tripId);
        String tampered = tripCompleted(tripId).replace("\"currency\":\"AED\"", "\"currency\":\"USD\"");
        send(tampered);

        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("AUTHORIZED");
        assertThat(captureJournals(paymentId)).isZero();
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox")).isZero();
        assertThat(visible(queueUrl) + inFlight(queueUrl)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("L: an unauthorized payment leaves the event on the queue instead of capturing")
    void unauthorizedPaymentLeavesEventOnQueue() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = paymentFor(tripId);   // CREATED, not authorized
        send(tripCompleted(tripId));

        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("CREATED");
        assertThat(captureJournals(paymentId)).isZero();
        assertThat(visible(queueUrl) + inFlight(queueUrl)).isGreaterThanOrEqualTo(1);
    }

    private static void await(java.util.concurrent.CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
