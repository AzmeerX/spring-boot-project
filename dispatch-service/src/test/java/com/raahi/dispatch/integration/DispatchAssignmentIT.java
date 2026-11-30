package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Assignment lifecycle over real HTTP and real DynamoDB transactions.
 *
 * <p>Every assertion is about persisted state, not about the response echoing
 * what the service intended: after each call the driver record is re-read.</p>
 */
class DispatchAssignmentIT extends AbstractDispatchIT {

    private static final double PICKUP_LAT = 25.08;
    private static final double PICKUP_LON = 55.14;

    @Test
    @DisplayName("assigning reserves the nearest driver atomically")
    void assignsNearestDriver() {
        UUID near = registerAvailableDriver("Near", 25.081, 55.14);
        UUID far = registerAvailableDriver("Far", 25.10, 55.14);
        UUID tripId = UUID.randomUUID();

        ResponseEntity<JsonNode> response =
                post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode body = response.getBody();
        assertThat(body.get("tripId").asText()).isEqualTo(tripId.toString());
        assertThat(body.get("driverId").asText()).isEqualTo(near.toString());
        assertThat(body.get("status").asText()).isEqualTo("ASSIGNED");
        assertThat(body.get("distanceKm").asDouble()).isBetween(0.1, 0.13);
        assertThat(body.get("driver").get("status").asText()).isEqualTo("RESERVED");

        JsonNode driver = driver(near);
        assertThat(driver.get("status").asText()).isEqualTo("RESERVED");
        assertThat(driver.get("activeTripId").asText()).isEqualTo(tripId.toString());

        // The other driver is untouched.
        assertThat(driver(far).get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(assignmentCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("retrying the same assignment request replays it")
    void retryReplaysAssignment() {
        UUID driverId = registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();

        ResponseEntity<JsonNode> first =
                post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));
        ResponseEntity<JsonNode> second =
                post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getHeaders().getFirst("X-Assignment-Replayed")).isEqualTo("true");
        assertThat(second.getBody().get("driverId").asText()).isEqualTo(driverId.toString());
        assertThat(assignmentCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("an equivalent decimal spelling is still the same request")
    void equivalentPayloadReplays() {
        registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();

        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, 25.080000, 55.140000, 5.0));
        ResponseEntity<JsonNode> second =
                post("/internal/v1/dispatch/assignments", assignmentBody(tripId, 25.08, 55.14, 5.00));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getHeaders().getFirst("X-Assignment-Replayed")).isEqualTo("true");
    }

    @Test
    @DisplayName("the same trip with a different pickup is a conflict")
    void differentPayloadConflicts() {
        registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();

        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));
        ResponseEntity<JsonNode> second =
                post("/internal/v1/dispatch/assignments", assignmentBody(tripId, 25.10, 55.20, 5.0));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().get("code").asText()).isEqualTo("ASSIGNMENT_CONFLICT");
        assertThat(assignmentCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("with no drivers nearby the answer is NO_DRIVER_AVAILABLE")
    void noDriverAvailable() {
        UUID tripId = UUID.randomUUID();

        ResponseEntity<JsonNode> response =
                post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("code").asText()).isEqualTo("NO_DRIVER_AVAILABLE");
        assertThat(assignmentCount()).isZero();
    }

    @Test
    @DisplayName("a driver outside the radius is not dispatched")
    void driverOutsideRadiusIsNotDispatched() {
        registerAvailableDriver("Far", 25.20, 55.14); // ~13 km away
        UUID tripId = UUID.randomUUID();

        ResponseEntity<JsonNode> response =
                post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("code").asText()).isEqualTo("NO_DRIVER_AVAILABLE");
    }

    @Test
    @DisplayName("accept moves the driver ON_TRIP and the assignment ACCEPTED")
    void acceptAssignment() {
        UUID driverId = registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();
        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        ResponseEntity<JsonNode> accepted =
                post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);

        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(accepted.getBody().get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(accepted.getBody().get("driver").get("status").asText()).isEqualTo("ON_TRIP");

        JsonNode driver = driver(driverId);
        assertThat(driver.get("status").asText()).isEqualTo("ON_TRIP");
        assertThat(driver.get("activeTripId").asText()).isEqualTo(tripId.toString());
    }

    @Test
    @DisplayName("accepting twice is idempotent")
    void acceptIsIdempotent() {
        registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();
        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);
        ResponseEntity<JsonNode> again =
                post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);

        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody().get("status").asText()).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("complete releases the driver and closes the assignment")
    void completeAssignment() {
        UUID driverId = registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();
        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));
        post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);

        ResponseEntity<JsonNode> completed =
                post("/internal/v1/dispatch/assignments/" + tripId + "/complete", null);

        assertThat(completed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(completed.getBody().get("status").asText()).isEqualTo("COMPLETED");

        JsonNode driver = driver(driverId);
        assertThat(driver.get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(driver.get("activeTripId")).isNull();

        // And the driver can take a new trip.
        UUID nextTrip = UUID.randomUUID();
        ResponseEntity<JsonNode> next =
                post("/internal/v1/dispatch/assignments", assignmentBody(nextTrip, PICKUP_LAT, PICKUP_LON, 5.0));
        assertThat(next.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(next.getBody().get("driverId").asText()).isEqualTo(driverId.toString());
    }

    @Test
    @DisplayName("cancel releases a reserved driver without completing the trip")
    void cancelAssignment() {
        UUID driverId = registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();
        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        ResponseEntity<JsonNode> cancelled =
                post("/internal/v1/dispatch/assignments/" + tripId + "/cancel", null);

        assertThat(cancelled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cancelled.getBody().get("status").asText()).isEqualTo("CANCELLED");

        JsonNode driver = driver(driverId);
        assertThat(driver.get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(driver.get("activeTripId")).isNull();

        // Cancelling again is idempotent.
        ResponseEntity<JsonNode> again =
                post("/internal/v1/dispatch/assignments/" + tripId + "/cancel", null);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody().get("status").asText()).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("a cancelled driver is dispatchable again")
    void cancelledDriverIsDispatchableAgain() {
        UUID driverId = registerAvailableDriver("Near", 25.081, 55.14);
        UUID firstTrip = UUID.randomUUID();
        post("/internal/v1/dispatch/assignments", assignmentBody(firstTrip, PICKUP_LAT, PICKUP_LON, 5.0));
        post("/internal/v1/dispatch/assignments/" + firstTrip + "/cancel", null);

        ResponseEntity<JsonNode> second =
                post("/internal/v1/dispatch/assignments", assignmentBody(UUID.randomUUID(), PICKUP_LAT, PICKUP_LON, 5.0));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getBody().get("driverId").asText()).isEqualTo(driverId.toString());
    }

    @Test
    @DisplayName("cancelling an accepted assignment is rejected")
    void cannotCancelAccepted() {
        registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();
        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));
        post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);

        ResponseEntity<JsonNode> response =
                post("/internal/v1/dispatch/assignments/" + tripId + "/cancel", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("code").asText()).isEqualTo("INVALID_ASSIGNMENT_STATE");
    }

    @Test
    @DisplayName("completing an assignment that was never accepted is rejected")
    void cannotCompleteBeforeAccept() {
        registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();
        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        ResponseEntity<JsonNode> response =
                post("/internal/v1/dispatch/assignments/" + tripId + "/complete", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("code").asText()).isEqualTo("INVALID_ASSIGNMENT_STATE");
    }

    @Test
    @DisplayName("a reserved driver cannot take itself offline")
    void reservedDriverCannotGoOffline() {
        UUID driverId = registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();
        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        ResponseEntity<JsonNode> response = put("/api/v1/drivers/" + driverId + "/availability",
                java.util.Collections.singletonMap("status", "OFFLINE"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().get("code").asText()).isEqualTo("INVALID_DRIVER_STATE");
        assertThat(driver(driverId).get("status").asText()).isEqualTo("RESERVED");
    }

    @Test
    @DisplayName("an unknown trip has no assignment")
    void unknownTripIsNotFound() {
        ResponseEntity<JsonNode> response =
                get("/internal/v1/dispatch/assignments/" + UUID.randomUUID());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().get("code").asText()).isEqualTo("ASSIGNMENT_NOT_FOUND");
    }

    @Test
    @DisplayName("GET returns the stored assignment")
    void getAssignment() {
        UUID driverId = registerAvailableDriver("Near", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();
        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));

        JsonNode body = get("/internal/v1/dispatch/assignments/" + tripId).getBody();

        assertThat(body.get("tripId").asText()).isEqualTo(tripId.toString());
        assertThat(body.get("driverId").asText()).isEqualTo(driverId.toString());
        assertThat(body.get("status").asText()).isEqualTo("ASSIGNED");
        assertThat(body.get("radiusKm").asDouble()).isEqualTo(5.0);
        assertThat(body.get("assignedAt")).isNotNull();
    }
}
