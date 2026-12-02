package com.raahi.dispatch.api;

import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.AssignmentStatus;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.Vehicle;
import com.raahi.dispatch.domain.exception.AssignmentConflictException;
import com.raahi.dispatch.domain.exception.AssignmentNotFoundException;
import com.raahi.dispatch.domain.exception.InvalidAssignmentStateException;
import com.raahi.dispatch.domain.exception.NoDriverAvailableException;
import com.raahi.dispatch.service.DispatchResult;
import com.raahi.dispatch.service.DispatchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = "raahi.internal-auth.enabled=false")
@WebMvcTest(DispatchController.class)
@Import(DispatchControllerTest.FixedClockConfiguration.class)
class DispatchControllerTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final UUID TRIP_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID DRIVER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");

    @TestConfiguration
    static class FixedClockConfiguration {
        @Bean
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private DispatchService dispatchService;

    private Driver driver;
    private Assignment assignment;

    @BeforeEach
    void setUp() {
        // Registration only allows OFFLINE/AVAILABLE; RESERVED is reached by a
        // dispatch transition, so the fixture registers then reserves.
        driver = Driver.register(DRIVER_ID, "Ayesha Khan",
                new Vehicle(Vehicle.Type.SEDAN, "Toyota Camry", "DXB-12345", "White"),
                DriverStatus.AVAILABLE, GeoPoint.of(25.081, 55.141), "thrnw", NOW);
        driver.reserve(TRIP_ID, NOW);
        assignment = Assignment.assigned(TRIP_ID, DRIVER_ID, "fp", GeoPoint.of(25.08, 55.14),
                new BigDecimal("5"), NOW);
    }

    private static String assignBody(String radius) {
        return "{\"tripId\":\"" + TRIP_ID + "\","
                + "\"pickupLatitude\":25.08,\"pickupLongitude\":55.14"
                + (radius == null ? "" : ",\"radiusKm\":" + radius) + "}";
    }

    @Test
    @DisplayName("POST assignments returns 201 with a Location header")
    void assignReturns201() throws Exception {
        given(dispatchService.assign(eq(TRIP_ID), any(GeoPoint.class), eq(new BigDecimal("5"))))
                .willReturn(DispatchResult.assigned(assignment, driver, new BigDecimal("0.412")));

        mockMvc.perform(post("/internal/v1/dispatch/assignments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(assignBody("5")))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.LOCATION,
                        containsString("/internal/v1/dispatch/assignments/" + TRIP_ID)))
                .andExpect(header().doesNotExist(DispatchController.REPLAYED_HEADER))
                .andExpect(jsonPath("$.tripId").value(TRIP_ID.toString()))
                .andExpect(jsonPath("$.driverId").value(DRIVER_ID.toString()))
                .andExpect(jsonPath("$.status").value("ASSIGNED"))
                .andExpect(jsonPath("$.distanceKm").value(0.412))
                .andExpect(jsonPath("$.driver.name").value("Ayesha Khan"))
                .andExpect(jsonPath("$.driver.vehicle.plateNumber").value("DXB-12345"))
                .andExpect(jsonPath("$.allowedNextStatuses[0]").value("ACCEPTED"));
    }

    @Test
    @DisplayName("a retried assignment returns 200 and says it was replayed")
    void assignReplayReturns200() throws Exception {
        given(dispatchService.assign(eq(TRIP_ID), any(GeoPoint.class), any()))
                .willReturn(DispatchResult.replayed(assignment, driver, new BigDecimal("0.412")));

        mockMvc.perform(post("/internal/v1/dispatch/assignments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(assignBody(null)))
                .andExpect(status().isOk())
                .andExpect(header().string(DispatchController.REPLAYED_HEADER, "true"))
                .andExpect(jsonPath("$.tripId").value(TRIP_ID.toString()));
    }

    @Test
    @DisplayName("a conflicting retry is a 409")
    void assignConflictReturns409() throws Exception {
        given(dispatchService.assign(eq(TRIP_ID), any(GeoPoint.class), any()))
                .willThrow(new AssignmentConflictException(TRIP_ID));

        mockMvc.perform(post("/internal/v1/dispatch/assignments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(assignBody("5")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ASSIGNMENT_CONFLICT"));
    }

    @Test
    @DisplayName("no available driver is a 409 with its own code")
    void noDriverReturns409() throws Exception {
        given(dispatchService.assign(eq(TRIP_ID), any(GeoPoint.class), any()))
                .willThrow(new NoDriverAvailableException(new BigDecimal("5"), 3));

        mockMvc.perform(post("/internal/v1/dispatch/assignments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(assignBody("5")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NO_DRIVER_AVAILABLE"))
                .andExpect(jsonPath("$.message").value(containsString("3 candidate(s)")));
    }

    @Test
    @DisplayName("a missing tripId is a validation error")
    void assignRequiresTripId() throws Exception {
        mockMvc.perform(post("/internal/v1/dispatch/assignments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pickupLatitude\":25.08,\"pickupLongitude\":55.14}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        verifyNoInteractions(dispatchService);
    }

    @Test
    @DisplayName("GET returns the assignment, or 404 when there is none")
    void getAssignment() throws Exception {
        given(dispatchService.get(TRIP_ID))
                .willReturn(DispatchResult.view(assignment, driver, new BigDecimal("0.412")));

        mockMvc.perform(get("/internal/v1/dispatch/assignments/{tripId}", TRIP_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ASSIGNED"));

        UUID unknown = UUID.randomUUID();
        given(dispatchService.get(unknown)).willThrow(new AssignmentNotFoundException(unknown));

        mockMvc.perform(get("/internal/v1/dispatch/assignments/{tripId}", unknown))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ASSIGNMENT_NOT_FOUND"));
    }

    @Test
    @DisplayName("accept returns the ACCEPTED assignment")
    void acceptReturnsAccepted() throws Exception {
        assignment.accept(NOW);
        driver.acceptTrip(NOW);
        given(dispatchService.accept(TRIP_ID))
                .willReturn(DispatchResult.transitioned(assignment, driver, new BigDecimal("0.412")));

        mockMvc.perform(post("/internal/v1/dispatch/assignments/{tripId}/accept", TRIP_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.driver.status").value("ON_TRIP"));
    }

    @Test
    @DisplayName("an invalid transition is a 409")
    void invalidTransitionReturns409() throws Exception {
        given(dispatchService.cancel(TRIP_ID))
                .willThrow(new InvalidAssignmentStateException(TRIP_ID, AssignmentStatus.ACCEPTED, "cancelled"));

        mockMvc.perform(post("/internal/v1/dispatch/assignments/{tripId}/cancel", TRIP_ID))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_ASSIGNMENT_STATE"));
    }
}
