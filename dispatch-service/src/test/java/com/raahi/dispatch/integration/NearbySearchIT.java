package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Geospatial search against real DynamoDB Local: the GSI query narrows the
 * candidates, Haversine decides the answer.
 *
 * <p>Drivers are placed at known offsets from the pickup point so the expected
 * ordering and the radius behaviour are arithmetic, not guesses.</p>
 */
class NearbySearchIT extends AbstractDispatchIT {

    private static final double PICKUP_LAT = 25.08;
    private static final double PICKUP_LON = 55.14;

    private ResponseEntity<JsonNode> nearby(String latitude, String longitude, String radiusKm) {
        String path = "/api/v1/drivers/nearby?latitude=" + latitude + "&longitude=" + longitude
                + (radiusKm == null ? "" : "&radiusKm=" + radiusKm);
        return get(path);
    }

    @Test
    @DisplayName("returns available drivers sorted by real distance")
    void returnsSortedByDistance() {
        UUID near = registerAvailableDriver("Near", 25.081, 55.14);     // ~0.11 km
        UUID middle = registerAvailableDriver("Middle", 25.09, 55.14);  // ~1.11 km
        UUID far = registerAvailableDriver("Far", 25.18, 55.14);        // ~11.1 km

        ResponseEntity<JsonNode> response = nearby("25.08", "55.14", "5");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = response.getBody();
        assertThat(body).hasSize(2);
        assertThat(body.get(0).get("driverId").asText()).isEqualTo(near.toString());
        assertThat(body.get(1).get("driverId").asText()).isEqualTo(middle.toString());
        assertThat(body.get(0).get("distanceKm").asDouble())
                .isLessThan(body.get(1).get("distanceKm").asDouble());
        assertThat(body.get(0).get("distanceKm").asDouble()).isBetween(0.1, 0.13);
        assertThat(body).noneMatch(node -> node.get("driverId").asText().equals(far.toString()));
    }

    @Test
    @DisplayName("a driver outside the radius is never returned, even in the same cell")
    void respectsRadiusStrictly() {
        UUID near = registerAvailableDriver("Near", 25.081, 55.14);     // ~0.11 km
        registerAvailableDriver("Middle", 25.09, 55.14);               // ~1.11 km

        JsonNode body = nearby("25.08", "55.14", "0.5").getBody();

        assertThat(body).hasSize(1);
        assertThat(body.get(0).get("driverId").asText()).isEqualTo(near.toString());
        assertThat(body.get(0).get("distanceKm").asDouble()).isLessThanOrEqualTo(0.5);
    }

    @Test
    @DisplayName("the boundary is inclusive: a driver just inside the radius is kept")
    void radiusBoundaryIsInclusive() {
        // 0.0089 degrees of latitude is ~0.99 km; a 1 km radius must still see it.
        UUID driver = registerAvailableDriver("Just Inside", PICKUP_LAT + 0.0089, PICKUP_LON);

        JsonNode body = nearby("25.08", "55.14", "1").getBody();

        assertThat(body).hasSize(1);
        assertThat(body.get(0).get("driverId").asText()).isEqualTo(driver.toString());
        assertThat(body.get(0).get("distanceKm").asDouble()).isLessThanOrEqualTo(1.0);
    }

    @Test
    @DisplayName("offline drivers are excluded")
    void excludesOfflineDrivers() {
        UUID driverId = registerAvailableDriver("Offline", 25.081, 55.14);
        put("/api/v1/drivers/" + driverId + "/availability",
                java.util.Collections.singletonMap("status", "OFFLINE"));

        assertThat(nearby("25.08", "55.14", "5").getBody()).isEmpty();
    }

    @Test
    @DisplayName("reserved and on-trip drivers are excluded")
    void excludesEngagedDrivers() {
        UUID driverId = registerAvailableDriver("Reserved", 25.081, 55.14);
        UUID tripId = UUID.randomUUID();

        ResponseEntity<JsonNode> assignment =
                post("/internal/v1/dispatch/assignments", assignmentBody(tripId, PICKUP_LAT, PICKUP_LON, 5.0));
        assertThat(assignment.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(assignment.getBody().get("driverId").asText()).isEqualTo(driverId.toString());

        assertThat(nearby("25.08", "55.14", "5").getBody()).isEmpty();

        // Still excluded once the driver has accepted the trip.
        post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);

        assertThat(nearby("25.08", "55.14", "5").getBody()).isEmpty();
    }

    @Test
    @DisplayName("a stale position is not used for search")
    void excludesStalePositions() {
        UUID fresh = registerAvailableDriver("Fresh", 25.081, 55.14);

        // The stale report has to be the driver's *first* position: a timestamp
        // older than the stored one is ignored by the out-of-order rule, so
        // reporting it after a fresh fix would leave a fresh position behind.
        // Register offline, report an hour-old fix, then go online: the driver
        // exists and is available, but its position is too old to dispatch on.
        ResponseEntity<JsonNode> registered =
                post("/api/v1/drivers", driverBody("Stale", null, null, "OFFLINE"));
        assertThat(registered.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID driverId = UUID.fromString(registered.getBody().get("driverId").asText());

        ResponseEntity<JsonNode> reported = put("/api/v1/drivers/" + driverId + "/location",
                locationBody(25.0815, 55.14, java.time.Instant.now().minusSeconds(3600).toString()));
        assertThat(reported.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> online = put("/api/v1/drivers/" + driverId + "/availability",
                java.util.Collections.singletonMap("status", "AVAILABLE"));
        assertThat(online.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode body = nearby("25.08", "55.14", "5").getBody();

        assertThat(body).hasSize(1);
        assertThat(body.get(0).get("driverId").asText()).isEqualTo(fresh.toString());
    }

    @Test
    @DisplayName("a driver without a position is never returned")
    void excludesDriversWithoutPosition() {
        post("/api/v1/drivers", driverBody("No Position", null, null, null));

        assertThat(nearby("25.08", "55.14", "5").getBody()).isEmpty();
    }

    @Test
    @DisplayName("a radius above the configured maximum is rejected")
    void rejectsRadiusAboveMaximum() {
        ResponseEntity<JsonNode> response = nearby("25.08", "55.14", "50");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        assertThat(response.getBody().get("message").asText()).contains("must not exceed");
    }

    @Test
    @DisplayName("invalid coordinates and a missing radius param are validated")
    void validatesParameters() {
        assertThat(nearby("91", "55.14", "5").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/api/v1/drivers/nearby?latitude=25.08").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<JsonNode> defaultRadius = nearby("25.08", "55.14", null);
        assertThat(defaultRadius.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("equal distances are ordered by driver id")
    void tieBreaksById() {
        UUID first = registerAvailableDriver("First", 25.081, 55.14);
        UUID second = registerAvailableDriver("Second", 25.081, 55.14);

        JsonNode body = nearby("25.08", "55.14", "5").getBody();

        assertThat(body).hasSize(2);
        String expectedFirst = first.compareTo(second) < 0 ? first.toString() : second.toString();
        assertThat(body.get(0).get("driverId").asText()).isEqualTo(expectedFirst);
    }
}
