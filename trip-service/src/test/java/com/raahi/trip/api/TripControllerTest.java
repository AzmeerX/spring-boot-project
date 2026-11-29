package com.raahi.trip.api;

import com.raahi.trip.domain.FareEstimate;
import com.raahi.trip.domain.GeoPoint;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.domain.TripStatus;
import com.raahi.trip.domain.exception.IdempotencyKeyConflictException;
import com.raahi.trip.domain.exception.InvalidTripRequestException;
import com.raahi.trip.domain.exception.InvalidTripStateException;
import com.raahi.trip.domain.exception.TripNotFoundException;
import com.raahi.trip.service.TripCreationResult;
import com.raahi.trip.service.TripService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web-layer tests: routing, serialisation, bean validation and error mapping.
 * The service is mocked, so these tests say nothing about business rules —
 * those are covered by the domain unit tests and by TripApiIT.
 */
@WebMvcTest(TripController.class)
@Import(TripControllerTest.FixedClockConfiguration.class)
class TripControllerTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final UUID RIDER_ID = UUID.fromString("3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");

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
    private TripService tripService;

    private Trip trip;

    @BeforeEach
    void setUp() {
        FareEstimate estimate = new FareEstimate(
                new BigDecimal("29.78"), new BigDecimal("71.5"), new BigDecimal("35.06"), "AED");
        trip = Trip.request(RIDER_ID,
                new GeoPoint(new BigDecimal("25.080000"), new BigDecimal("55.140000")),
                new GeoPoint(new BigDecimal("25.253174"), new BigDecimal("55.365673")),
                estimate, NOW);
    }

    private static String validBody() {
        return "{"
                + "\"riderId\":\"" + RIDER_ID + "\","
                + "\"pickupLatitude\":25.080000,"
                + "\"pickupLongitude\":55.140000,"
                + "\"dropoffLatitude\":25.253174,"
                + "\"dropoffLongitude\":55.365673"
                + "}";
    }

    @Test
    @DisplayName("POST /api/v1/trips returns 201, a Location header and the created trip")
    void createReturns201WithLocation() throws Exception {
        given(tripService.createTrip(eq(RIDER_ID), any(GeoPoint.class), any(GeoPoint.class), isNull()))
                .willReturn(TripCreationResult.created(trip));

        mockMvc.perform(post("/api/v1/trips")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody()))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(TripController.REPLAYED_HEADER))
                .andExpect(header().string(HttpHeaders.LOCATION, containsString("/api/v1/trips/" + trip.getId())))
                .andExpect(jsonPath("$.id").value(trip.getId().toString()))
                .andExpect(jsonPath("$.riderId").value(RIDER_ID.toString()))
                .andExpect(jsonPath("$.status").value("REQUESTED"))
                .andExpect(jsonPath("$.distanceKm").value(29.78))
                .andExpect(jsonPath("$.estimatedDurationMinutes").value(71.5))
                .andExpect(jsonPath("$.fare.amount").value(35.06))
                .andExpect(jsonPath("$.fare.currency").value("AED"))
                .andExpect(jsonPath("$.pickup.latitude").value(25.08))
                .andExpect(jsonPath("$.pickup.longitude").value(55.14))
                .andExpect(jsonPath("$.dropoff.latitude").value(25.253174))
                .andExpect(jsonPath("$.requestedAt").value("2026-03-01T10:00:00Z"))
                .andExpect(jsonPath("$.allowedNextStatuses").value(contains("MATCHING", "CANCELLED")));
    }

    @Test
    @DisplayName("POST /api/v1/trips maps the body onto domain coordinates")
    void createMapsRequestBodyToDomain() throws Exception {
        given(tripService.createTrip(eq(RIDER_ID), any(GeoPoint.class), any(GeoPoint.class), isNull()))
                .willReturn(TripCreationResult.created(trip));

        mockMvc.perform(post("/api/v1/trips")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody()))
                .andExpect(status().isCreated());

        ArgumentCaptor<GeoPoint> pickup = ArgumentCaptor.forClass(GeoPoint.class);
        ArgumentCaptor<GeoPoint> dropoff = ArgumentCaptor.forClass(GeoPoint.class);
        verify(tripService).createTrip(eq(RIDER_ID), pickup.capture(), dropoff.capture(), isNull());

        assertThat(pickup.getValue().getLatitude()).isEqualByComparingTo("25.080000");
        assertThat(pickup.getValue().getLongitude()).isEqualByComparingTo("55.140000");
        assertThat(dropoff.getValue().getLatitude()).isEqualByComparingTo("25.253174");
        assertThat(dropoff.getValue().getLongitude()).isEqualByComparingTo("55.365673");
    }

    @Test
    @DisplayName("POST /api/v1/trips rejects an out-of-range latitude with field details")
    void createRejectsOutOfRangeLatitude() throws Exception {
        String body = "{"
                + "\"riderId\":\"" + RIDER_ID + "\","
                + "\"pickupLatitude\":91.5,"
                + "\"pickupLongitude\":55.14,"
                + "\"dropoffLatitude\":25.25,"
                + "\"dropoffLongitude\":55.36"
                + "}";

        mockMvc.perform(post("/api/v1/trips")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/api/v1/trips"))
                .andExpect(jsonPath("$.fieldErrors[*].field", hasItem("pickupLatitude")))
                .andExpect(jsonPath("$.fieldErrors[*].message", everyItem(notNullValue())));

        verifyNoInteractions(tripService);
    }

    @Test
    @DisplayName("POST /api/v1/trips rejects an out-of-range longitude")
    void createRejectsOutOfRangeLongitude() throws Exception {
        String body = "{"
                + "\"riderId\":\"" + RIDER_ID + "\","
                + "\"pickupLatitude\":25.08,"
                + "\"pickupLongitude\":-180.001,"
                + "\"dropoffLatitude\":25.25,"
                + "\"dropoffLongitude\":55.36"
                + "}";

        mockMvc.perform(post("/api/v1/trips")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fieldErrors[*].field", hasItem("pickupLongitude")));
    }

    @Test
    @DisplayName("POST /api/v1/trips reports every missing required field at once")
    void createRejectsMissingRequiredFields() throws Exception {
        mockMvc.perform(post("/api/v1/trips")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fieldErrors.length()").value(5));

        verifyNoInteractions(tripService);
    }

    @Test
    @DisplayName("POST /api/v1/trips rejects a malformed body")
    void createRejectsMalformedBody() throws Exception {
        mockMvc.perform(post("/api/v1/trips")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"riderId\": "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PAYLOAD"));
    }

    @Test
    @DisplayName("POST /api/v1/trips surfaces a same-point rejection as 400")
    void createRejectsIdenticalEndpoints() throws Exception {
        given(tripService.createTrip(eq(RIDER_ID), any(GeoPoint.class), any(GeoPoint.class), isNull()))
                .willThrow(new InvalidTripRequestException("Pickup and dropoff locations must be different"));

        mockMvc.perform(post("/api/v1/trips")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TRIP_REQUEST"))
                .andExpect(jsonPath("$.message").value("Pickup and dropoff locations must be different"));
    }

    @Test
    @DisplayName("GET /api/v1/trips/{id} returns the trip")
    void getReturnsTrip() throws Exception {
        given(tripService.getTrip(trip.getId())).willReturn(trip);

        mockMvc.perform(get("/api/v1/trips/{id}", trip.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(trip.getId().toString()))
                .andExpect(jsonPath("$.status").value("REQUESTED"));
    }

    @Test
    @DisplayName("GET /api/v1/trips/{id} returns 404 for an unknown id")
    void getReturns404ForUnknownTrip() throws Exception {
        UUID unknown = UUID.randomUUID();
        given(tripService.getTrip(unknown)).willThrow(new TripNotFoundException(unknown));

        mockMvc.perform(get("/api/v1/trips/{id}", unknown))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRIP_NOT_FOUND"))
                .andExpect(jsonPath("$.message").value(containsString(unknown.toString())));
    }

    @Test
    @DisplayName("GET /api/v1/trips/{id} returns 400 when the id is not a UUID")
    void getReturns400ForMalformedId() throws Exception {
        mockMvc.perform(get("/api/v1/trips/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"));

        verify(tripService, never()).getTrip(any(UUID.class));
    }

    @Test
    @DisplayName("POST /api/v1/trips/{id}/cancel cancels and returns the updated trip")
    void cancelReturnsCancelledTrip() throws Exception {
        trip.cancel("Rider changed plans", NOW);
        given(tripService.cancelTrip(trip.getId(), "Rider changed plans")).willReturn(trip);

        mockMvc.perform(post("/api/v1/trips/{id}/cancel", trip.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"Rider changed plans\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.cancellationReason").value("Rider changed plans"))
                .andExpect(jsonPath("$.cancelledAt").value("2026-03-01T10:00:00Z"))
                .andExpect(jsonPath("$.allowedNextStatuses.length()").value(0));
    }

    @Test
    @DisplayName("POST /api/v1/trips/{id}/cancel works without a body")
    void cancelWorksWithoutBody() throws Exception {
        trip.cancel(null, NOW);
        given(tripService.cancelTrip(eq(trip.getId()), isNull())).willReturn(trip);

        mockMvc.perform(post("/api/v1/trips/{id}/cancel", trip.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.cancellationReason").doesNotExist());
    }

    @Test
    @DisplayName("POST /api/v1/trips/{id}/cancel rejects an over-long reason before the service runs")
    void cancelRejectsOverlongReason() throws Exception {
        StringBuilder reason = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            reason.append('x');
        }

        mockMvc.perform(post("/api/v1/trips/{id}/cancel", trip.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + reason + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        verifyNoInteractions(tripService);
    }

    @Test
    @DisplayName("POST /api/v1/trips/{id}/cancel returns 409 for an illegal state transition")
    void cancelReturns409ForIllegalTransition() throws Exception {
        given(tripService.cancelTrip(eq(trip.getId()), any()))
                .willThrow(new InvalidTripStateException(trip.getId(), TripStatus.COMPLETED, TripStatus.CANCELLED));

        mockMvc.perform(post("/api/v1/trips/{id}/cancel", trip.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRIP_STATE"))
                .andExpect(jsonPath("$.message").value(containsString("COMPLETED")));
    }

    // ---------------------------------------------------------------------
    // Idempotent creation
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("a repeated Idempotency-Key replays the original trip and says so")
    void createReplaysTripForRepeatedKey() throws Exception {
        given(tripService.createTrip(eq(RIDER_ID), any(GeoPoint.class), any(GeoPoint.class), eq("key-1")))
                .willReturn(TripCreationResult.replayed(trip));

        mockMvc.perform(post("/api/v1/trips")
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody()))
                .andExpect(status().isCreated())
                .andExpect(header().string(TripController.REPLAYED_HEADER, "true"))
                .andExpect(jsonPath("$.id").value(trip.getId().toString()))
                .andExpect(header().string(HttpHeaders.LOCATION, containsString(trip.getId().toString())));
    }

    @Test
    @DisplayName("the Idempotency-Key header is forwarded to the service")
    void createForwardsIdempotencyKey() throws Exception {
        given(tripService.createTrip(eq(RIDER_ID), any(GeoPoint.class), any(GeoPoint.class), eq("key-42")))
                .willReturn(TripCreationResult.created(trip));

        mockMvc.perform(post("/api/v1/trips")
                        .header("Idempotency-Key", "key-42")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody()))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist(TripController.REPLAYED_HEADER));

        verify(tripService).createTrip(eq(RIDER_ID), any(GeoPoint.class), any(GeoPoint.class), eq("key-42"));
    }

    @Test
    @DisplayName("an over-long Idempotency-Key is rejected before the service runs")
    void createRejectsOverlongIdempotencyKey() throws Exception {
        StringBuilder key = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            key.append('k');
        }

        mockMvc.perform(post("/api/v1/trips")
                        .header("Idempotency-Key", key.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        verifyNoInteractions(tripService);
    }

    @Test
    @DisplayName("a key reused with a different payload surfaces as 409 IDEMPOTENCY_KEY_CONFLICT")
    void createReturns409ForIdempotencyConflict() throws Exception {
        given(tripService.createTrip(eq(RIDER_ID), any(GeoPoint.class), any(GeoPoint.class), eq("key-1")))
                .willThrow(new IdempotencyKeyConflictException("key-1"));

        mockMvc.perform(post("/api/v1/trips")
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_CONFLICT"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value(containsString("key-1")));
    }

    // ---------------------------------------------------------------------
    // Concurrency
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("a cancelled-then-modified trip reports 409 CONCURRENT_MODIFICATION, not 500")
    void concurrentModificationReturns409() throws Exception {
        given(tripService.cancelTrip(eq(trip.getId()), isNull()))
                .willThrow(new ObjectOptimisticLockingFailureException(Trip.class, trip.getId()));

        mockMvc.perform(post("/api/v1/trips/{id}/cancel", trip.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_MODIFICATION"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflict"))
                .andExpect(jsonPath("$.path").value("/api/v1/trips/" + trip.getId() + "/cancel"));
    }
}
