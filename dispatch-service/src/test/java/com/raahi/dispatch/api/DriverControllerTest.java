package com.raahi.dispatch.api;

import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverCandidate;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.Vehicle;
import com.raahi.dispatch.domain.exception.DriverNotFoundException;
import com.raahi.dispatch.domain.exception.InvalidDriverStateException;
import com.raahi.dispatch.domain.exception.InvalidRequestException;
import com.raahi.dispatch.service.DriverService;
import com.raahi.dispatch.service.NearbyDriverService;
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
import java.util.Collections;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@TestPropertySource(properties = "raahi.internal-auth.enabled=false")
@WebMvcTest(DriverController.class)
@Import(DriverControllerTest.FixedClockConfiguration.class)
class DriverControllerTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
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
    private DriverService driverService;

    @MockBean
    private NearbyDriverService nearbyDriverService;

    private Driver driver;

    @BeforeEach
    void setUp() {
        driver = Driver.register(DRIVER_ID, "Ayesha Khan",
                new Vehicle(Vehicle.Type.SEDAN, "Toyota Camry", "DXB-12345", "White"),
                DriverStatus.AVAILABLE, GeoPoint.of(25.08, 55.14), "thrnw", NOW);
    }

    private static String registerBody(String latitude, String longitude, String status) {
        String location = latitude == null ? ""
                : ",\"latitude\":" + latitude + ",\"longitude\":" + longitude;
        String statusField = status == null ? "" : ",\"status\":\"" + status + "\"";
        return "{\"name\":\"Ayesha Khan\","
                + "\"vehicle\":{\"type\":\"SEDAN\",\"model\":\"Toyota Camry\","
                + "\"plateNumber\":\"DXB-12345\",\"color\":\"White\"}"
                + location + statusField + "}";
    }

    @Test
    @DisplayName("POST /api/v1/drivers returns 201 with a Location header")
    void registerReturns201() throws Exception {
        given(driverService.register(any(), eq("Ayesha Khan"), any(Vehicle.class), eq(DriverStatus.AVAILABLE),
                any(GeoPoint.class))).willReturn(driver);

        mockMvc.perform(post("/api/v1/drivers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerBody("25.080000", "55.140000", "AVAILABLE")))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.LOCATION, containsString("/api/v1/drivers/" + DRIVER_ID)))
                .andExpect(jsonPath("$.driverId").value(DRIVER_ID.toString()))
                .andExpect(jsonPath("$.status").value("AVAILABLE"))
                .andExpect(jsonPath("$.geoCell").value("thrnw"))
                .andExpect(jsonPath("$.vehicle.plateNumber").value("DXB-12345"))
                .andExpect(jsonPath("$.location.latitude").value(25.08));
    }

    @Test
    @DisplayName("POST /api/v1/drivers rejects a half location")
    void registerRejectsHalfLocation() throws Exception {
        mockMvc.perform(post("/api/v1/drivers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Ayesha\",\"latitude\":25.08,\"vehicle\":{"
                                + "\"type\":\"SEDAN\",\"model\":\"Camry\",\"plateNumber\":\"DXB-1\",\"color\":\"White\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        verifyNoInteractions(driverService);
    }

    @Test
    @DisplayName("POST /api/v1/drivers rejects missing required fields")
    void registerRejectsMissingFields() throws Exception {
        mockMvc.perform(post("/api/v1/drivers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors[*].field", hasItem("name")));

        verifyNoInteractions(driverService);
    }

    @Test
    @DisplayName("a driver without a position is returned with a null location, not 0,0")
    void getWithoutLocationReturnsNull() throws Exception {
        Driver offline = Driver.register(DRIVER_ID, "Ayesha Khan",
                new Vehicle(Vehicle.Type.SEDAN, "Camry", "DXB-1", "White"), null, null, null, NOW);
        given(driverService.get(DRIVER_ID)).willReturn(offline);

        mockMvc.perform(get("/api/v1/drivers/{id}", DRIVER_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OFFLINE"))
                .andExpect(jsonPath("$.location").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/drivers/{id} returns 404 for an unknown driver")
    void getUnknownDriver() throws Exception {
        UUID unknown = UUID.randomUUID();
        given(driverService.get(unknown)).willThrow(new DriverNotFoundException(unknown));

        mockMvc.perform(get("/api/v1/drivers/{id}", unknown))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("DRIVER_NOT_FOUND"));
    }

    @Test
    @DisplayName("GET /api/v1/drivers/{id} returns 400 for a malformed id")
    void getMalformedId() throws Exception {
        mockMvc.perform(get("/api/v1/drivers/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"));
    }

    @Test
    @DisplayName("PUT availability rejects RESERVED with a 400")
    void availabilityRejectsSystemStatus() throws Exception {
        given(driverService.setAvailability(DRIVER_ID, DriverStatus.RESERVED))
                .willThrow(new InvalidRequestException("Status must be AVAILABLE or OFFLINE"));

        mockMvc.perform(put("/api/v1/drivers/{id}/availability", DRIVER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"RESERVED\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    @DisplayName("PUT availability surfaces a state conflict as 409")
    void availabilitySurfacesConflict() throws Exception {
        given(driverService.setAvailability(DRIVER_ID, DriverStatus.OFFLINE))
                .willThrow(new InvalidDriverStateException("Driver is RESERVED and cannot go OFFLINE"));

        mockMvc.perform(put("/api/v1/drivers/{id}/availability", DRIVER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"OFFLINE\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_DRIVER_STATE"));
    }

    @Test
    @DisplayName("PUT location rejects out-of-range coordinates")
    void locationRejectsBadCoordinates() throws Exception {
        mockMvc.perform(put("/api/v1/drivers/{id}/location", DRIVER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"latitude\":91.0,\"longitude\":55.14}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        verifyNoInteractions(driverService);
    }

    @Test
    @DisplayName("GET nearby returns drivers sorted as the service produced them")
    void nearbyReturnsCandidates() throws Exception {
        DriverCandidate candidate = new DriverCandidate(driver, new BigDecimal("0.412"));
        given(nearbyDriverService.findNearby(any(GeoPoint.class), any()))
                .willReturn(Collections.singletonList(candidate));

        mockMvc.perform(get("/api/v1/drivers/nearby")
                        .param("latitude", "25.08")
                        .param("longitude", "55.14")
                        .param("radiusKm", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].driverId").value(DRIVER_ID.toString()))
                .andExpect(jsonPath("$[0].distanceKm").value(0.412))
                .andExpect(jsonPath("$[0].vehicle.type").value("SEDAN"));
    }

    @Test
    @DisplayName("GET nearby rejects an out-of-range latitude")
    void nearbyRejectsBadLatitude() throws Exception {
        mockMvc.perform(get("/api/v1/drivers/nearby")
                        .param("latitude", "95")
                        .param("longitude", "55.14"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    @DisplayName("GET nearby rejects a radius above the configured maximum")
    void nearbyRejectsOversizedRadius() throws Exception {
        given(nearbyDriverService.findNearby(any(GeoPoint.class), any()))
                .willThrow(new InvalidRequestException("radiusKm must not exceed 10 km"));

        mockMvc.perform(get("/api/v1/drivers/nearby")
                        .param("latitude", "25.08")
                        .param("longitude", "55.14")
                        .param("radiusKm", "50"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }
}
