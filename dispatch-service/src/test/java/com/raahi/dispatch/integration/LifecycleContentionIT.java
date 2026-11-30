package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.AssignmentStatus;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.repository.AssignmentRepository;
import com.raahi.dispatch.repository.DriverRepository;
import com.raahi.dispatch.repository.TransitionOutcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lifecycle contention over real HTTP and real DynamoDB Local.
 *
 * <p>Requests are released together from a latch, so the competition is real,
 * but every assertion is about the persisted outcome rather than about who won:
 * mutual exclusion, exactly one revision increment, and no partially applied
 * transition. Nothing here depends on thread timing or sleeps.</p>
 */
class LifecycleContentionIT extends AbstractDispatchIT {

    private static final double LAT = 25.08;
    private static final double LON = 55.14;

    @Autowired
    private DriverRepository drivers;

    @Autowired
    private AssignmentRepository assignments;

    private List<ResponseEntity<JsonNode>> together(int count,
                                                    Callable<ResponseEntity<JsonNode>> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CountDownLatch ready = new CountDownLatch(count);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("start gate never opened");
                    }
                    return task.call();
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<ResponseEntity<JsonNode>> responses = new ArrayList<>();
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    /** Registers a driver and reserves it for a fresh trip; returns the trip id. */
    private UUID assignedTrip(String driverName) {
        UUID driverId = registerAvailableDriver(driverName, LAT, LON);
        UUID tripId = UUID.randomUUID();
        ResponseEntity<JsonNode> assigned =
                post("/internal/v1/dispatch/assignments", assignmentBody(tripId, LAT, LON, 5.0));
        assertThat(assigned.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(assigned.getBody().get("driverId").asText()).isEqualTo(driverId.toString());
        return tripId;
    }

    private Assignment assignment(UUID tripId) {
        return assignments.findByTripId(tripId).orElseThrow(AssertionError::new);
    }

    private Driver storedDriver(UUID tripId) {
        return drivers.findById(assignment(tripId).getDriverId()).orElseThrow(AssertionError::new);
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("accept racing cancel: exactly one transition wins, the other is 409")
    void acceptRacingCancel() throws Exception {
        UUID tripId = assignedTrip("Contention A");
        UUID driverId = assignment(tripId).getDriverId();
        AtomicInteger slot = new AtomicInteger();

        List<ResponseEntity<JsonNode>> responses = together(2, () ->
                slot.getAndIncrement() == 0
                        ? post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null)
                        : post("/internal/v1/dispatch/assignments/" + tripId + "/cancel", null));

        ResponseEntity<JsonNode> winner = null;
        ResponseEntity<JsonNode> loser = null;
        for (ResponseEntity<JsonNode> response : responses) {
            if (response.getStatusCode() == HttpStatus.OK) {
                assertThat(winner).as("exactly one mutually exclusive transition may apply").isNull();
                winner = response;
            } else {
                assertThat(loser).as("only one request may lose").isNull();
                loser = response;
            }
        }
        assertThat(winner).isNotNull();
        assertThat(loser.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(loser.getBody().get("code").asText()).isEqualTo("INVALID_ASSIGNMENT_STATE");

        String winningStatus = winner.getBody().get("status").asText();
        Assignment persisted = assignment(tripId);
        Driver driver = storedDriver(tripId);

        assertThat(persisted.getStatus().name()).isEqualTo(winningStatus);
        if (AssignmentStatus.ACCEPTED.name().equals(winningStatus)) {
            assertThat(driver.getStatus()).isEqualTo(DriverStatus.ON_TRIP);
            assertThat(driver.getActiveTripId()).isEqualTo(tripId);
        } else {
            assertThat(winningStatus).isEqualTo(AssignmentStatus.CANCELLED.name());
            assertThat(driver.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
            assertThat(driver.getActiveTripId()).isNull();
            assertThat(driver.availabilityKey())
                    .isEqualTo(Driver.AVAILABLE_PREFIX + driver.getGeoCell());
        }
        // Registration 0 -> reservation 1 -> exactly one lifecycle write -> 2.
        assertThat(driver.getRevision()).isEqualTo(2L);
        assertThat(driverId).isNotNull();
        assertThat(assignmentCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("two simultaneous accepts: both succeed with one write and one revision increment")
    void concurrentAccepts() throws Exception {
        UUID tripId = assignedTrip("Contention B");

        List<ResponseEntity<JsonNode>> responses = together(2,
                () -> post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null));

        assertThat(responses).allSatisfy(response -> {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().get("status").asText()).isEqualTo("ACCEPTED");
        });

        Assignment persisted = assignment(tripId);
        Driver driver = storedDriver(tripId);
        assertThat(persisted.getStatus()).isEqualTo(AssignmentStatus.ACCEPTED);
        assertThat(driver.getStatus()).isEqualTo(DriverStatus.ON_TRIP);
        assertThat(driver.getRevision()).as("the replay must not write the driver again").isEqualTo(2L);
        assertThat(assignmentCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("repeated completion requests: all succeed, one transition, one revision increment")
    void repeatedCompletions() throws Exception {
        UUID tripId = assignedTrip("Contention C");
        post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);

        List<ResponseEntity<JsonNode>> responses = together(4,
                () -> post("/internal/v1/dispatch/assignments/" + tripId + "/complete", null));

        assertThat(responses).allSatisfy(response -> {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().get("status").asText()).isEqualTo("COMPLETED");
        });

        Assignment persisted = assignment(tripId);
        Driver driver = storedDriver(tripId);
        assertThat(persisted.getStatus()).isEqualTo(AssignmentStatus.COMPLETED);
        assertThat(driver.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(driver.getActiveTripId()).isNull();
        // Registration 0 -> reservation 1 -> accept 2 -> completion 3, however
        // many replays raced.
        assertThat(driver.getRevision()).isEqualTo(3L);
        assertThat(driver.availabilityKey())
                .isEqualTo(Driver.AVAILABLE_PREFIX + driver.getGeoCell());
    }

    @Test
    @DisplayName("a stale accept snapshot is refused after the transition already applied")
    void staleTransitionIsRefusedAfterApply() {
        UUID tripId = assignedTrip("Contention D");
        Assignment before = assignment(tripId);
        Driver beforeDriver = storedDriver(tripId);

        post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);

        Driver afterAccept = drivers.findById(beforeDriver.getDriverId()).orElseThrow(AssertionError::new);
        assertThat(afterAccept.getRevision()).isEqualTo(beforeDriver.getRevision() + 1);

        Assignment staleAssignment = before.copy();
        staleAssignment.accept(Instant.now());
        Driver staleDriver = beforeDriver.copy();
        staleDriver.acceptTrip(Instant.now());

        TransitionOutcome outcome =
                assignments.applyTransition(before, beforeDriver, staleAssignment, staleDriver);

        // Both items moved, and classification reports the assignment first:
        // the transition is refused as a whole, which is what matters. The
        // driver-only half of the guard is isolated by DriverTransitionRaceIT,
        // where the assignment is untouched and the outcome is DRIVER_CONFLICT.
        assertThat(outcome).isEqualTo(TransitionOutcome.ASSIGNMENT_CONFLICT);
        Driver persisted = drivers.findById(beforeDriver.getDriverId()).orElseThrow(AssertionError::new);
        assertThat(persisted.getStatus()).isEqualTo(DriverStatus.ON_TRIP);
        assertThat(persisted.getRevision()).isEqualTo(afterAccept.getRevision());
        assertThat(assignment(tripId).getStatus()).isEqualTo(AssignmentStatus.ACCEPTED);
    }
}
