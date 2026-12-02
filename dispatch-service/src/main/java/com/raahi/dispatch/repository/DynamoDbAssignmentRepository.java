package com.raahi.dispatch.repository;

import com.raahi.dispatch.config.DispatchProperties;
import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.service.CancellationOutcome;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItemsRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * DynamoDB implementation of the assignment store.
 *
 * <p>Every state change that touches both a driver and an assignment is a single
 * {@code TransactWriteItems} call. That is what makes dispatch correct under
 * concurrency: DynamoDB evaluates all conditions and applies all writes
 * atomically, so there is no instant at which a driver is RESERVED without an
 * assignment, or an assignment exists without a held driver.</p>
 *
 * <p>Note what is deliberately absent: no locks, no {@code synchronized}, no
 * "check then act" in Java. A Java lock would only serialise one JVM; the
 * conditional writes are enforced by the database and therefore hold across
 * instances.</p>
 */
@Repository
public class DynamoDbAssignmentRepository implements AssignmentRepository {

    private static final String STATUS = "status";
    private static final String TRIP_ID = AssignmentItemMapper.TRIP_ID;
    private static final String DRIVER_ID = AssignmentItemMapper.DRIVER_ID;

    private static final String CONDITIONAL_CHECK_FAILED = "ConditionalCheckFailed";

    private final DynamoDbClient client;
    private final String assignmentsTable;
    private final String driversTable;
    private final String outboxTable;
    private final String inboxTable;
    private final String cancellationsTable;
    private final String incidentsTable;

    public DynamoDbAssignmentRepository(DynamoDbClient client, DispatchProperties properties) {
        this.client = client;
        this.assignmentsTable = properties.getDynamoDb().getAssignmentsTable();
        this.driversTable = properties.getDynamoDb().getDriversTable();
        this.outboxTable = properties.getDynamoDb().getOutboxTable();
        this.inboxTable = properties.getDynamoDb().getInboxTable();
        this.cancellationsTable = properties.getDynamoDb().getCancellationsTable();
        this.incidentsTable = properties.getDynamoDb().getIncidentsTable();
    }

    @Override
    public Optional<Assignment> findByTripId(UUID tripId) {
        GetItemResponse response = client.getItem(GetItemRequest.builder()
                .tableName(assignmentsTable)
                .key(Collections.singletonMap(TRIP_ID, string(tripId.toString())))
                .consistentRead(true)
                .build());
        if (!response.hasItem() || response.item().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(AssignmentItemMapper.fromItem(response.item()));
    }

    @Override
    public ReservationOutcome tryReserve(Assignment assignment, Driver driver) {
        return tryReserve(assignment, driver, null, null);
    }

    @Override
    public ReservationOutcome tryReserve(Assignment assignment,
                                         Driver driver,
                                         String inboxEventId,
                                         OutboxMessage outbox) {
        long expectedRevision = driver.getRevision();
        Map<String, AttributeValue> driverValues = new HashMap<>();
        driverValues.put(":reserved", string("RESERVED"));
        driverValues.put(":available", string("AVAILABLE"));
        driverValues.put(":tripId", string(assignment.getTripId().toString()));
        driverValues.put(":now", string(driver.getUpdatedAt().toString()));
        driverValues.put(":expectedRevision", number(expectedRevision));
        driverValues.put(":newRevision", number(expectedRevision + 1));

        // The driver leaves the availability index in the same write that takes
        // it out of circulation: REMOVE availabilityKey keeps the index sparse.
        // The revision guard makes the write fail if the driver moved or changed
        // between the read that produced this candidate and the reservation.
        Update reserveDriver = Update.builder()
                .tableName(driversTable)
                .key(Collections.singletonMap(DRIVER_ID, string(driver.getDriverId().toString())))
                .updateExpression("SET #s = :reserved, activeTripId = :tripId, updatedAt = :now, "
                        + "#revision = :newRevision REMOVE availabilityKey")
                .conditionExpression("#s = :available AND attribute_not_exists(activeTripId) AND "
                        + RevisionGuard.condition(expectedRevision))
                .expressionAttributeNames(RevisionGuard.names("#s", STATUS))
                .expressionAttributeValues(driverValues)
                .build();

        Put createAssignment = Put.builder()
                .tableName(assignmentsTable)
                .item(AssignmentItemMapper.toItem(assignment))
                .conditionExpression("attribute_not_exists(" + TRIP_ID + ")")
                .build();

        List<TransactWriteItem> items = new ArrayList<>();
        items.add(TransactWriteItem.builder().update(reserveDriver).build());
        items.add(TransactWriteItem.builder().put(createAssignment).build());
        if (inboxEventId != null) {
            items.add(MessagingItems.transactionItem(MessagingItems.inboxPut(
                    inboxTable, inboxEventId, "TripRequested", java.time.Instant.now().toString())));
        }
        if (outbox != null) {
            items.add(MessagingItems.transactionItem(MessagingItems.outboxPut(
                    outboxTable, outbox, outbox.getCreatedAt().getEpochSecond())));
        }

        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(items)
                    .build());
            driver.applyRevision(expectedRevision + 1);
            return ReservationOutcome.RESERVED;
        } catch (TransactionCanceledException cancelled) {
            return classify(cancelled);
        }
    }

    @Override
    public boolean recordUnavailable(String inboxEventId, String eventType, OutboxMessage outbox) {
        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(
                            MessagingItems.transactionItem(MessagingItems.inboxPut(
                                    inboxTable, inboxEventId, eventType,
                                    outbox.getCreatedAt().toString())),
                            MessagingItems.transactionItem(MessagingItems.outboxPut(
                                    outboxTable, outbox, outbox.getCreatedAt().getEpochSecond())))
                    .build());
            return true;
        } catch (TransactionCanceledException cancelled) {
            String inboxCode = codeAt(cancelled.cancellationReasons(), 0);
            if (CONDITIONAL_CHECK_FAILED.equals(inboxCode)) {
                return false;
            }
            throw cancelled;
        }
    }

    @Override
    public boolean recordInbox(String eventId, String eventType) {
        try {
            client.putItem(PutItemRequest.builder()
                    .tableName(inboxTable)
                    .item(MessagingItems.inboxPut(inboxTable, eventId, eventType,
                            java.time.Instant.now().toString()).item())
                    .conditionExpression("attribute_not_exists(eventId)")
                    .build());
            return true;
        } catch (ConditionalCheckFailedException alreadyRecorded) {
            return false;
        }
    }

    @Override
    public boolean inboxContains(String eventId) {
        GetItemResponse response = client.getItem(GetItemRequest.builder()
                .tableName(inboxTable)
                .key(Collections.singletonMap("eventId", MessagingItems.string(eventId)))
                .consistentRead(true)
                .build());
        return response.hasItem() && !response.item().isEmpty();
    }

    /**
     * A transaction is cancelled as a whole; the per-item reasons say which
     * condition failed, which is the difference between "this driver is gone,
     * try the next one" and "this trip is already assigned, replay it".
     */
    private ReservationOutcome classify(TransactionCanceledException cancelled) {
        List<CancellationReason> reasons = cancelled.cancellationReasons() == null
                ? Collections.emptyList()
                : cancelled.cancellationReasons();

        String driverCode = codeAt(reasons, 0);
        String assignmentCode = codeAt(reasons, 1);
        String inboxCode = codeAt(reasons, 2);
        String outboxCode = codeAt(reasons, 3);

        // The inbox condition is checked first: a duplicate event must be
        // acknowledged even if the assignment it would create already exists.
        if (CONDITIONAL_CHECK_FAILED.equals(inboxCode)) {
            return ReservationOutcome.DUPLICATE_EVENT;
        }
        // A conflicting outbox item means the event was already recorded but the
        // assignment was not — an internal inconsistency. Never treat it as
        // "driver taken" and walk on: fail loudly so the message is retried.
        if (CONDITIONAL_CHECK_FAILED.equals(outboxCode)) {
            throw new IllegalStateException(
                    "Outbox event already exists for an assignment that is not committed");
        }

        // If the trip row already exists, that is the more useful answer: the
        // caller can replay the winning assignment instead of hunting drivers.
        if (CONDITIONAL_CHECK_FAILED.equals(assignmentCode)) {
            return ReservationOutcome.TRIP_ALREADY_ASSIGNED;
        }
        if (CONDITIONAL_CHECK_FAILED.equals(driverCode)) {
            return ReservationOutcome.DRIVER_TAKEN;
        }
        return ReservationOutcome.TRANSACTION_CONFLICT;
    }

    private static String codeAt(List<CancellationReason> reasons, int index) {
        return reasons.size() > index && reasons.get(index).code() != null
                ? reasons.get(index).code()
                : "";
    }

    @Override
    public TransitionOutcome applyTransition(Assignment expected,
                                             Driver expectedDriver,
                                             Assignment updated,
                                             Driver updatedDriver) {
        return applyTransition(expected, expectedDriver, updated, updatedDriver, null);
    }

    @Override
    public TransitionOutcome applyTransition(Assignment expected,
                                             Driver expectedDriver,
                                             Assignment updated,
                                             Driver updatedDriver,
                                             OutboxMessage event) {
        Update driverUpdate = driverUpdate(expectedDriver, updatedDriver);
        Update assignmentUpdate = assignmentUpdate(expected, updated);

        List<TransactWriteItem> items = new ArrayList<>();
        items.add(TransactWriteItem.builder().update(driverUpdate).build());
        items.add(TransactWriteItem.builder().update(assignmentUpdate).build());
        if (event != null) {
            items.add(MessagingItems.transactionItem(MessagingItems.outboxPut(
                    outboxTable, event, event.getCreatedAt().getEpochSecond())));
        }

        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(items)
                    .build());
            updatedDriver.applyRevision(expectedDriver.getRevision() + 1);
            return TransitionOutcome.APPLIED;
        } catch (TransactionCanceledException cancelled) {
            // Distinguish "the driver moved / was written first" from "the
            // assignment is no longer in the state we read": the caller retries
            // the former and answers 409 for the latter.
            return classifyTransition(cancelled);
        }
    }

    private TransitionOutcome classifyTransition(TransactionCanceledException cancelled) {
        List<CancellationReason> reasons = cancelled.cancellationReasons() == null
                ? Collections.emptyList()
                : cancelled.cancellationReasons();

        String driverCode = codeAt(reasons, 0);
        String assignmentCode = codeAt(reasons, 1);

        if (CONDITIONAL_CHECK_FAILED.equals(assignmentCode)) {
            return TransitionOutcome.ASSIGNMENT_CONFLICT;
        }
        if (CONDITIONAL_CHECK_FAILED.equals(driverCode)) {
            return TransitionOutcome.DRIVER_CONFLICT;
        }
        return TransitionOutcome.TRANSACTION_CONFLICT;
    }

    private Update driverUpdate(Driver expected, Driver updated) {
        long expectedRevision = expected.getRevision();
        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":status", string(updated.getStatus().name()));
        values.put(":expectedStatus", string(expected.getStatus().name()));
        values.put(":now", string(updated.getUpdatedAt().toString()));
        values.put(":expectedRevision", number(expectedRevision));
        values.put(":newRevision", number(expectedRevision + 1));

        List<String> set = new ArrayList<>();
        set.add("#s = :status");
        set.add("updatedAt = :now");
        set.add("#revision = :newRevision");
        List<String> remove = new ArrayList<>();

        if (updated.getActiveTripId() != null) {
            set.add("activeTripId = :activeTripId");
            values.put(":activeTripId", string(updated.getActiveTripId().toString()));
        } else {
            remove.add("activeTripId");
        }
        if (updated.availabilityKey() != null) {
            set.add("availabilityKey = :availabilityKey");
            values.put(":availabilityKey", string(updated.availabilityKey()));
        } else {
            remove.add("availabilityKey");
        }

        StringBuilder updateExpression = new StringBuilder("SET ").append(String.join(", ", set));
        if (!remove.isEmpty()) {
            updateExpression.append(" REMOVE ").append(String.join(", ", remove));
        }

        StringBuilder condition = new StringBuilder("#s = :expectedStatus");
        if (expected.getActiveTripId() != null) {
            condition.append(" AND activeTripId = :expectedTripId");
            values.put(":expectedTripId", string(expected.getActiveTripId().toString()));
        } else {
            condition.append(" AND attribute_not_exists(activeTripId)");
        }
        // The revision guard is what makes a transition safe against a location
        // update that landed after the caller read the driver: without it, the
        // transition would write availabilityKey / geoCell from its stale
        // snapshot and silently remove a driver that had just moved.
        condition.append(" AND ").append(RevisionGuard.condition(expectedRevision));

        return Update.builder()
                .tableName(driversTable)
                .key(Collections.singletonMap(DRIVER_ID, string(expected.getDriverId().toString())))
                .updateExpression(updateExpression.toString())
                .conditionExpression(condition.toString())
                .expressionAttributeNames(RevisionGuard.names("#s", STATUS))
                .expressionAttributeValues(values)
                .build();
    }

    private Update assignmentUpdate(Assignment expected, Assignment updated) {
        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":status", string(updated.getStatus().name()));
        values.put(":expectedStatus", string(expected.getStatus().name()));
        values.put(":now", string(updated.getUpdatedAt().toString()));

        List<String> set = new ArrayList<>();
        set.add("#s = :status");
        set.add("updatedAt = :now");
        putTimestamp(set, values, "acceptedAt", ":acceptedAt", updated.getAcceptedAt());
        putTimestamp(set, values, "cancelledAt", ":cancelledAt", updated.getCancelledAt());
        putTimestamp(set, values, "completedAt", ":completedAt", updated.getCompletedAt());

        return Update.builder()
                .tableName(assignmentsTable)
                .key(Collections.singletonMap(TRIP_ID, string(expected.getTripId().toString())))
                .updateExpression("SET " + String.join(", ", set))
                .conditionExpression("#s = :expectedStatus")
                .expressionAttributeNames(Collections.singletonMap("#s", STATUS))
                .expressionAttributeValues(values)
                .build();
    }

    private static void putTimestamp(List<String> set,
                                     Map<String, AttributeValue> values,
                                     String attribute,
                                     String placeholder,
                                     Instant value) {
        if (value != null) {
            set.add(attribute + " = " + placeholder);
            values.put(placeholder, string(value.toString()));
        }
    }

    private static AttributeValue string(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue number(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }

    // ------------------------------------------------------------ cancellation

    @Override
    public boolean isCancelled(UUID tripId) {
        GetItemResponse response = client.getItem(GetItemRequest.builder()
                .tableName(cancellationsTable)
                .key(Collections.singletonMap(TRIP_ID, string(tripId.toString())))
                .consistentRead(true)
                .build());
        return response.hasItem() && !response.item().isEmpty();
    }

    @Override
    public TransitionOutcome cancelReservation(Assignment expected,
                                               Driver expectedDriver,
                                               Assignment updated,
                                               Driver updatedDriver,
                                               String inboxEventId,
                                               String eventType) {
        List<TransactWriteItem> items = new ArrayList<>();
        items.add(TransactWriteItem.builder().update(driverUpdate(expectedDriver, updatedDriver)).build());
        items.add(TransactWriteItem.builder().update(assignmentUpdate(expected, updated)).build());
        items.add(MessagingItems.transactionItem(MessagingItems.inboxPut(
                inboxTable, inboxEventId, eventType, Instant.now().toString())));

        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(items)
                    .build());
            // The revision is what makes a concurrent location update and this
            // release mutually exclusive; the caller must see the new value.
            updatedDriver.applyRevision(expectedDriver.getRevision() + 1);
            return TransitionOutcome.APPLIED;
        } catch (TransactionCanceledException cancelled) {
            return classifyTransition(cancelled);
        }
    }

    @Override
    public CancellationOutcome recordCancellation(UUID tripId,
                                                  String inboxEventId,
                                                  String eventType,
                                                  String reason,
                                                  Instant now) {
        return transactCancellation(tripId, inboxEventId, eventType, reason,
                "CANCELLED_BEFORE_ASSIGNMENT", now);
    }

    @Override
    public CancellationOutcome recordCancellationConflict(UUID tripId,
                                                          String inboxEventId,
                                                          String eventType,
                                                          String reason,
                                                          String assignmentStatus,
                                                          Instant now) {
        String outcome = assignmentStatus == null ? "CONFLICT" : "CONFLICT_" + assignmentStatus;
        CancellationOutcome result = transactCancellation(tripId, inboxEventId, eventType, reason,
                outcome, now);
        if (outcome.startsWith("CONFLICT")) {
            // The driver is occupied or the ride is over: nothing was released, so the
            // fact is recorded where an operator can find it instead of only in a log.
            recordIncident(tripId, inboxEventId, outcome, reason, assignmentStatus, now);
        }
        return result;
    }

    /**
     * Incidents are written after the cancellation transaction on purpose: the
     * inbox row already guarantees the event is processed exactly once, and a
     * missing incident row is a missing view, never a missing outcome.
     */
    private void recordIncident(UUID tripId, String eventId, String outcome, String reason,
                                String assignmentStatus, Instant now) {
        Map<String, AttributeValue> item = new java.util.HashMap<>();
        item.put(TRIP_ID, string(tripId.toString()));
        item.put("eventId", string(eventId));
        item.put("outcome", string(outcome));
        item.put("assignmentStatus", string(assignmentStatus == null ? "UNKNOWN" : assignmentStatus));
        if (reason != null) {
            item.put("reason", string(reason));
        }
        item.put("resolved", AttributeValue.builder().bool(false).build());
        item.put("createdAt", string(now.toString()));
        client.putItem(PutItemRequest.builder().tableName(incidentsTable).item(item).build());
    }

    @Override
    public java.util.List<java.util.Map<String, Object>> listIncidents(int limit) {
        ScanResponse response = client.scan(ScanRequest.builder()
                .tableName(incidentsTable)
                .limit(Math.max(1, limit))
                .build());
        java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
        for (Map<String, AttributeValue> item : response.items()) {
            java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("tripId", item.containsKey(TRIP_ID) ? item.get(TRIP_ID).s() : null);
            row.put("eventId", item.containsKey("eventId") ? item.get("eventId").s() : null);
            row.put("outcome", item.containsKey("outcome") ? item.get("outcome").s() : null);
            row.put("assignmentStatus", item.containsKey("assignmentStatus")
                    ? item.get("assignmentStatus").s() : null);
            row.put("reason", item.containsKey("reason") ? item.get("reason").s() : null);
            row.put("createdAt", item.containsKey("createdAt") ? item.get("createdAt").s() : null);
            out.add(row);
        }
        return out;
    }

    /**
     * Tombstone and inbox in one transaction.
     *
     * <p>Both puts are conditional. A duplicate delivery fails the inbox
     * condition, which cancels the whole transaction — so the second copy can
     * never rewrite the recorded outcome, and the caller answers "already
     * recorded" instead of pretending the work happened twice.</p>
     */
    private CancellationOutcome transactCancellation(UUID tripId,
                                                     String inboxEventId,
                                                     String eventType,
                                                     String reason,
                                                     String outcome,
                                                     Instant now) {
        Map<String, AttributeValue> tombstone = new HashMap<>();
        tombstone.put(TRIP_ID, string(tripId.toString()));
        tombstone.put("outcome", string(outcome));
        tombstone.put("eventId", string(inboxEventId));
        tombstone.put("reason", string(reason == null ? "" : reason));
        tombstone.put("recordedAt", string(now.toString()));

        Put putTombstone = Put.builder()
                .tableName(cancellationsTable)
                .item(tombstone)
                .conditionExpression("attribute_not_exists(" + TRIP_ID + ")")
                .build();

        List<TransactWriteItem> items = new ArrayList<>();
        items.add(TransactWriteItem.builder().put(putTombstone).build());
        items.add(MessagingItems.transactionItem(MessagingItems.inboxPut(
                inboxTable, inboxEventId, eventType, now.toString())));

        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(items)
                    .build());
            return "CANCELLED_BEFORE_ASSIGNMENT".equals(outcome)
                    ? CancellationOutcome.CANCELLED_BEFORE_ASSIGNMENT
                    : CancellationOutcome.CONFLICT_IN_PROGRESS;
        } catch (TransactionCanceledException cancelled) {
            // Either the tombstone or the inbox row already exists: this is a
            // duplicate delivery of a cancellation that was already recorded.
            return CancellationOutcome.ALREADY_RECORDED;
        }
    }
}
