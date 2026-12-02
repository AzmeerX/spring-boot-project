package com.raahi.dispatch.integration;

import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.AssignmentStatus;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.repository.AssignmentRepository;
import com.raahi.dispatch.repository.DriverRepository;
import com.raahi.dispatch.service.CancellationOutcome;
import com.raahi.dispatch.service.DispatchService;
import com.raahi.dispatch.service.DispatchWorkflowOutcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TripCancelled against real DynamoDB Local.
 *
 * <p>Each test asserts the persisted record, not just the returned value: the
 * tombstone, the assignment status, the driver's status/revision/availability
 * key and the inbox row are all read back after the call. A returned
 * {@code RESERVATION_CANCELLED} that left the driver RESERVED would fail here.</p>
 */
class DispatchCancellationIT extends AbstractDispatchIT {

    private static final BigDecimal RADIUS_KM = new BigDecimal("5.00");

    @Autowired
    private DispatchService dispatch;

    @Autowired
    private AssignmentRepository assignments;

    @Autowired
    private DriverRepository drivers;

    @Autowired
    private DynamoDbClient dynamoDb;

    // ------------------------------------------------------------------ helpers

    private Driver reload(UUID driverId) {
        return drivers.findById(driverId).orElseThrow(AssertionError::new);
    }

    private Assignment assignment(UUID tripId) {
        return assignments.findByTripId(tripId).orElse(null);
    }

    /** The availability index entry as DynamoDB actually stores it. */
    private String availabilityKey(UUID driverId) {
        Map<String, AttributeValue> key = new HashMap<>();
        key.put("driverId", AttributeValue.builder().s(driverId.toString()).build());
        Map<String, AttributeValue> item = dynamoDb.getItem(GetItemRequest.builder()
                .tableName(properties.getDynamoDb().getDriversTable())
                .key(key)
                .consistentRead(true)
                .build()).item();
        assertThat(item).as("driver item must exist").isNotEmpty();
        AttributeValue value = item.get("availabilityKey");
        assertThat(value).as("availabilityKey attribute must exist").isNotNull();
        return value.s();
    }

    private DispatchWorkflowOutcome request(UUID tripId, double latitude, double longitude) {
        return dispatch.assignForEvent(tripId, new GeoPoint(BigDecimal.valueOf(latitude),
                BigDecimal.valueOf(longitude)), RADIUS_KM, UUID.randomUUID().toString(),
                null, Instant.now());
    }

    // -------------------------------------------------------------------- tests

    @Test
    @DisplayName("1/6: a cancellation arriving before TripRequested prevents any assignment")
    void cancellationBeforeRequestLeavesTombstone() {
        UUID tripId = UUID.randomUUID();
        String cancelEvent = UUID.randomUUID().toString();

        CancellationOutcome outcome = dispatch.cancelForEvent(tripId, cancelEvent, "rider cancelled");

        assertThat(outcome).isEqualTo(CancellationOutcome.CANCELLED_BEFORE_ASSIGNMENT);
        assertThat(assignments.isCancelled(tripId)).isTrue();
        assertThat(assignments.inboxContains(cancelEvent)).isTrue();
        // No assignment record was invented for a trip that never dispatched.
        assertThat(assignment(tripId)).isNull();

        // The late command finds the tombstone and reserves nothing.
        registerAvailableDriver("late-pickup", 25.20, 55.27);
        DispatchWorkflowOutcome late = request(tripId, 25.08, 55.14);

        assertThat(late).isEqualTo(DispatchWorkflowOutcome.CANCELLED);
        assertThat(assignment(tripId)).isNull();
        assertThat(assignmentCount()).isZero();
    }

    @Test
    @DisplayName("2/7/8/9: a reservation is released atomically — driver, revision, index, inbox")
    void assignedReservationIsReleased() {
        UUID driverId = registerAvailableDriver("release-me", 25.08, 55.14);
        String keyWhileAvailable = availabilityKey(driverId);
        Driver before = reload(driverId);
        long revisionBefore = before.getRevision();

        UUID tripId = UUID.randomUUID();
        assertThat(request(tripId, 25.08, 55.14)).isEqualTo(DispatchWorkflowOutcome.ASSIGNED);

        Driver reserved = reload(driverId);
        assertThat(reserved.getStatus()).isEqualTo(DriverStatus.RESERVED);
        assertThat(reserved.getActiveTripId()).isEqualTo(tripId);

        String cancelEvent = UUID.randomUUID().toString();
        CancellationOutcome outcome = dispatch.cancelForEvent(tripId, cancelEvent, "rider cancelled");

        assertThat(outcome).isEqualTo(CancellationOutcome.RESERVATION_CANCELLED);

        Driver released = reload(driverId);
        assertThat(released.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(released.getActiveTripId()).isNull();
        // reserve and release each bump the revision: two guarded writes happened.
        assertThat(released.getRevision()).isEqualTo(revisionBefore + 2);

        Assignment cancelled = assignment(tripId);
        assertThat(cancelled.getStatus()).isEqualTo(AssignmentStatus.CANCELLED);
        assertThat(cancelled.getCancelledAt()).isNotNull();

        // The geospatial index entry is back to what it was before the reservation,
        // which is what makes the driver discoverable again.
        assertThat(availabilityKey(driverId)).isEqualTo(keyWhileAvailable);

        assertThat(assignments.inboxContains(cancelEvent)).isTrue();
    }

    @Test
    @DisplayName("3: cancellation winning the reservation race leaves no active assignment")
    void cancellationWinsRace() {
        UUID driverId = registerAvailableDriver("race-loser", 25.08, 55.14);
        UUID tripId = UUID.randomUUID();

        // Cancellation is applied first, then the request that was already in
        // flight arrives. This is the deterministic ordering of the race.
        dispatch.cancelForEvent(tripId, UUID.randomUUID().toString(), "rider cancelled");
        DispatchWorkflowOutcome late = request(tripId, 25.08, 55.14);

        assertThat(late).isEqualTo(DispatchWorkflowOutcome.CANCELLED);
        Driver driver = reload(driverId);
        assertThat(driver.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(driver.getActiveTripId()).isNull();
        assertThat(assignment(tripId)).isNull();
    }

    @Test
    @DisplayName("10: an ACCEPTED assignment never releases an occupied driver")
    void acceptedAssignmentIsNotReleased() {
        UUID driverId = registerAvailableDriver("occupied", 25.08, 55.14);
        UUID tripId = UUID.randomUUID();
        request(tripId, 25.08, 55.14);
        post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);

        CancellationOutcome outcome = dispatch.cancelForEvent(tripId,
                UUID.randomUUID().toString(), "rider cancelled");

        assertThat(outcome).isEqualTo(CancellationOutcome.CONFLICT_IN_PROGRESS);

        // The driver is on a ride: status and assignment are untouched.
        Driver driver = reload(driverId);
        assertThat(driver.getStatus()).isEqualTo(DriverStatus.ON_TRIP);
        assertThat(driver.getActiveTripId()).isEqualTo(tripId);
        assertThat(assignment(tripId).getStatus()).isEqualTo(AssignmentStatus.ACCEPTED);

        // The conflict is durable: the deliverable outcome is recorded, so the
        // message can be acknowledged without losing what happened.
        assertThat(assignments.isCancelled(tripId)).isTrue();
    }

    @Test
    @DisplayName("4: cancelling twice after a release is idempotent")
    void duplicateCancellationIsIdempotent() {
        UUID driverId = registerAvailableDriver("twice", 25.08, 55.14);
        UUID tripId = UUID.randomUUID();
        request(tripId, 25.08, 55.14);

        String first = UUID.randomUUID().toString();
        assertThat(dispatch.cancelForEvent(tripId, first, "rider cancelled"))
                .isEqualTo(CancellationOutcome.RESERVATION_CANCELLED);

        long revisionAfterFirst = reload(driverId).getRevision();

        // Same event id again: the inbox absorbs it before any work.
        assertThat(dispatch.cancelForEvent(tripId, first, "rider cancelled"))
                .isEqualTo(CancellationOutcome.ALREADY_RECORDED);

        // A different event id for the same trip: already cancelled.
        assertThat(dispatch.cancelForEvent(tripId, UUID.randomUUID().toString(), "rider cancelled"))
                .isEqualTo(CancellationOutcome.ALREADY_CANCELLED);

        Driver driver = reload(driverId);
        assertThat(driver.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        // Neither duplicate bumped the revision: no second lifecycle write happened.
        assertThat(driver.getRevision()).isEqualTo(revisionAfterFirst);
        assertThat(assignment(tripId).getStatus()).isEqualTo(AssignmentStatus.CANCELLED);
    }

    @Test
    @DisplayName("2: a cancelled trip that never had a reservation cannot gain one later")
    void tombstoneSurvivesANewRequest() {
        UUID tripId = UUID.randomUUID();
        dispatch.cancelForEvent(tripId, UUID.randomUUID().toString(), "rider cancelled");
        registerAvailableDriver("never", 25.08, 55.14);

        // Two retries with fresh event ids: both absorbed by the tombstone.
        assertThat(request(tripId, 25.08, 55.14)).isEqualTo(DispatchWorkflowOutcome.CANCELLED);
        assertThat(request(tripId, 25.08, 55.14)).isEqualTo(DispatchWorkflowOutcome.CANCELLED);

        assertThat(assignment(tripId)).isNull();
        assertThat(assignmentCount()).isZero();
    }
}
