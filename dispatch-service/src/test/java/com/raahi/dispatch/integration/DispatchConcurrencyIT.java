package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The concurrency guarantees, proved against real DynamoDB Local.
 *
 * <p>Each test releases all requests at the same instant from a latch, so the
 * competition is genuine. Nothing here depends on sleeps or on thread timing:
 * the assertions are about the persisted outcome, which DynamoDB's conditional
 * writes make deterministic regardless of who wins.</p>
 *
 * <p>These tests are the reason the reservation is a transaction and not a
 * read-then-write in Java: a unit test with mocks would pass either way.</p>
 */
class DispatchConcurrencyIT extends AbstractDispatchIT {

    private static final double PICKUP_LAT = 25.08;
    private static final double PICKUP_LON = 55.14;
    private static final int CONCURRENT_REQUESTS = 8;

    private List<ResponseEntity<JsonNode>> runConcurrently(int count,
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

    // ---------------------------------------------------------------------
    // TEST A - competing trips
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("TEST A: eight trips race for one driver - exactly one wins")
    void competingTripsCannotShareOneDriver() throws Exception {
        UUID driverId = registerAvailableDriver("Only Driver", 25.081, 55.14);
        List<UUID> tripIds = new ArrayList<>();
        for (int i = 0; i < CONCURRENT_REQUESTS; i++) {
            tripIds.add(UUID.randomUUID());
        }

        java.util.concurrent.atomic.AtomicInteger index = new java.util.concurrent.atomic.AtomicInteger();
        List<ResponseEntity<JsonNode>> responses = runConcurrently(CONCURRENT_REQUESTS, () -> {
            UUID tripId = tripIds.get(index.getAndIncrement());
            return post("/internal/v1/dispatch/assignments",
                    assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));
        });

        List<ResponseEntity<JsonNode>> winners = new ArrayList<>();
        List<ResponseEntity<JsonNode>> losers = new ArrayList<>();
        for (ResponseEntity<JsonNode> response : responses) {
            if (response.getStatusCode() == HttpStatus.CREATED) {
                winners.add(response);
            } else {
                losers.add(response);
            }
        }

        // Exactly one reservation, everyone else told there is no driver.
        assertThat(winners).as("exactly one trip may reserve the driver").hasSize(1);
        assertThat(losers).hasSize(CONCURRENT_REQUESTS - 1);
        assertThat(losers).allSatisfy(loser -> {
            assertThat(loser.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(loser.getBody().get("code").asText()).isEqualTo("NO_DRIVER_AVAILABLE");
        });

        // Exactly one assignment row, and it belongs to the winner.
        UUID winningTrip = UUID.fromString(winners.get(0).getBody().get("tripId").asText());
        assertThat(assignmentCount()).isEqualTo(1);
        assertThat(get("/internal/v1/dispatch/assignments/" + winningTrip)
                .getBody().get("driverId").asText()).isEqualTo(driverId.toString());

        // The driver is held by the winner and by nobody else.
        JsonNode driver = driver(driverId);
        assertThat(driver.get("status").asText()).isEqualTo("RESERVED");
        assertThat(driver.get("activeTripId").asText()).isEqualTo(winningTrip.toString());
    }

    // ---------------------------------------------------------------------
    // TEST B - duplicate requests for the same trip
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("TEST B: eight duplicate requests produce one assignment")
    void duplicateRequestsProduceOneAssignment() throws Exception {
        UUID driverId = registerAvailableDriver("Only Driver", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();

        List<ResponseEntity<JsonNode>> responses = runConcurrently(CONCURRENT_REQUESTS,
                () -> post("/internal/v1/dispatch/assignments",
                        assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0)));

        int created = 0;
        int replayed = 0;
        Set<String> referencedTrips = new HashSet<>();
        for (ResponseEntity<JsonNode> response : responses) {
            assertThat(response.getStatusCode().is2xxSuccessful())
                    .as("every duplicate must succeed: %s", response.getBody()).isTrue();
            referencedTrips.add(response.getBody().get("tripId").asText());
            if (response.getStatusCode() == HttpStatus.CREATED) {
                created++;
            } else {
                replayed++;
                assertThat(response.getHeaders().getFirst("X-Assignment-Replayed")).isEqualTo("true");
            }
        }

        assertThat(created).as("only one request creates the assignment").isEqualTo(1);
        assertThat(replayed).isEqualTo(CONCURRENT_REQUESTS - 1);
        assertThat(referencedTrips).containsExactly(tripId.toString());

        assertThat(assignmentCount()).isEqualTo(1);
        JsonNode driver = driver(driverId);
        assertThat(driver.get("status").asText()).isEqualTo("RESERVED");
        assertThat(driver.get("activeTripId").asText()).isEqualTo(tripId.toString());
    }

    // ---------------------------------------------------------------------
    // Independent reservations
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("two drivers and two competing trips both succeed, on different drivers")
    void independentReservationsBothSucceed() throws Exception {
        UUID firstDriver = registerAvailableDriver("First", 25.081, 55.14);
        UUID secondDriver = registerAvailableDriver("Second", 25.083, 55.14);
        UUID firstTrip = UUID.randomUUID();
        UUID secondTrip = UUID.randomUUID();

        List<UUID> trips = new ArrayList<>();
        trips.add(firstTrip);
        trips.add(secondTrip);
        java.util.concurrent.atomic.AtomicInteger index = new java.util.concurrent.atomic.AtomicInteger();

        List<ResponseEntity<JsonNode>> responses = runConcurrently(2, () -> {
            UUID tripId = trips.get(index.getAndIncrement());
            return post("/internal/v1/dispatch/assignments",
                    assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));
        });

        assertThat(responses).allSatisfy(response ->
                assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED));

        Set<String> drivers = new HashSet<>();
        for (ResponseEntity<JsonNode> response : responses) {
            drivers.add(response.getBody().get("driverId").asText());
        }

        assertThat(drivers).as("each trip gets its own driver")
                .containsExactlyInAnyOrder(firstDriver.toString(), secondDriver.toString());
        assertThat(assignmentCount()).isEqualTo(2);
        assertThat(driver(firstDriver).get("status").asText()).isEqualTo("RESERVED");
        assertThat(driver(secondDriver).get("status").asText()).isEqualTo("RESERVED");
    }

    @Test
    @DisplayName("a driver released by a cancellation is immediately reusable")
    void releasedDriverCanBeReservedAgain() {
        UUID driverId = registerAvailableDriver("Only Driver", 25.081, 55.14);
        UUID firstTrip = UUID.randomUUID();
        UUID secondTrip = UUID.randomUUID();

        assertThat(post("/internal/v1/dispatch/assignments",
                assignmentBody(firstTrip, PICKUP_LAT, PICKUP_LON, 5.0)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(post("/internal/v1/dispatch/assignments/" + firstTrip + "/cancel", null).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> second = post("/internal/v1/dispatch/assignments",
                assignmentBody(secondTrip, PICKUP_LAT, PICKUP_LON, 5.0));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getBody().get("driverId").asText()).isEqualTo(driverId.toString());
        assertThat(driver(driverId).get("activeTripId").asText()).isEqualTo(secondTrip.toString());
        assertThat(assignmentCount()).isEqualTo(2);
    }
}
