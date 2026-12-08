package com.raahi.trip.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.raahi.trip.messaging.EventCodec;
import com.raahi.trip.messaging.EventEnvelope;
import com.raahi.trip.messaging.EventTypes;
import com.raahi.trip.messaging.MessagingConfig;
import com.raahi.trip.messaging.MessagingProperties;
import com.raahi.trip.messaging.TripEventConsumer;
import com.raahi.trip.messaging.TripEventHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Trip consumer against real PostgreSQL and ElasticMQ: DriverAssigned and
 * DispatchUnavailable become trip state exactly once, and poison messages are
 * never acknowledged.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "raahi.messaging.publisher-delay-ms=3600000",
        "raahi.messaging.consumer-delay-ms=3600000",
        // The first scheduled fire is immediate by default. These tests drive the
        // consumer explicitly, so the background tick must not drain the queue first.
        "raahi.messaging.publisher-initial-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000",
        "raahi.messaging.visibility-seconds=1"})
class TripEventConsumerIT {

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private EventCodec codec;

    @Autowired
    private MessagingProperties properties;

    @Autowired
    private SqsClient sqs;

    @Autowired
    private TripEventConsumer consumer;

    @Autowired
    private TripEventHandler handler;

    @Autowired
    private ObjectMapper objectMapper;

    private String tripQueueUrl;

    @BeforeEach
    void reset() {
        jdbc.update("DELETE FROM trip_inbox");
        jdbc.update("DELETE FROM trip_outbox");
        jdbc.update("DELETE FROM idempotency_keys");
        jdbc.update("DELETE FROM trips");
        tripQueueUrl = MessagingConfig.queueUrl(properties.getSqsEndpoint(), properties.getTripQueue());
        drain(tripQueueUrl);
        drain(tripQueueUrl + "-dlq");
    }

    private void drain(String queueUrl) {
        // PurgeQueue clears visible *and* in-flight messages in ElasticMQ. Receiving
        // and deleting would miss a message the previous test's consumer still holds
        // under its visibility timeout, and it would surface mid-test.
        sqs.purgeQueue(software.amazon.awssdk.services.sqs.model.PurgeQueueRequest.builder()
                .queueUrl(queueUrl).build());
    }

    private UUID createTrip() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<JsonNode> response = rest.exchange("/api/v1/trips", HttpMethod.POST,
                new HttpEntity<>("{\"riderId\":\"3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11\","
                        + "\"pickupLatitude\":25.080000,\"pickupLongitude\":55.140000,"
                        + "\"dropoffLatitude\":25.253174,\"dropoffLongitude\":55.365673}", headers),
                JsonNode.class);
        assertThat(response.getStatusCodeValue()).isEqualTo(201);
        return UUID.fromString(response.getBody().get("id").asText());
    }

    private String driverAssigned(UUID tripId, UUID driverId) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("driverId", driverId.toString());
        payload.put("assignmentId", tripId.toString());
        payload.put("driverName", "Ayesha Khan");
        payload.put("vehicle", "Toyota Camry (DXB-12345)");
        payload.put("assignmentStatus", "ASSIGNED");
        payload.put("assignedAt", Instant.now().toString());
        EventEnvelope envelope = codec.event(EventTypes.DRIVER_ASSIGNED, tripId, 2,
                tripId.toString(), null, payload, Instant.now());
        return codec.encode(envelope);
    }

    private String dispatchUnavailable(UUID tripId) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("reason", "NO_DRIVER_AVAILABLE");
        payload.put("detail", "No available driver within 5 km");
        payload.put("attemptedDrivers", 0);
        payload.put("occurredAt", Instant.now().toString());
        EventEnvelope envelope = codec.event(EventTypes.DISPATCH_UNAVAILABLE, tripId, 2,
                tripId.toString(), null, payload, Instant.now());
        return codec.encode(envelope);
    }

    private void send(String body) {
        sqs.sendMessage(SendMessageRequest.builder().queueUrl(tripQueueUrl).messageBody(body).build());
    }

    private JsonNode trip(UUID tripId) {
        return rest.getForEntity("/api/v1/trips/" + tripId, JsonNode.class).getBody();
    }

    private int inboxCount() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trip_inbox", Integer.class);
        return count == null ? 0 : count;
    }

    private long queueAttribute(String queueUrl, String attribute) {
        // attributesAsStrings(): attributes() is keyed by the QueueAttributeName
        // enum, so a String lookup silently returns null — every counter would read
        // zero and the assertions would pass or fail for the wrong reason.
        String value = sqs.getQueueAttributes(GetQueueAttributesRequest.builder()
                .queueUrl(queueUrl)
                .attributeNamesWithStrings(attribute)
                .build()).attributesAsStrings().get(attribute);
        return value == null ? 0 : Long.parseLong(value);
    }

    /** Messages available for delivery right now. */
    private long visible(String queueUrl) {
        return queueAttribute(queueUrl, "ApproximateNumberOfMessages");
    }

    /** Messages received but not yet deleted (in flight). */
    private long inFlight(String queueUrl) {
        return queueAttribute(queueUrl, "ApproximateNumberOfMessagesNotVisible");
    }

    /** Receive with an explicit visibility timeout; deliberately never deletes. */
    private List<Message> receiveFor(String queueUrl, int max, int waitSeconds, int visibilitySeconds) {
        return sqs.receiveMessage(ReceiveMessageRequest.builder()
                .queueUrl(queueUrl)
                .maxNumberOfMessages(max)
                .waitTimeSeconds(waitSeconds)
                .visibilityTimeout(visibilitySeconds)
                .build()).messages();
    }

    /**
     * Bounded wait for a message to become visible again after its visibility
     * timeout. Polling with a deadline instead of sleeping a fixed guess keeps the
     * test deterministic on a slow machine and fast on a quick one.
     */
    private void awaitVisible(String queueUrl, long atLeast, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (visible(queueUrl) >= atLeast) {
                return;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for redelivery", interrupted);
            }
        }
        throw new AssertionError("no message became visible on " + queueUrl + " within " + timeoutMs + " ms");
    }

    /** Receives without deleting until the redrive policy parks the message. */
    private void parkInDeadLetterQueue(String queueUrl, String deadLetterUrl) {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if (visible(deadLetterUrl) >= 1) {
                return;
            }
            if (receiveFor(queueUrl, 1, 0, 0).isEmpty()) {
                try {
                    Thread.sleep(20L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("interrupted while redriving", interrupted);
                }
            }
        }
        throw new AssertionError("message was never parked in " + deadLetterUrl);
    }

    private long versionOf(UUID tripId) {
        Long version = jdbc.queryForObject("SELECT version FROM trips WHERE id = ?", Long.class, tripId);
        return version == null ? -1L : version;
    }

    @Test
    @DisplayName("G: DriverAssigned moves the trip through the domain state machine and records the inbox")
    void appliesDriverAssigned() {
        UUID tripId = createTrip();
        UUID driverId = UUID.randomUUID();
        send(driverAssigned(tripId, driverId));

        consumer.poll();

        JsonNode trip = trip(tripId);
        assertThat(trip.get("status").asText()).isEqualTo("DRIVER_ASSIGNED");
        assertThat(trip.get("assignedDriverId").asText()).isEqualTo(driverId.toString());
        assertThat(trip.get("dispatchStatus").asText()).isEqualTo("ASSIGNED");
        assertThat(inboxCount()).isEqualTo(1);
        assertThat(queueAttribute(tripQueueUrl, "ApproximateNumberOfMessages")).isZero();
    }

    @Test
    @DisplayName("J: the same event delivered twice applies once and is acknowledged")
    void duplicateDeliveryIsNoOp() {
        UUID tripId = createTrip();
        String body = driverAssigned(tripId, UUID.randomUUID());
        send(body);
        send(body);

        consumer.poll();

        assertThat(inboxCount()).isEqualTo(1);
        long version = trips(tripId).get("version").asLong();
        assertThat(version).isEqualTo(1);
        assertThat(queueAttribute(tripQueueUrl, "ApproximateNumberOfMessages")).isZero();
    }

    @Test
    @DisplayName("F: DispatchUnavailable is recorded without corrupting the lifecycle")
    void recordsDispatchUnavailable() {
        UUID tripId = createTrip();
        send(dispatchUnavailable(tripId));

        consumer.poll();

        JsonNode trip = trip(tripId);
        assertThat(trip.get("status").asText()).isEqualTo("REQUESTED");
        assertThat(trip.get("dispatchStatus").asText()).isEqualTo("UNAVAILABLE");
        assertThat(trip.get("dispatchFailureReason").asText()).isEqualTo("NO_DRIVER_AVAILABLE");
        assertThat(trip.get("assignedDriverId")).isNull();
        assertThat(inboxCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("H: a stale event for the same aggregate version is ignored, not reapplied")
    void staleAggregateVersionIsIgnored() {
        UUID tripId = createTrip();
        UUID firstDriver = UUID.randomUUID();
        send(driverAssigned(tripId, firstDriver));
        consumer.poll();

        // Different event id, same aggregate version: the inbox uniqueness on
        // (aggregate_id, aggregate_version) rejects it.
        send(driverAssigned(tripId, UUID.randomUUID()));
        consumer.poll();

        assertThat(trip(tripId).get("assignedDriverId").asText()).isEqualTo(firstDriver.toString());
        assertThat(inboxCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("H: a newer version that contradicts the lifecycle is not silently applied")
    void conflictingNewerVersionIsNotApplied() {
        UUID tripId = createTrip();
        UUID driverId = UUID.randomUUID();
        send(driverAssigned(tripId, driverId));
        consumer.poll();

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("driverId", UUID.randomUUID().toString());
        payload.put("assignmentId", tripId.toString());
        payload.put("driverName", "Other");
        payload.put("vehicle", "Other");
        payload.put("assignmentStatus", "ASSIGNED");
        payload.put("assignedAt", Instant.now().toString());
        // A later version claiming a different driver: the trip is already
        // DRIVER_ASSIGNED, so the domain rejects the transition.
        send(codec.encode(codec.event(EventTypes.DRIVER_ASSIGNED, tripId, 3,
                tripId.toString(), null, payload, Instant.now())));

        consumer.poll();

        assertThat(trip(tripId).get("assignedDriverId").asText()).isEqualTo(driverId.toString());
        // Not acknowledged: the message is still on the queue, in flight or visible
        // again after its short visibility timeout. Counting both states keeps the
        // assertion about delivery, not about how long the receive took.
        assertThat(visible(tripQueueUrl) + inFlight(tripQueueUrl)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("I: a tampered signature is never acknowledged")
    void invalidSignatureIsNotAcknowledged() {
        UUID tripId = createTrip();
        String body = driverAssigned(tripId, UUID.randomUUID())
                .replace("\"driverName\":\"Ayesha Khan\"", "\"driverName\":\"Mallory\"");
        send(body);

        consumer.poll();

        assertThat(trip(tripId).get("status").asText()).isEqualTo("REQUESTED");
        assertThat(inboxCount()).isZero();
        // Not acknowledged: the message is still on the queue, in flight or visible
        // again after its short visibility timeout. Counting both states keeps the
        // assertion about delivery, not about how long the receive took.
        assertThat(visible(tripQueueUrl) + inFlight(tripQueueUrl)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("H: an event for an unknown trip is retried, never acknowledged")
    void unknownTripIsRetried() {
        send(driverAssigned(UUID.randomUUID(), UUID.randomUUID()));

        consumer.poll();

        assertThat(inboxCount()).isZero();
        // Not acknowledged: the message is still on the queue, in flight or visible
        // again after its short visibility timeout. Counting both states keeps the
        // assertion about delivery, not about how long the receive took.
        assertThat(visible(tripQueueUrl) + inFlight(tripQueueUrl)).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("I: after two failed receives the poison message is moved to the DLQ")
    void poisonMessageReachesDeadLetterQueue() {
        String queueUrl = tripQueueUrl;
        sqs.sendMessage(SendMessageRequest.builder()
                .queueUrl(queueUrl).messageBody("this is not an event").build());

        // Receive without deleting; visibility 0 makes it immediately available
        // again, and the queue's maxReceiveCount=2 moves it to the DLQ.
        for (int attempt = 0; attempt < 3; attempt++) {
            List<Message> messages = sqs.receiveMessage(ReceiveMessageRequest.builder()
                    .queueUrl(queueUrl).maxNumberOfMessages(1)
                    .waitTimeSeconds(0).visibilityTimeout(0).build()).messages();
            if (messages.isEmpty()) {
                break;
            }
        }

        List<Message> dead = sqs.receiveMessage(ReceiveMessageRequest.builder()
                .queueUrl(queueUrl + "-dlq").maxNumberOfMessages(1)
                .waitTimeSeconds(1).visibilityTimeout(0).build()).messages();
        assertThat(dead).hasSize(1);
        assertThat(dead.get(0).body()).isEqualTo("this is not an event");
    }

    @Test
    @DisplayName("L: a consumer that dies before commit leaves nothing behind and redelivery applies the event")
    void crashBeforeCommitLeavesNoTraceAndRedeliveryApplies() {
        UUID tripId = createTrip();
        UUID driverId = UUID.randomUUID();

        // Correctly signed and correctly shaped, but the payload only blows up
        // inside the handler — after the inbox claim and before the state change.
        // That is precisely the shape of a crash between the first write and the
        // commit, so the whole transaction must roll back.
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("driverId", "not-a-uuid");
        payload.put("assignmentId", tripId.toString());
        payload.put("assignmentStatus", "ASSIGNED");
        payload.put("assignedAt", Instant.now().toString());
        send(codec.encode(codec.event(EventTypes.DRIVER_ASSIGNED, tripId, 2,
                tripId.toString(), null, payload, Instant.now())));

        consumer.poll();

        assertThat(inboxCount()).isZero();
        assertThat(trip(tripId).get("status").asText()).isEqualTo("REQUESTED");
        assertThat(trip(tripId).get("assignedDriverId")).isNull();
        assertThat(visible(tripQueueUrl) + inFlight(tripQueueUrl)).isGreaterThanOrEqualTo(1);

        // The aggregate version is still free because the claim rolled back, so a
        // redelivered valid event for the same version applies exactly once.
        send(driverAssigned(tripId, driverId));
        consumer.poll();

        assertThat(trip(tripId).get("assignedDriverId").asText()).isEqualTo(driverId.toString());
        assertThat(inboxCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("L: a consumer that commits then dies before DeleteMessage is absorbed on redelivery")
    void commitBeforeDeleteIsAbsorbedByRedelivery() {
        UUID tripId = createTrip();
        UUID driverId = UUID.randomUUID();
        send(driverAssigned(tripId, driverId));

        List<Message> received = receiveFor(tripQueueUrl, 1, 0, 1);
        assertThat(received).hasSize(1);
        EventEnvelope envelope = codec.decode(received.get(0).body());
        assertThat(handler.handle(envelope)).isEqualTo(TripEventHandler.Outcome.APPLIED);

        // Crash here: the transaction committed, the message was never deleted.
        long committedVersion = versionOf(tripId);
        assertThat(trip(tripId).get("assignedDriverId").asText()).isEqualTo(driverId.toString());

        awaitVisible(tripQueueUrl, 1, 10_000L);
        consumer.poll();

        // Redelivery is recognised by the inbox: acknowledged, applied nothing twice.
        assertThat(inboxCount()).isEqualTo(1);
        assertThat(versionOf(tripId)).isEqualTo(committedVersion);
        assertThat(trip(tripId).get("assignedDriverId").asText()).isEqualTo(driverId.toString());
        assertThat(visible(tripQueueUrl) + inFlight(tripQueueUrl)).isZero();
    }

    @Test
    @DisplayName("I: an unknown schema version and a malformed payload are never acknowledged")
    void malformedPayloadAndUnknownSchemaAreNeverAcknowledged() {
        UUID tripId = createTrip();

        EventEnvelope unknownSchema = codec.event(EventTypes.DRIVER_ASSIGNED, tripId, 2,
                tripId.toString(), null, objectMapper.createObjectNode(), Instant.now());
        unknownSchema.setSchemaVersion(99);
        send(codec.encode(unknownSchema));

        consumer.poll();

        assertThat(inboxCount()).isZero();
        assertThat(trip(tripId).get("status").asText()).isEqualTo("REQUESTED");
        assertThat(visible(tripQueueUrl) + inFlight(tripQueueUrl)).isGreaterThanOrEqualTo(1);

        // Correct schema, but payload.driverId — required by the contract — is absent.
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        send(codec.encode(codec.event(EventTypes.DRIVER_ASSIGNED, tripId, 2,
                tripId.toString(), null, payload, Instant.now())));

        consumer.poll();

        assertThat(inboxCount()).isZero();
        assertThat(trip(tripId).get("status").asText()).isEqualTo("REQUESTED");
        assertThat(trip(tripId).get("assignedDriverId")).isNull();
    }

    @Test
    @DisplayName("I: a repeatedly failing message is parked in the DLQ byte-for-byte and can be redriven")
    void deadLetteredMessageIsParkedIntactAndCanBeRedriven() {
        UUID tripId = createTrip();
        UUID driverId = UUID.randomUUID();
        UUID unknownTrip = UUID.randomUUID();

        // A validly signed event for an aggregate that does not exist: the handler
        // throws, the message is never acknowledged, and the redrive policy parks it.
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", unknownTrip.toString());
        payload.put("driverId", driverId.toString());
        payload.put("assignmentId", unknownTrip.toString());
        payload.put("assignmentStatus", "ASSIGNED");
        payload.put("assignedAt", Instant.now().toString());
        String orphan = codec.encode(codec.event(EventTypes.DRIVER_ASSIGNED, unknownTrip, 2,
                unknownTrip.toString(), null, payload, Instant.now()));
        send(orphan);

        String deadLetterUrl = tripQueueUrl + "-dlq";
        parkInDeadLetterQueue(tripQueueUrl, deadLetterUrl);

        List<Message> dead = receiveFor(deadLetterUrl, 1, 1, 0);
        assertThat(dead).hasSize(1);
        assertThat(dead.get(0).body()).isEqualTo(orphan);
        assertThat(visible(tripQueueUrl) + inFlight(tripQueueUrl)).isZero();

        // Redrive. ElasticMQ implements the dead-letter *policy* but exposes no
        // redrive API, so the operator action is performed explicitly: the dead
        // message is read, the corrected event is re-signed for the real aggregate
        // and sent back to the source queue, and the DLQ entry is deleted.
        sqs.deleteMessage(DeleteMessageRequest.builder()
                .queueUrl(deadLetterUrl).receiptHandle(dead.get(0).receiptHandle()).build());
        send(driverAssigned(tripId, driverId));

        consumer.poll();

        assertThat(trip(tripId).get("assignedDriverId").asText()).isEqualTo(driverId.toString());
        assertThat(inboxCount()).isEqualTo(1);
        assertThat(visible(deadLetterUrl)).isZero();
    }

    @Test
    @DisplayName("B: AssignmentAccepted starts the ride through both legal transitions")
    void assignmentAcceptedStartsTheRide() {
        UUID tripId = createTrip();
        UUID driverId = UUID.randomUUID();
        send(driverAssigned(tripId, driverId));
        consumer.poll();
        assertThat(trip(tripId).get("status").asText()).isEqualTo("DRIVER_ASSIGNED");

        send(assignmentAccepted(tripId, driverId));
        consumer.poll();

        JsonNode started = trip(tripId);
        assertThat(started.get("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(started.get("assignedDriverId").asText()).isEqualTo(driverId.toString());
        assertThat(inboxCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("C: AssignmentCompleted completes the trip and enqueues exactly one TripCompleted")
    void assignmentCompletedCompletesTripAndEnqueuesPaymentEvent() {
        UUID tripId = startRide(UUID.randomUUID());

        String completed = assignmentCompleted(tripId);
        send(completed);
        consumer.poll();

        JsonNode trip = trip(tripId);
        assertThat(trip.get("status").asText()).isEqualTo("COMPLETED");
        assertThat(trip.get("completedAt")).isNotNull();
        assertThat(inboxCount()).isEqualTo(3);

        // The payment-facing event is written in the same transaction as the trip
        // update, carries the original correlation id, and is signed.
        assertThat(outboxTypeCount(EventTypes.TRIP_COMPLETED)).isEqualTo(1);
        String envelope = jdbc.queryForObject(
                "SELECT envelope FROM trip_outbox WHERE event_type = ?",
                String.class, EventTypes.TRIP_COMPLETED);
        EventEnvelope produced = codec.decode(envelope);
        assertThat(produced.getCorrelationId()).isEqualTo(tripId.toString());
        assertThat(produced.getAggregateId()).isEqualTo(tripId.toString());
        assertThat(produced.getPayload().get("currency").asText()).isEqualTo("AED");
        assertThat(produced.getCausationId()).isNotBlank();

        // A duplicate completion produces no second TripCompleted.
        send(completed);
        consumer.poll();
        assertThat(outboxTypeCount(EventTypes.TRIP_COMPLETED)).isEqualTo(1);
        assertThat(inboxCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("L: a completion that arrives before the ride started is not applied")
    void completionBeforeStartIsRejected() {
        UUID tripId = createTrip();
        UUID driverId = UUID.randomUUID();
        send(driverAssigned(tripId, driverId));
        consumer.poll();
        assertThat(trip(tripId).get("status").asText()).isEqualTo("DRIVER_ASSIGNED");

        // DRIVER_ASSIGNED -> COMPLETED is not a legal transition.
        send(assignmentCompleted(tripId));
        consumer.poll();

        assertThat(trip(tripId).get("status").asText()).isEqualTo("DRIVER_ASSIGNED");
        assertThat(outboxTypeCount(EventTypes.TRIP_COMPLETED)).isZero();
        // Not acknowledged: the message is still on the queue for retry/DLQ.
        assertThat(visible(tripQueueUrl) + inFlight(tripQueueUrl)).isGreaterThanOrEqualTo(1);
    }

    private UUID startRide(UUID driverId) {
        UUID tripId = createTrip();
        send(driverAssigned(tripId, driverId));
        consumer.poll();
        send(assignmentAccepted(tripId, driverId));
        consumer.poll();
        assertThat(trip(tripId).get("status").asText()).isEqualTo("IN_PROGRESS");
        return tripId;
    }

    private String assignmentAccepted(UUID tripId, UUID driverId) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("driverId", driverId.toString());
        payload.put("assignmentId", tripId.toString());
        payload.put("assignmentStatus", "ACCEPTED");
        payload.put("acceptedAt", Instant.now().toString());
        return codec.encode(codec.event(EventTypes.ASSIGNMENT_ACCEPTED, tripId, 3,
                tripId.toString(), null, payload, Instant.now()));
    }

    private String assignmentCompleted(UUID tripId) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("tripId", tripId.toString());
        payload.put("driverId", UUID.randomUUID().toString());
        payload.put("assignmentId", tripId.toString());
        payload.put("assignmentStatus", "COMPLETED");
        payload.put("assignedAt", Instant.now().toString());
        payload.put("completedAt", Instant.now().toString());
        return codec.encode(codec.event(EventTypes.ASSIGNMENT_COMPLETED, tripId, 4,
                tripId.toString(), null, payload, Instant.now()));
    }

    private long outboxTypeCount(String eventType) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM trip_outbox WHERE event_type = ?", Integer.class, eventType);
        return count == null ? 0 : count;
    }

    private JsonNode trips(UUID tripId) {
        Map<String, Object> row = jdbc.queryForMap("SELECT version FROM trips WHERE id = ?", tripId);
        return objectMapper.valueToTree(row);
    }
}
