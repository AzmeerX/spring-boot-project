package com.raahi.payment.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.raahi.payment.messaging.EventCodec;
import com.raahi.payment.messaging.EventEnvelope;
import com.raahi.payment.messaging.EventTypes;
import com.raahi.payment.messaging.MessagingConfig;
import com.raahi.payment.messaging.MessagingProperties;
import com.raahi.payment.messaging.PaymentEventConsumer;
import com.raahi.payment.messaging.PaymentTripCancellations;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CountDownLatch;
import com.raahi.payment.service.RequestFingerprint;
import com.raahi.payment.gateway.PaymentGateway;
import com.raahi.payment.gateway.GatewayResult;
import com.raahi.payment.gateway.LocalFakePaymentGateway;
import org.springframework.boot.test.context.SpringBootTest;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.PurgeQueueRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TripCancelled at the payment boundary: the guard blocks later money, and the
 * existing lifecycle decides what a cancellation may do to a payment that
 * already exists.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000",
        "raahi.messaging.visibility-seconds=1",
        // Test-only: lets a test arm a provider refusal for one void. The default in
        // application.yml is false, so a deployed service can never be armed.
        "raahi.payment.gateway.failure-injection-enabled=true"})
class PaymentCancellationIT extends AbstractPaymentIT {

    @Autowired
    private SqsClient sqs;

    @Autowired
    private MessagingProperties messaging;

    @Autowired
    private EventCodec codec;

    @Autowired
    private PaymentEventConsumer consumer;

    @Autowired
    private LocalFakePaymentGateway gateway;

    @Autowired
    private PaymentTripCancellations cancellations;

    @Autowired
    private ObjectMapper mapper;

    private String queueUrl;

    @BeforeEach
    void resetQueue() {
        queueUrl = MessagingConfig.queueUrl(messaging.getSqsEndpoint(), messaging.getPaymentQueue());
        sqs.purgeQueue(PurgeQueueRequest.builder().queueUrl(queueUrl).build());
        sqs.purgeQueue(PurgeQueueRequest.builder().queueUrl(queueUrl + "-dlq").build());
    }

    // ------------------------------------------------------------------ helpers

    private String tripCancelled(UUID tripId) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("status", "CANCELLED");
        payload.put("reason", "Rider changed plans");
        payload.put("cancelledAt", Instant.now().toString());
        EventEnvelope envelope = codec.event(EventTypes.TRIP_CANCELLED, tripId, 6,
                tripId.toString(), null, payload, Instant.now());
        return codec.encode(envelope);
    }

    private void send(String body) {
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl).messageBody(body).build());
    }

    private String status(UUID paymentId) {
        return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId);
    }

    private int countRows(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private long queueTotal(String url) {
        String visible = sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                .queueUrl(url).attributeNamesWithStrings("ApproximateNumberOfMessages").build())
                .attributesAsStrings().get("ApproximateNumberOfMessages");
        String inflight = sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                .queueUrl(url).attributeNamesWithStrings("ApproximateNumberOfMessagesNotVisible").build())
                .attributesAsStrings().get("ApproximateNumberOfMessagesNotVisible");
        return Long.parseLong(visible) + Long.parseLong(inflight);
    }

    // -------------------------------------------------------------------- tests

    @Test
    @DisplayName("1: a cancellation before the payment exists still writes the guard")
    void cancellationBeforePaymentIsPersisted() {
        UUID tripId = UUID.randomUUID();
        send(tripCancelled(tripId));

        consumer.poll();

        assertThat(cancellations.exists(tripId)).isTrue();
        assertThat(cancellations.outcomeOf(tripId)).isEqualTo("NO_PAYMENT");
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox")).isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM payments")).isZero();
        assertThat(queueTotal(queueUrl)).isZero();
    }

    @Test
    @DisplayName("2/3: neither creation nor authorization can bypass the guard")
    void guardBlocksCreateAndAuthorize() {
        UUID tripId = UUID.randomUUID();
        send(tripCancelled(tripId));
        consumer.poll();

        // Creation is refused: the ride is over, no money may be taken for it.
        assertThat(post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getStatusCodeValue()).isEqualTo(409);
        assertThat(countRows("SELECT COUNT(*) FROM payments WHERE trip_id = ?", tripId)).isZero();
    }

    @Test
    @DisplayName("3: authorization of an existing payment is refused after cancellation")
    void guardBlocksAuthorization() {
        UUID tripId = UUID.randomUUID();
        JsonNode created = post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody();
        UUID paymentId = UUID.fromString(created.get("id").asText());

        send(tripCancelled(tripId));
        consumer.poll();

        // CREATED -> FAILED: the payment is terminal before anyone authorizes it.
        assertThat(status(paymentId)).isEqualTo("FAILED");
        assertThat(authorize(paymentId, "tok_ok", UUID.randomUUID().toString()).getStatusCodeValue())
                .isEqualTo(409);
        assertThat(status(paymentId)).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("4: CREATED transitions to FAILED, with the cancellation recorded")
    void createdPaymentFails() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = UUID.fromString(post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody().get("id").asText());

        send(tripCancelled(tripId));
        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT failure_code FROM payments WHERE id = ?",
                String.class, paymentId)).isEqualTo("TRIP_CANCELLED");
        assertThat(cancellations.outcomeOf(tripId)).isEqualTo("PAYMENT_FAILED");
        assertThat(countRows("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ?", paymentId))
                .isZero();
    }

    @Test
    @DisplayName("5/6: AUTHORIZED is voided once, and a duplicate does not void again")
    void authorizedPaymentIsVoidedOnce() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = UUID.fromString(post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody().get("id").asText());
        assertThat(authorize(paymentId, "tok_ok", UUID.randomUUID().toString()).getStatusCodeValue())
                .isEqualTo(200);
        assertThat(status(paymentId)).isEqualTo("AUTHORIZED");

        String body = tripCancelled(tripId);
        send(body);
        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("VOIDED");
        assertThat(cancellations.outcomeOf(tripId)).isEqualTo("VOIDED");
        assertThat(countRows("SELECT COUNT(*) FROM payment_operations WHERE operation = 'VOID'"))
                .isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ?", paymentId))
                .isZero();

        // Duplicate delivery: acknowledged, no second void, no second operation.
        send(body);
        consumer.poll();
        assertThat(status(paymentId)).isEqualTo("VOIDED");
        assertThat(countRows("SELECT COUNT(*) FROM payment_operations WHERE operation = 'VOID'"))
                .isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox")).isEqualTo(1);
        assertThat(queueTotal(queueUrl)).isZero();
    }

    @Test
    @DisplayName("8: a captured payment produces a durable conflict and is not reversed")
    void capturedPaymentProducesConflict() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = UUID.fromString(post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody().get("id").asText());
        authorize(paymentId, "tok_ok", UUID.randomUUID().toString());
        post("/api/v1/payments/" + paymentId + "/capture", UUID.randomUUID().toString(), null);
        assertThat(status(paymentId)).isEqualTo("CAPTURED");

        send(tripCancelled(tripId));
        consumer.poll();

        // Money already moved: the payment stays CAPTURED and a conflict is recorded
        // so an operator uses the refund workflow instead.
        assertThat(status(paymentId)).isEqualTo("CAPTURED");
        assertThat(cancellations.outcomeOf(tripId)).isEqualTo("CONFLICT_CAPTURED");
        assertThat(countRows("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? "
                + "AND operation = 'CAPTURE'", paymentId)).isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? "
                + "AND operation = 'REFUND'", paymentId)).isZero();
    }

    @Test
    @DisplayName("12: a tampered cancellation is never acknowledged and never writes a guard")
    void invalidSignatureIsRejected() {
        UUID tripId = UUID.randomUUID();
        String tampered = tripCancelled(tripId)
                .replace("\"reason\":\"Rider changed plans\"", "\"reason\":\"Mallory\"");
        send(tampered);

        consumer.poll();

        assertThat(cancellations.exists(tripId)).isFalse();
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox")).isZero();
        assertThat(queueTotal(queueUrl)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("5: a provider void whose commit was lost replays instead of voiding twice")
    void gatewayVoidReplaysAfterCrashBeforeCommit() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = UUID.fromString(post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody().get("id").asText());
        authorize(paymentId, "tok_ok", UUID.randomUUID().toString());

        String reference = RequestFingerprint.operationReference(paymentId, "VOID");

        // The provider processed the void and the service died before its COMMIT.
        // This is the crash window: the money is released at the provider but no
        // row in our database knows it yet.
        GatewayResult first = gateway.voidAuthorization(reference);
        assertThat(first.isApproved()).isTrue();
        assertThat(status(paymentId)).isEqualTo("AUTHORIZED");

        // Recovery: the message is redelivered and the consumer voids again, with
        // the same reference. The provider must replay, not void a second time.
        send(tripCancelled(tripId));
        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("VOIDED");
        assertThat(countRows("SELECT COUNT(*) FROM payment_operations WHERE operation = 'VOID'"))
                .isEqualTo(1);

        GatewayResult replay = gateway.voidAuthorization(reference);
        assertThat(replay.isApproved()).isTrue();
        assertThat(replay.getProviderTransactionId())
                .as("same reference must replay the original provider operation")
                .isEqualTo(first.getProviderTransactionId());
    }

    @Test
    @DisplayName("6: authorization racing cancellation never ends AUTHORIZED and never captures")
    void authorizationRacingCancellation() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int iteration = 0; iteration < 8; iteration++) {
                UUID tripId = UUID.randomUUID();
                UUID paymentId = UUID.fromString(post("/api/v1/payments", UUID.randomUUID().toString(),
                        createBody(tripId, "1000.00", "AED")).getBody().get("id").asText());

                String body = tripCancelled(tripId);
                CountDownLatch start = new CountDownLatch(1);

                Future<Integer> authorization = pool.submit(() -> {
                    start.await();
                    return authorize(paymentId, "tok_ok", UUID.randomUUID().toString())
                            .getStatusCodeValue();
                });
                Future<?> cancellation = pool.submit(() -> {
                    start.await();
                    send(body);
                    consumer.poll();
                    return null;
                });

                start.countDown();
                int authorizeStatus = authorization.get(30, TimeUnit.SECONDS);
                cancellation.get(30, TimeUnit.SECONDS);

                // A second poll in case the message landed after the first loop ran.
                consumer.poll();

                String finalStatus = status(paymentId);
                assertThat(authorizeStatus).isIn(200, 409);
                // Either the cancellation won (authorization refused) or the
                // authorization won and was then voided. AUTHORIZED must not survive,
                // because a later capture would charge a cancelled ride.
                assertThat(finalStatus)
                        .as("iteration %d left the payment %s", iteration, finalStatus)
                        .isIn("VOIDED", "FAILED");

                assertThat(countRows("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ?",
                        paymentId)).isZero();
                assertThat(countRows("SELECT COUNT(*) FROM payment_operations "
                        + "WHERE payment_id = ? AND operation = 'VOID'", paymentId))
                        .isLessThanOrEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("void declined: durable outcome, payment stays AUTHORIZED, retries do not loop")
    void declinedVoidIsRecordedAndBlocksAuthorization() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = UUID.fromString(post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody().get("id").asText());
        authorize(paymentId, "tok_ok", UUID.randomUUID().toString());

        String reference = RequestFingerprint.operationReference(paymentId, "VOID");
        gateway.armVoidDecline(reference);
        try {
            String body = tripCancelled(tripId);
            send(body);
            consumer.poll();

            // The refusal is recorded as the outcome. The consumer did not assume the
            // void worked, and did not leave the message cycling either: a declined
            // void is a permanent answer, not a transient error.
            assertThat(cancellations.outcomeOf(tripId)).isEqualTo("VOID_DECLINED");
            assertThat(gateway.attempts(reference)).isEqualTo(1);
            assertThat(queueTotal(queueUrl)).isZero();

            // The HTTP view agrees: the funds are still held and cannot be spent.
            JsonNode afterDecline = get("/api/v1/payments/" + paymentId).getBody();
            assertThat(afterDecline.get("status").asText()).isEqualTo("AUTHORIZED");
            assertThat(afterDecline.path("capturedAmount").asDouble(0.0)).isZero();
            assertThat(authorize(paymentId, "tok_ok", UUID.randomUUID().toString())
                    .getStatusCodeValue())
                    .as("the guard blocks further authorization even though the void failed")
                    .isEqualTo(409);
            assertThat(status(paymentId)).isEqualTo("AUTHORIZED");

            // Redelivery of the same event: the inbox absorbs it, so the provider is
            // never asked to void a second time.
            send(body);
            consumer.poll();
            assertThat(gateway.attempts(reference)).isEqualTo(1);
            assertThat(status(paymentId)).isEqualTo("AUTHORIZED");
            assertThat(countRows("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ?",
                    paymentId)).isZero();
        } finally {
            gateway.clearArmedVoids();
        }
    }

    @Test
    @DisplayName("13: a commit whose acknowledgement is lost is harmless on redelivery")
    void commitBeforeDeleteIsAbsorbedOnRedelivery() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = UUID.fromString(post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody().get("id").asText());
        authorize(paymentId, "tok_ok", UUID.randomUUID().toString());

        // A crash between COMMIT and DeleteMessage leaves exactly this state: the
        // work is durable and the same body is delivered again. Replaying the body
        // is therefore the honest simulation of the lost-acknowledgement window,
        // without depending on a visibility timeout firing mid-test.
        String body = tripCancelled(tripId);
        send(body);
        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("VOIDED");
        assertThat(countRows("SELECT COUNT(*) FROM payment_operations WHERE operation = 'VOID'"))
                .isEqualTo(1);

        send(body);
        consumer.poll();

        assertThat(status(paymentId)).isEqualTo("VOIDED");
        assertThat(countRows("SELECT COUNT(*) FROM payment_operations WHERE operation = 'VOID'"))
                .isEqualTo(1);
        assertThat(countRows("SELECT COUNT(*) FROM payment_event_inbox")).isEqualTo(1);
        assertThat(queueTotal(queueUrl)).isZero();
    }
}
