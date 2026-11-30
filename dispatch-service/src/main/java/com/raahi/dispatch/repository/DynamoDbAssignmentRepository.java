package com.raahi.dispatch.repository;

import com.raahi.dispatch.config.DispatchProperties;
import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.Driver;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.Put;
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

    public DynamoDbAssignmentRepository(DynamoDbClient client, DispatchProperties properties) {
        this.client = client;
        this.assignmentsTable = properties.getDynamoDb().getAssignmentsTable();
        this.driversTable = properties.getDynamoDb().getDriversTable();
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

        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(
                            TransactWriteItem.builder().update(reserveDriver).build(),
                            TransactWriteItem.builder().put(createAssignment).build())
                    .build());
            driver.applyRevision(expectedRevision + 1);
            return ReservationOutcome.RESERVED;
        } catch (TransactionCanceledException cancelled) {
            return classify(cancelled);
        }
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
        Update driverUpdate = driverUpdate(expectedDriver, updatedDriver);
        Update assignmentUpdate = assignmentUpdate(expected, updated);

        try {
            client.transactWriteItems(TransactWriteItemsRequest.builder()
                    .transactItems(
                            TransactWriteItem.builder().update(driverUpdate).build(),
                            TransactWriteItem.builder().update(assignmentUpdate).build())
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
}
