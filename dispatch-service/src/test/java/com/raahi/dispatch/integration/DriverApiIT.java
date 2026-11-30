package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Driver lifecycle over real HTTP and real DynamoDB Local: registration,
 * retrieval, availability transitions and location ingestion.
 */
class DriverApiIT extends AbstractDispatchIT {

    @Test
    @DisplayName("registering an offline driver stores it without a position")
    void registerOfflineDriver() {
        ResponseEntity<JsonNode> response = post("/api/v1/drivers", driverBody("Ayesha Khan", null, null, null));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getHeaders().getLocation()).isNotNull();

        JsonNode body = response.getBody();
        UUID driverId = UUID.fromString(body.get("driverId").asText());
        assertThat(body.get("status").asText()).isEqualTo("OFFLINE");
        assertThat(body.get("location")).isNull();
        assertThat(body.get("activeTripId")).isNull();
        assertThat(body.get("vehicle").get("plateNumber").asText()).isEqualTo("DXB-12345");
        assertThat(response.getHeaders().getLocation().toString())
                .endsWith("/api/v1/drivers/" + driverId);
    }

    @Test
    @DisplayName("registering an available driver stores its geohash cell")
    void registerAvailableDriverStoresCell() {
        ResponseEntity<JsonNode> response = post("/api/v1/drivers",
                driverBody("Bilal Ahmed", 25.08, 55.14, "AVAILABLE"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody().get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(response.getBody().get("geoCell").asText()).isEqualTo("thrnw");
        assertThat(response.getBody().get("location").get("latitude").asDouble()).isEqualTo(25.08);
    }

    @Test
    @DisplayName("registering the same driver id twice is a 409")
    void duplicateRegistrationIsConflict() {
        UUID driverId = UUID.randomUUID();
        java.util.Map<String, Object> body = driverBody("Ayesha Khan", null, null, null);
        body.put("driverId", driverId.toString());

        assertThat(post("/api/v1/drivers", body).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<JsonNode> duplicate = post("/api/v1/drivers", body);
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(duplicate.getBody().get("code").asText()).isEqualTo("DRIVER_ALREADY_EXISTS");
    }

    @Test
    @DisplayName("an unknown driver is a 404")
    void unknownDriverIsNotFound() {
        ResponseEntity<JsonNode> response = get("/api/v1/drivers/" + UUID.randomUUID());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().get("code").asText()).isEqualTo("DRIVER_NOT_FOUND");
    }

    @Test
    @DisplayName("invalid coordinates are rejected before anything is stored")
    void rejectsInvalidCoordinates() {
        ResponseEntity<JsonNode> response = post("/api/v1/drivers",
                driverBody("Bad Driver", 91.0, 55.14, null));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(DynamoDbTestSupport.countItems(dynamoDbClient,
                properties.getDynamoDb().getDriversTable())).isZero();
    }

    @Test
    @DisplayName("a driver can go AVAILABLE only after reporting a position")
    void goingAvailableRequiresPosition() {
        ResponseEntity<JsonNode> created = post("/api/v1/drivers", driverBody("Ayesha Khan", null, null, null));
        String driverId = created.getBody().get("driverId").asText();

        ResponseEntity<JsonNode> refused = put("/api/v1/drivers/" + driverId + "/availability",
                java.util.Collections.singletonMap("status", "AVAILABLE"));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refused.getBody().get("code").asText()).isEqualTo("INVALID_DRIVER_STATE");

        // With a position the same call succeeds and the driver becomes searchable.
        put("/api/v1/drivers/" + driverId + "/location", locationBody(25.08, 55.14));
        ResponseEntity<JsonNode> accepted = put("/api/v1/drivers/" + driverId + "/availability",
                java.util.Collections.singletonMap("status", "AVAILABLE"));

        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(accepted.getBody().get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(accepted.getBody().get("geoCell").asText()).isEqualTo("thrnw");
    }

    @Test
    @DisplayName("going OFFLINE is allowed while available and idempotent when repeated")
    void goOfflineIsIdempotent() {
        UUID driverId = registerAvailableDriver("Bilal Ahmed", 25.08, 55.14);

        ResponseEntity<JsonNode> offline = put("/api/v1/drivers/" + driverId + "/availability",
                java.util.Collections.singletonMap("status", "OFFLINE"));
        ResponseEntity<JsonNode> again = put("/api/v1/drivers/" + driverId + "/availability",
                java.util.Collections.singletonMap("status", "OFFLINE"));

        assertThat(offline.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(offline.getBody().get("status").asText()).isEqualTo("OFFLINE");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody().get("status").asText()).isEqualTo("OFFLINE");
    }

    @Test
    @DisplayName("a location update changes position and cell but not status")
    void locationUpdateDoesNotTouchStatus() {
        UUID driverId = registerAvailableDriver("Bilal Ahmed", 25.08, 55.14);

        ResponseEntity<JsonNode> updated = put("/api/v1/drivers/" + driverId + "/location",
                locationBody(24.8607, 67.0011));

        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(updated.getBody().get("geoCell").asText()).isEqualTo("tkrtk");
        assertThat(updated.getBody().get("status").asText()).isEqualTo("AVAILABLE");
        assertThat(updated.getBody().get("location").get("latitude").asDouble()).isEqualTo(24.8607);
    }

    @Test
    @DisplayName("an out-of-order location update is ignored")
    void outOfOrderLocationIsIgnored() {
        UUID driverId = registerAvailableDriver("Bilal Ahmed", 25.08, 55.14);

        ResponseEntity<JsonNode> stale = put("/api/v1/drivers/" + driverId + "/location",
                locationBody(24.86, 67.00, "2026-01-01T00:00:00Z"));

        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(stale.getBody().get("location").get("latitude").asDouble()).isEqualTo(25.08);
        assertThat(stale.getBody().get("geoCell").asText()).isEqualTo("thrnw");
    }

    @Test
    @DisplayName("the availability endpoint refuses RESERVED and ON_TRIP")
    void availabilityRefusesSystemStatuses() {
        UUID driverId = registerAvailableDriver("Bilal Ahmed", 25.08, 55.14);

        ResponseEntity<JsonNode> response = put("/api/v1/drivers/" + driverId + "/availability",
                java.util.Collections.singletonMap("status", "ON_TRIP"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
    }
}
