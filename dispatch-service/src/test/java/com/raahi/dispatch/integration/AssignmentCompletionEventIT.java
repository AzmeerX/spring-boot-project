package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.raahi.dispatch.messaging.EventCodec;
import com.raahi.dispatch.messaging.EventEnvelope;
import com.raahi.dispatch.messaging.EventTypes;
import com.raahi.dispatch.messaging.MessagingProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Acceptance and completion write their event inside the same DynamoDB
 * transaction as the lifecycle change, exactly once.
 *
 * <p>Real DynamoDB Local, real TransactWriteItems; the assertions read the
 * persisted outbox item and the persisted driver/assignment state.</p>
 */
class AssignmentCompletionEventIT extends AbstractDispatchIT {

    private static final double LAT = 25.08;
    private static final double LON = 55.14;

    @Autowired
    private EventCodec codec;

    @Autowired
    private MessagingProperties messaging;

    private List<Map<String, AttributeValue>> outboxItems() {
        return dynamoDbClient.scan(ScanRequest.builder()
                .tableName(properties.getDynamoDb().getOutboxTable()).build()).items();
    }

    private List<String> outboxTypes() {
        return outboxItems().stream()
                .map(item -> item.get("eventType").s())
                .sorted()
                .collect(Collectors.toList());
    }

    private UUID assignedTrip() {
        registerAvailableDriver("Ayesha Khan", LAT, LON);
        UUID tripId = UUID.randomUUID();
        JsonNode assignment = post("/internal/v1/dispatch/assignments",
                assignmentBody(tripId, LAT, LON, 5.0)).getBody();
        assertThat(assignment).isNotNull();
        assertThat(assignment.get("status").asText()).isEqualTo("ASSIGNED");
        return tripId;
    }

    @Test
    @DisplayName("A: completing an assignment emits exactly one AssignmentCompleted in the same transaction")
    void completionEmitsOneEvent() {
        UUID tripId = assignedTrip();
        UUID driverId = UUID.fromString(
                get("/internal/v1/dispatch/assignments/" + tripId).getBody().get("driverId").asText());

        assertThat(post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null)
                .getStatusCodeValue()).isEqualTo(200);
        // The internal assign API reserves synchronously; only the event-driven path
        // emits DriverAssigned, so acceptance is the first outbox item here.
        assertThat(outboxTypes()).containsExactly(EventTypes.ASSIGNMENT_ACCEPTED);

        int before = outboxItems().size();
        org.springframework.http.ResponseEntity<JsonNode> completedResponse =
                post("/internal/v1/dispatch/assignments/" + tripId + "/complete", null);
        JsonNode completed = completedResponse.getBody();
        assertThat(completed.get("status").asText()).isEqualTo("COMPLETED");
        // M4.4C: the event carries the completing request's correlation id, which
        // the filter echoed on the response; it is no longer the trip id.
        String requestCorrelation = completedResponse.getHeaders().getFirst("X-Correlation-ID");
        assertThat(requestCorrelation).isNotBlank();

        // Exactly one completion event, and the driver returned to AVAILABLE.
        List<Map<String, AttributeValue>> items = outboxItems();
        assertThat(items).hasSize(before + 1);
        assertThat(outboxTypes()).containsOnlyOnce(EventTypes.ASSIGNMENT_COMPLETED);
        assertThat(driver(driverId).get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(assignmentCount()).isEqualTo(1);

        // The envelope is signed and carries the identifiers the Trip and Payment
        // services need, with the completion timestamp actually set.
        Map<String, AttributeValue> item = items.stream()
                .filter(i -> EventTypes.ASSIGNMENT_COMPLETED.equals(i.get("eventType").s()))
                .findFirst().orElseThrow(AssertionError::new);
        EventEnvelope envelope = codec.decode(item.get("envelope").s());
        assertThat(envelope.getEventType()).isEqualTo(EventTypes.ASSIGNMENT_COMPLETED);
        assertThat(envelope.getAggregateId()).isEqualTo(tripId.toString());
        assertThat(envelope.getCorrelationId()).isEqualTo(requestCorrelation);
        assertThat(envelope.getAggregateVersion()).isEqualTo(4);
        assertThat(envelope.getPayload().get("tripId").asText()).isEqualTo(tripId.toString());
        assertThat(envelope.getPayload().get("driverId").asText()).isEqualTo(driverId.toString());
        assertThat(envelope.getPayload().get("completedAt").asText()).isNotBlank();
        assertThat(envelope.getSignature()).hasSize(64);

        // The outbox item is PENDING: it is the relay's job to publish it.
        assertThat(item.get("status").s()).isEqualTo("PENDING");
        assertThat(messaging.getTripQueue()).isEqualTo("raahi-trip-events-test");
    }

    @Test
    @DisplayName("A: accepting emits AssignmentAccepted, and repeating it emits nothing")
    void acceptanceEmitsOneEventAndIsIdempotent() {
        UUID tripId = assignedTrip();

        post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);
        assertThat(outboxTypes()).containsOnlyOnce(EventTypes.ASSIGNMENT_ACCEPTED);

        int afterFirst = outboxItems().size();
        // Repeating an already-applied transition replays rather than re-emitting.
        assertThat(post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null)
                .getStatusCodeValue()).isEqualTo(200);
        assertThat(outboxItems()).hasSize(afterFirst);
    }

    @Test
    @DisplayName("A: a completion that the lifecycle rejects emits no event")
    void illegalCompletionEmitsNoEvent() {
        UUID tripId = assignedTrip();   // ASSIGNED, never accepted

        assertThat(post("/internal/v1/dispatch/assignments/" + tripId + "/complete", null)
                .getStatusCodeValue()).isEqualTo(409);

        assertThat(outboxTypes()).doesNotContain(EventTypes.ASSIGNMENT_COMPLETED);
        assertThat(outboxItems()).isEmpty();   // nothing was emitted for a rejected completion
    }
}
