package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.raahi.dispatch.config.DispatchProperties;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Shared plumbing for the Dispatch integration tests.
 *
 * <p>Runs the real application against DynamoDB Local over HTTP: real table
 * creation, real conditional writes, real transactions. The tables are the
 * test-scoped ones configured by the compose profile, so a test run never
 * touches a running service's data, and each test starts from empty tables.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Non-messaging dispatch suites: keep the relay and consumer from firing in
        // a cached context and touching the queues the messaging test owns.
        "raahi.messaging.relay-delay-ms=3600000",
        "raahi.messaging.consumer-delay-ms=3600000",
        "raahi.messaging.relay-initial-delay-ms=3600000",
        "raahi.messaging.consumer-initial-delay-ms=3600000"})
abstract class AbstractDispatchIT {

    @Autowired
    protected TestRestTemplate rest;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected DynamoDbClient dynamoDbClient;

    @Autowired
    protected DispatchProperties properties;

    @BeforeEach
    void resetTables() {
        DynamoDbTestSupport.clearTable(dynamoDbClient,
                properties.getDynamoDb().getDriversTable(), "driverId");
        DynamoDbTestSupport.clearTable(dynamoDbClient,
                properties.getDynamoDb().getAssignmentsTable(), "tripId");
        DynamoDbTestSupport.clearTable(dynamoDbClient,
                properties.getDynamoDb().getOutboxTable(), "eventId");
        DynamoDbTestSupport.clearTable(dynamoDbClient,
                properties.getDynamoDb().getInboxTable(), "eventId");
        DynamoDbTestSupport.clearTable(dynamoDbClient,
                properties.getDynamoDb().getCancellationsTable(), "tripId");
    }

    // ------------------------------------------------------------------ HTTP

    protected ResponseEntity<JsonNode> post(String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, HttpMethod.POST,
                new HttpEntity<>(body == null ? null : json(body), headers), JsonNode.class);
    }

    protected ResponseEntity<JsonNode> put(String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, HttpMethod.PUT, new HttpEntity<>(json(body), headers), JsonNode.class);
    }

    protected ResponseEntity<JsonNode> get(String path) {
        return rest.getForEntity(path, JsonNode.class);
    }

    protected String json(Object body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialise test payload", e);
        }
    }

    // --------------------------------------------------------------- fixtures

    protected static Map<String, Object> vehicle() {
        Map<String, Object> vehicle = new LinkedHashMap<>();
        vehicle.put("type", "SEDAN");
        vehicle.put("model", "Toyota Camry");
        vehicle.put("plateNumber", "DXB-12345");
        vehicle.put("color", "White");
        return vehicle;
    }

    protected static Map<String, Object> driverBody(String name, Double latitude, Double longitude, String status) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("vehicle", vehicle());
        if (latitude != null && longitude != null) {
            body.put("latitude", latitude);
            body.put("longitude", longitude);
        }
        if (status != null) {
            body.put("status", status);
        }
        return body;
    }

    protected static Map<String, Object> assignmentBody(UUID tripId, double latitude, double longitude, Double radiusKm) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tripId", tripId.toString());
        body.put("pickupLatitude", latitude);
        body.put("pickupLongitude", longitude);
        if (radiusKm != null) {
            body.put("radiusKm", radiusKm);
        }
        return body;
    }

    /** Location payload without a timestamp (server time). Java 8: no Map.of. */
    protected static Map<String, Object> locationBody(double latitude, double longitude) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("latitude", latitude);
        body.put("longitude", longitude);
        return body;
    }

    protected static Map<String, Object> locationBody(double latitude, double longitude, String timestamp) {
        Map<String, Object> body = locationBody(latitude, longitude);
        body.put("timestamp", timestamp);
        return body;
    }

    /** Registers an AVAILABLE driver (with a location) and returns its id. */
    protected UUID registerAvailableDriver(String name, double latitude, double longitude) {
        ResponseEntity<JsonNode> response =
                post("/api/v1/drivers", driverBody(name, latitude, longitude, "AVAILABLE"));
        if (response.getStatusCodeValue() != 201) {
            throw new IllegalStateException("Driver registration failed: " + response.getBody());
        }
        return UUID.fromString(response.getBody().get("driverId").asText());
    }

    protected JsonNode driver(UUID driverId) {
        ResponseEntity<JsonNode> response = get("/api/v1/drivers/" + driverId);
        if (response.getStatusCodeValue() != 200) {
            throw new IllegalStateException("Driver lookup failed: " + response.getBody());
        }
        return response.getBody();
    }

    protected long assignmentCount() {
        return DynamoDbTestSupport.countItems(dynamoDbClient,
                properties.getDynamoDb().getAssignmentsTable());
    }
}
