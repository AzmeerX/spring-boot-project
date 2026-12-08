package com.raahi.dispatch.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.raahi.dispatch.service.DispatchService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Incidents are how a cancellation that could not release a driver stops being
 * invisible.
 *
 * <p>An ACCEPTED assignment means someone is in the car: the cancellation must not
 * free the driver, and the operator view is the only way to notice that a rider
 * is owed an explanation.</p>
 */
class DispatchIncidentIT extends AbstractDispatchIT {

    @Autowired
    private DispatchService dispatch;

    @LocalServerPort
    private int port;

    @Test
    @DisplayName("a cancellation that cannot release an occupied driver becomes a visible incident")
    void acceptedCancellationIsRecordedAsIncident() {
        UUID driverId = registerAvailableDriver("incident-driver", 25.08, 55.14);
        UUID tripId = UUID.randomUUID();

        post("/internal/v1/dispatch/assignments", assignmentBody(tripId, 25.08, 55.14, 5.0));
        post("/internal/v1/dispatch/assignments/" + tripId + "/accept", null);

        // The event path, not the operator cancel endpoint: this is what the queue
        // delivers when a rider cancels mid-ride.
        assertThat(dispatch.cancelForEvent(tripId, UUID.randomUUID().toString(), "rider cancelled"))
                .isEqualTo(com.raahi.dispatch.service.CancellationOutcome.CONFLICT_IN_PROGRESS);

        JsonNode body = get("/ops/v1/dispatch/incidents").getBody();
        assertThat(body).isNotNull();
        assertThat(body.path("incidents").toString())
                .contains(tripId.toString())
                .contains("CONFLICT_ACCEPTED");

        // And the driver was genuinely left alone.
        assertThat(driver(driverId).path("status").asText()).isEqualTo("ON_TRIP");
        assertThat(assignmentStatus(tripId)).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("an incident view is internal: unsigned callers get 401")
    void incidentsRequireSignature() {
        RestTemplate raw = new RestTemplate();
        raw.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) {
                return false;
            }
        });
        ResponseEntity<String> response = raw.exchange(
                "http://localhost:" + port + "/ops/v1/dispatch/incidents",
                HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), String.class);

        assertThat(response.getStatusCodeValue()).isEqualTo(401);
        assertThat(response.getBody()).contains("MISSING_INTERNAL_SIGNATURE");
    }

    private String assignmentStatus(UUID tripId) {
        return get("/internal/v1/dispatch/assignments/" + tripId).getBody().path("status").asText();
    }
}
