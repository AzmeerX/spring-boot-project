package com.raahi.payment.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.raahi.payment.auth.InternalRequestSigner;
import com.raahi.payment.gateway.LocalFakePaymentGateway;
import com.raahi.payment.messaging.EventCodec;
import com.raahi.payment.messaging.EventEnvelope;
import com.raahi.payment.messaging.EventTypes;
import com.raahi.payment.messaging.MessagingConfig;
import com.raahi.payment.messaging.MessagingProperties;
import com.raahi.payment.messaging.PaymentEventConsumer;
import com.raahi.payment.messaging.PaymentTripCancellations;
import com.raahi.payment.service.RequestFingerprint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.DefaultResponseErrorHandler;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.PurgeQueueRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Operator tooling against real PostgreSQL and ElasticMQ.
 *
 * <p>Every operator call is signed exactly like a service call, because /ops is
 * an internal surface. The tests assert the durable effects — payment state, the
 * audit trail, queue contents — not just the HTTP status.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000",
        "raahi.messaging.visibility-seconds=1",
        "raahi.payment.gateway.failure-injection-enabled=true",
        "raahi.ops.reconcile-initial-delay-ms=3600000",
        "raahi.internal-auth.secret=payment-integration-test-signing-secret-01"})
class PaymentOpsIT extends AbstractPaymentIT {

    private static final String SECRET = "payment-integration-test-signing-secret-01";
    private static final String ACTOR = "ops.test";

    @LocalServerPort
    private int port;

    @Autowired
    private SqsClient sqs;

    @Autowired
    private MessagingProperties messaging;

    @Autowired
    private EventCodec codec;

    @Autowired
    private PaymentEventConsumer consumer;

    @Autowired
    private PaymentTripCancellations cancellations;

    @Autowired
    private LocalFakePaymentGateway gateway;

    @Autowired
    private ObjectMapper mapper;

    private final TestRestTemplate raw = new TestRestTemplate();
    private final InternalRequestSigner signer = new InternalRequestSigner(SECRET);
    private String queueUrl;

    PaymentOpsIT() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setOutputStreaming(false);
        raw.getRestTemplate().setRequestFactory(factory);
        raw.getRestTemplate().setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) {
                return false;
            }
        });
    }

    @BeforeEach
    void resetQueue() {
        queueUrl = MessagingConfig.queueUrl(messaging.getSqsEndpoint(), messaging.getPaymentQueue());
        sqs.purgeQueue(PurgeQueueRequest.builder().queueUrl(queueUrl).build());
        sqs.purgeQueue(PurgeQueueRequest.builder().queueUrl(queueUrl + "-dlq").build());
    }

    // ------------------------------------------------------------------ helpers

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private ResponseEntity<JsonNode> call(HttpMethod method, String path, String body,
                                          boolean signed, String actor) {
        HttpHeaders headers = new HttpHeaders();
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        if (actor != null) {
            headers.set("X-Raahi-Actor", actor);
        }
        if (signed) {
            long timestamp = Instant.now().getEpochSecond();
            String nonce = UUID.randomUUID().toString();
            byte[] bytes = body == null ? new byte[0]
                    : body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            headers.set(InternalRequestSigner.HEADER_TIMESTAMP, Long.toString(timestamp));
            headers.set(InternalRequestSigner.HEADER_NONCE, nonce);
            headers.set(InternalRequestSigner.HEADER_SIGNATURE,
                    signer.sign(method.name(), path, timestamp, nonce, bytes));
        }
        return raw.exchange(url(path), method, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private String tripCancelled(UUID tripId) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("status", "CANCELLED");
        payload.put("reason", "rider cancelled");
        payload.put("cancelledAt", Instant.now().toString());
        EventEnvelope envelope = codec.event(EventTypes.TRIP_CANCELLED, tripId, 6,
                tripId.toString(), null, payload, Instant.now());
        return codec.encode(envelope);
    }

    private String status(UUID paymentId) {
        return jdbc.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId);
    }

    private int auditRows(String action, String subject) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ops_audit WHERE action = ? AND subject = ?",
                Integer.class, action, subject);
        return count == null ? 0 : count;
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

    /** Creates an AUTHORIZED payment whose cancellation was refused by the provider. */
    private UUID declinedVoidConflict(UUID tripId) {
        UUID paymentId = UUID.fromString(post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody().get("id").asText());
        authorize(paymentId, "tok_ok", UUID.randomUUID().toString());

        gateway.armVoidDecline(RequestFingerprint.operationReference(paymentId, "VOID"));
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl)
                .messageBody(tripCancelled(tripId)).build());
        consumer.poll();
        return paymentId;
    }

    // -------------------------------------------------------------------- tests

    @Test
    @DisplayName("operator endpoints reject unsigned callers")
    void opsRequiresSignature() {
        ResponseEntity<JsonNode> response = call(HttpMethod.GET, "/ops/v1/payments/conflicts",
                null, false, ACTOR);

        assertThat(response.getStatusCodeValue()).isEqualTo(401);
        assertThat(response.getBody().path("code").asText()).isEqualTo("MISSING_INTERNAL_SIGNATURE");
    }

    @Test
    @DisplayName("a declined void is visible as a conflict and disappears once reconciled")
    void conflictIsListedThenReconciled() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = declinedVoidConflict(tripId);

        ResponseEntity<JsonNode> listed = call(HttpMethod.GET, "/ops/v1/payments/conflicts",
                null, true, null);
        assertThat(listed.getStatusCodeValue()).isEqualTo(200);
        assertThat(listed.getBody().path("unresolved").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(listed.getBody().path("conflicts").toString()).contains(tripId.toString());

        // The provider now approves: the same reference is retried, and the payment
        // moves AUTHORIZED -> VOIDED without creating a second operation.
        gateway.clearArmedVoids();
        ResponseEntity<JsonNode> reconciled = call(HttpMethod.POST,
                "/ops/v1/payments/" + paymentId + "/reconcile", "{}", true, ACTOR);

        assertThat(reconciled.getStatusCodeValue()).isEqualTo(200);
        assertThat(status(paymentId)).isEqualTo("VOIDED");
        assertThat(cancellations.outcomeOf(tripId)).isEqualTo("VOID_DECLINED");
        assertThat(auditRows("RECONCILE_VOIDED", paymentId.toString())).isEqualTo(1);

        ResponseEntity<JsonNode> after = call(HttpMethod.GET, "/ops/v1/payments/conflicts",
                null, true, null);
        assertThat(after.getBody().path("conflicts").toString()).doesNotContain(tripId.toString());
    }

    @Test
    @DisplayName("two operators reconciling at once void exactly once")
    void concurrentReconcileAppliesOnce() throws Exception {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = declinedVoidConflict(tripId);
        gateway.clearArmedVoids();

        String reference = RequestFingerprint.operationReference(paymentId, "VOID");
        int attemptsBefore = gateway.attempts(reference);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call(HttpMethod.POST, "/ops/v1/payments/" + paymentId + "/reconcile",
                            "{}", true, ACTOR).getStatusCodeValue();
                }));
            }
            start.countDown();
            for (Future<Integer> future : futures) {
                assertThat(future.get(30, TimeUnit.SECONDS)).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(status(paymentId)).isEqualTo("VOIDED");
        // One claim won, so the provider was called once more — not twice.
        assertThat(gateway.attempts(reference)).isEqualTo(attemptsBefore + 1);
        assertThat(auditRows("RECONCILE_VOIDED", paymentId.toString())).isEqualTo(1);
        // The loser either fails to claim (already resolved) or reads the new state and
        // refuses; both are "did not act", and exactly one must be recorded.
        int noOps = auditRows("RECONCILE_SKIPPED", paymentId.toString())
                + auditRows("RECONCILE_REFUSED", paymentId.toString())
                + auditRows("RECONCILE_SUPERSEDED", paymentId.toString());
        assertThat(noOps).isEqualTo(1);
    }

    @Test
    @DisplayName("an externally confirmed void is recorded, never inferred")
    void externalResolutionIsAudited() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = declinedVoidConflict(tripId);

        ResponseEntity<JsonNode> response = call(HttpMethod.POST,
                "/ops/v1/payments/" + paymentId + "/resolution",
                "{\"resolution\":\"VOIDED_EXTERNALLY\",\"note\":\"provider dashboard shows VOIDED\"}",
                true, ACTOR);

        assertThat(response.getStatusCodeValue()).isEqualTo(200);
        assertThat(status(paymentId)).isEqualTo("VOIDED");
        assertThat(auditRows("RESOLVE_EXTERNAL", paymentId.toString())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT resolution FROM payment_trip_cancellations "
                + "WHERE trip_id = ?", String.class, tripId)).isEqualTo("VOIDED_EXTERNALLY");
    }

    @Test
    @DisplayName("captured money can only be referred to the refund workflow")
    void capturedMoneyIsNeverReversedByAnOperator() {
        UUID tripId = UUID.randomUUID();
        UUID paymentId = UUID.fromString(post("/api/v1/payments", UUID.randomUUID().toString(),
                createBody(tripId, "1000.00", "AED")).getBody().get("id").asText());
        authorize(paymentId, "tok_ok", UUID.randomUUID().toString());
        post("/api/v1/payments/" + paymentId + "/capture", UUID.randomUUID().toString(), null);
        assertThat(status(paymentId)).isEqualTo("CAPTURED");

        // Void attempt is refused: it is not ours to unwind.
        ResponseEntity<JsonNode> voidAttempt = call(HttpMethod.POST,
                "/ops/v1/payments/" + paymentId + "/resolution",
                "{\"resolution\":\"VOIDED_EXTERNALLY\"}", true, ACTOR);
        assertThat(voidAttempt.getStatusCodeValue()).isEqualTo(409);
        assertThat(status(paymentId)).isEqualTo("CAPTURED");

        // Referring it to the refund workflow is allowed and changes no money.
        ResponseEntity<JsonNode> referral = call(HttpMethod.POST,
                "/ops/v1/payments/" + paymentId + "/resolution",
                "{\"resolution\":\"REFUND_REQUIRED\",\"note\":\"customer called\"}", true, ACTOR);
        assertThat(referral.getStatusCodeValue()).isEqualTo(200);
        assertThat(status(paymentId)).isEqualTo("CAPTURED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ledger_journals WHERE payment_id = ? "
                + "AND operation = 'REFUND'", Integer.class, paymentId)).isZero();
    }

    @Test
    @DisplayName("the DLQ can be inspected and replayed without losing evidence")
    void dlqInspectAndReplay() {
        // A valid message that dead-lettered (bad signature is covered elsewhere).
        UUID tripId = UUID.randomUUID();
        String valid = tripCancelled(tripId);
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl + "-dlq")
                .messageBody(valid).build());

        ResponseEntity<JsonNode> inspected = call(HttpMethod.GET,
                "/ops/v1/messaging/dlq?max=5", null, true, null);
        assertThat(inspected.getStatusCodeValue()).isEqualTo(200);
        JsonNode messages = inspected.getBody().path("messages");
        assertThat(messages.size()).isEqualTo(1);
        assertThat(messages.get(0).path("signatureValid").asBoolean()).isTrue();
        assertThat(messages.get(0).path("eventType").asText()).isEqualTo("TripCancelled");

        ResponseEntity<JsonNode> replay = call(HttpMethod.POST,
                "/ops/v1/messaging/dlq/replay?max=5", null, true, ACTOR);
        assertThat(replay.getStatusCodeValue()).isEqualTo(200);
        assertThat(replay.getBody().path("replayed").asInt()).isEqualTo(1);

        // Republished byte-for-byte onto the source queue, DLQ copy removed.
        assertThat(queueTotal(queueUrl)).isEqualTo(1);
        assertThat(queueTotal(queueUrl + "-dlq")).isZero();
        assertThat(auditRows("DLQ_REPLAY", messages.get(0).path("messageId").asText())).isEqualTo(1);

        // The event still carries its identity, so the consumer applies it normally.
        consumer.poll();
        assertThat(cancellations.exists(tripId)).isTrue();
    }
}
