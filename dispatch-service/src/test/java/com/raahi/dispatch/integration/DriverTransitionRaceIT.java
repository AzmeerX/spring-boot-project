package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.AssignmentStatus;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.Geohash;
import com.raahi.dispatch.repository.AssignmentRepository;
import com.raahi.dispatch.repository.DriverRepository;
import com.raahi.dispatch.repository.TransitionOutcome;
import com.raahi.dispatch.service.DispatchResult;
import com.raahi.dispatch.service.DispatchService;
import com.raahi.dispatch.service.DriverService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Location updates racing the three lifecycle transitions, in both orders.
 *
 * <p>The interleaving is forced, not simulated by sleep: each test reads the
 * driver and assignment exactly as a lifecycle request would, applies the
 * competing location update through the real {@link DriverService}, and then
 * submits the transition that was planned from the now-stale snapshot through
 * the real repository. That is precisely the window the revision guard exists
 * to close — the service reads, plans, and writes; the test simply holds the
 * snapshot across the competing write instead of hoping for a lucky thread
 * schedule.</p>
 *
 * <p>Every assertion is on persisted DynamoDB state (re-read through the
 * repository) or on the real nearby-search endpoint, never on the response
 * echoing what the caller intended.</p>
 */
class DriverTransitionRaceIT extends AbstractDispatchIT {

    private static final double P1_LAT = 25.080;
    private static final double P1_LON = 55.140;
    private static final double P2_LAT = 24.8607;
    private static final double P2_LON = 67.0011;
    private static final BigDecimal RADIUS = new BigDecimal("5");

    @Autowired
    private DriverService driverService;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private DriverRepository drivers;

    @Autowired
    private AssignmentRepository assignments;

    private String cell(double latitude, double longitude) {
        return Geohash.encode(latitude, longitude, properties.getSearch().getCellPrecision());
    }

    private String availabilityKey(double latitude, double longitude) {
        return Driver.AVAILABLE_PREFIX + cell(latitude, longitude);
    }

    private Set<String> nearbyIds(double latitude, double longitude) {
        ResponseEntity<JsonNode> response = get("/api/v1/drivers/nearby?latitude=" + latitude
                + "&longitude=" + longitude + "&radiusKm=5");
        assertThat(response.getStatusCodeValue()).isEqualTo(200);
        Set<String> ids = new HashSet<>();
        response.getBody().forEach(node -> ids.add(node.get("driverId").asText()));
        return ids;
    }

    /** Registers the driver, assigns the trip and returns the stored driver snapshot. */
    private Driver reserved(UUID tripId, UUID driverId) {
        dispatchService.assign(tripId, GeoPoint.of(P1_LAT, P1_LON), RADIUS);
        Driver stored = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(stored.getStatus()).isEqualTo(DriverStatus.RESERVED);
        return stored;
    }

    private Assignment assignment(UUID tripId) {
        return assignments.findByTripId(tripId).orElseThrow(AssertionError::new);
    }

    /** The timestamp the driver device would report for the move; strictly newer. */
    private Instant after(Driver driver) {
        return driver.getLocationUpdatedAt().plusSeconds(1);
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("location update wins before cancellation: the stale cancel is rejected and the fresh cell survives")
    void locationUpdateWinsBeforeCancellation() {
        UUID driverId = registerAvailableDriver("Race One", P1_LAT, P1_LON);
        UUID tripId = UUID.randomUUID();

        Driver staleDriver = reserved(tripId, driverId);
        Assignment staleAssignment = assignment(tripId);
        long revisionBefore = staleDriver.getRevision();

        // The competing write lands first.
        Driver moved = driverService.updateLocation(driverId, GeoPoint.of(P2_LAT, P2_LON),
                after(staleDriver));
        assertThat(moved.getRevision()).isEqualTo(revisionBefore + 1);

        // The cancellation planned from the old snapshot must not apply.
        Assignment cancelled = staleAssignment.copy();
        cancelled.cancel(Instant.now());
        Driver released = staleDriver.copy();
        released.release(tripId, Instant.now());

        TransitionOutcome outcome =
                assignments.applyTransition(staleAssignment, staleDriver, cancelled, released);

        assertThat(outcome).isEqualTo(TransitionOutcome.DRIVER_CONFLICT);

        Driver persisted = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(persisted.getStatus()).isEqualTo(DriverStatus.RESERVED);
        assertThat(persisted.getActiveTripId()).isEqualTo(tripId);
        assertThat(persisted.getRevision()).isEqualTo(revisionBefore + 1);
        assertThat(persisted.getLatitude()).isEqualByComparingTo(BigDecimal.valueOf(P2_LAT));
        assertThat(persisted.getLongitude()).isEqualByComparingTo(BigDecimal.valueOf(P2_LON));
        assertThat(persisted.getGeoCell()).isEqualTo(cell(P2_LAT, P2_LON));
        assertThat(persisted.availabilityKey()).isNull();

        Assignment persistedAssignment = assignment(tripId);
        assertThat(persistedAssignment.getStatus()).isEqualTo(AssignmentStatus.ASSIGNED);
        assertThat(persistedAssignment.getDriverId()).isEqualTo(driverId);

        // A reserved driver is still not dispatchable anywhere.
        assertThat(nearbyIds(P2_LAT, P2_LON)).doesNotContain(driverId.toString());

        // The real cancellation re-plans from the fresh location.
        DispatchResult result = dispatchService.cancel(tripId);
        assertThat(result.getDriver().getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(result.getDriver().availabilityKey())
                .isEqualTo(availabilityKey(P2_LAT, P2_LON));
        assertThat(result.getAssignment().getStatus()).isEqualTo(AssignmentStatus.CANCELLED);

        Driver releasedDriver = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(releasedDriver.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(releasedDriver.getRevision()).isEqualTo(revisionBefore + 2);
        assertThat(releasedDriver.getGeoCell()).isEqualTo(cell(P2_LAT, P2_LON));
        assertThat(releasedDriver.availabilityKey()).isEqualTo(availabilityKey(P2_LAT, P2_LON));

        // And it is discoverable where it actually is, not where it used to be.
        assertThat(nearbyIds(P2_LAT, P2_LON)).contains(driverId.toString());
        assertThat(nearbyIds(P1_LAT, P1_LON)).doesNotContain(driverId.toString());
    }

    @Test
    @DisplayName("cancellation wins before location update: the stale location write is rejected and the index key survives")
    void cancellationWinsBeforeLocationUpdate() {
        UUID driverId = registerAvailableDriver("Race Two", P1_LAT, P1_LON);
        UUID tripId = UUID.randomUUID();

        Driver staleDriver = reserved(tripId, driverId);
        long revisionBefore = staleDriver.getRevision();

        // The competing transition lands first.
        DispatchResult cancelled = dispatchService.cancel(tripId);
        assertThat(cancelled.getDriver().getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(cancelled.getDriver().getRevision()).isEqualTo(revisionBefore + 1);

        // The location write planned from the old snapshot must not apply. Note
        // what it would have done: the stale snapshot is RESERVED, so its
        // availabilityKey is null and the update carries REMOVE availabilityKey —
        // exactly the write that would make a just-released driver invisible.
        Driver staleMoved = staleDriver.copy();
        Instant reportedAt = after(staleDriver);
        staleMoved.updateLocation(GeoPoint.of(P2_LAT, P2_LON), cell(P2_LAT, P2_LON), reportedAt, reportedAt);

        boolean written = drivers.saveLocation(staleMoved, staleDriver.getRevision());

        assertThat(written).isFalse();

        Driver persisted = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(persisted.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(persisted.getActiveTripId()).isNull();
        assertThat(persisted.getRevision()).isEqualTo(revisionBefore + 1);
        assertThat(persisted.getLatitude()).isEqualByComparingTo(BigDecimal.valueOf(P1_LAT));
        assertThat(persisted.getLongitude()).isEqualByComparingTo(BigDecimal.valueOf(P1_LON));
        assertThat(persisted.getGeoCell()).isEqualTo(cell(P1_LAT, P1_LON));
        assertThat(persisted.availabilityKey()).isEqualTo(availabilityKey(P1_LAT, P1_LON));

        assertThat(assignment(tripId).getStatus()).isEqualTo(AssignmentStatus.CANCELLED);

        // The released driver is still findable where it really is.
        assertThat(nearbyIds(P1_LAT, P1_LON)).contains(driverId.toString());
        assertThat(nearbyIds(P2_LAT, P2_LON)).doesNotContain(driverId.toString());
    }

    @Test
    @DisplayName("location update wins before completion: the stale completion is rejected and the fresh cell survives")
    void locationUpdateWinsBeforeCompletion() {
        UUID driverId = registerAvailableDriver("Race Three", P1_LAT, P1_LON);
        UUID tripId = UUID.randomUUID();

        Driver reserved = reserved(tripId, driverId);
        dispatchService.accept(tripId);
        Driver staleDriver = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(staleDriver.getStatus()).isEqualTo(DriverStatus.ON_TRIP);
        Assignment staleAssignment = assignment(tripId);
        long revisionBefore = staleDriver.getRevision();

        Driver moved = driverService.updateLocation(driverId, GeoPoint.of(P2_LAT, P2_LON),
                after(staleDriver));
        assertThat(moved.getRevision()).isEqualTo(revisionBefore + 1);

        Assignment completed = staleAssignment.copy();
        completed.complete(Instant.now());
        Driver released = staleDriver.copy();
        released.release(tripId, Instant.now());

        TransitionOutcome outcome =
                assignments.applyTransition(staleAssignment, staleDriver, completed, released);

        assertThat(outcome).isEqualTo(TransitionOutcome.DRIVER_CONFLICT);

        Driver persisted = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(persisted.getStatus()).isEqualTo(DriverStatus.ON_TRIP);
        assertThat(persisted.getActiveTripId()).isEqualTo(tripId);
        assertThat(persisted.getRevision()).isEqualTo(revisionBefore + 1);
        assertThat(persisted.getLatitude()).isEqualByComparingTo(BigDecimal.valueOf(P2_LAT));
        assertThat(persisted.getGeoCell()).isEqualTo(cell(P2_LAT, P2_LON));
        assertThat(persisted.availabilityKey()).isNull();

        assertThat(assignment(tripId).getStatus()).isEqualTo(AssignmentStatus.ACCEPTED);
        assertThat(nearbyIds(P2_LAT, P2_LON)).doesNotContain(driverId.toString());

        DispatchResult result = dispatchService.complete(tripId);
        assertThat(result.getAssignment().getStatus()).isEqualTo(AssignmentStatus.COMPLETED);
        assertThat(result.getDriver().getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(result.getDriver().availabilityKey())
                .isEqualTo(availabilityKey(P2_LAT, P2_LON));

        Driver finished = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(finished.getRevision()).isEqualTo(revisionBefore + 2);
        assertThat(finished.availabilityKey()).isEqualTo(availabilityKey(P2_LAT, P2_LON));
        assertThat(nearbyIds(P2_LAT, P2_LON)).contains(driverId.toString());
        assertThat(nearbyIds(P1_LAT, P1_LON)).doesNotContain(driverId.toString());
    }

    @Test
    @DisplayName("completion wins before location update: the stale location write is rejected and the index key survives")
    void completionWinsBeforeLocationUpdate() {
        UUID driverId = registerAvailableDriver("Race Four", P1_LAT, P1_LON);
        UUID tripId = UUID.randomUUID();

        reserved(tripId, driverId);
        dispatchService.accept(tripId);
        Driver staleDriver = drivers.findById(driverId).orElseThrow(AssertionError::new);
        long revisionBefore = staleDriver.getRevision();
        assertThat(staleDriver.getStatus()).isEqualTo(DriverStatus.ON_TRIP);

        DispatchResult completed = dispatchService.complete(tripId);
        assertThat(completed.getAssignment().getStatus()).isEqualTo(AssignmentStatus.COMPLETED);
        assertThat(completed.getDriver().getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(completed.getDriver().getRevision()).isEqualTo(revisionBefore + 1);

        Driver staleMoved = staleDriver.copy();
        Instant reportedAt = after(staleDriver);
        staleMoved.updateLocation(GeoPoint.of(P2_LAT, P2_LON), cell(P2_LAT, P2_LON), reportedAt, reportedAt);

        boolean written = drivers.saveLocation(staleMoved, staleDriver.getRevision());

        assertThat(written).isFalse();

        Driver persisted = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(persisted.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(persisted.getActiveTripId()).isNull();
        assertThat(persisted.getRevision()).isEqualTo(revisionBefore + 1);
        assertThat(persisted.getLatitude()).isEqualByComparingTo(BigDecimal.valueOf(P1_LAT));
        assertThat(persisted.getLongitude()).isEqualByComparingTo(BigDecimal.valueOf(P1_LON));
        assertThat(persisted.getGeoCell()).isEqualTo(cell(P1_LAT, P1_LON));
        assertThat(persisted.availabilityKey()).isEqualTo(availabilityKey(P1_LAT, P1_LON));

        assertThat(assignment(tripId).getStatus()).isEqualTo(AssignmentStatus.COMPLETED);
        assertThat(nearbyIds(P1_LAT, P1_LON)).contains(driverId.toString());
        assertThat(nearbyIds(P2_LAT, P2_LON)).doesNotContain(driverId.toString());
    }

    @Test
    @DisplayName("a stale transition is rejected on every attempt and never partially applies")
    void staleTransitionsAreRejectedOnEveryAttempt() {
        UUID driverId = registerAvailableDriver("Race Five", P1_LAT, P1_LON);
        UUID tripId = UUID.randomUUID();

        Driver staleDriver = reserved(tripId, driverId);
        Assignment staleAssignment = assignment(tripId);
        long revisionBefore = staleDriver.getRevision();

        driverService.updateLocation(driverId, GeoPoint.of(P2_LAT, P2_LON), after(staleDriver));
        long revisionAfterMove = revisionBefore + 1;

        // Three attempts, exactly the service's retry budget: each one carries
        // the original revision and must be refused by DynamoDB.
        for (int attempt = 0; attempt < 3; attempt++) {
            Assignment cancelled = staleAssignment.copy();
            cancelled.cancel(Instant.now());
            Driver released = staleDriver.copy();
            released.release(tripId, Instant.now());

            assertThat(assignments.applyTransition(staleAssignment, staleDriver, cancelled, released))
                    .isEqualTo(TransitionOutcome.DRIVER_CONFLICT);
        }

        Driver persisted = drivers.findById(driverId).orElseThrow(AssertionError::new);
        assertThat(persisted.getStatus()).isEqualTo(DriverStatus.RESERVED);
        assertThat(persisted.getRevision()).isEqualTo(revisionAfterMove);
        assertThat(persisted.getActiveTripId()).isEqualTo(tripId);
        assertThat(persisted.availabilityKey()).isNull();
        assertThat(assignment(tripId).getStatus()).isEqualTo(AssignmentStatus.ASSIGNED);
    }
}
