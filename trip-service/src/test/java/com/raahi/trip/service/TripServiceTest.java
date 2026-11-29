package com.raahi.trip.service;

import com.raahi.trip.domain.FareCalculator;
import com.raahi.trip.domain.FareEstimate;
import com.raahi.trip.domain.GeoPoint;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.domain.TripStatus;
import com.raahi.trip.domain.exception.InvalidTripRequestException;
import com.raahi.trip.domain.exception.InvalidTripStateException;
import com.raahi.trip.domain.exception.TripNotFoundException;
import com.raahi.trip.repository.TripRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class TripServiceTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final UUID RIDER_ID = UUID.fromString("3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");
    private static final GeoPoint PICKUP = new GeoPoint(new BigDecimal("25.080000"), new BigDecimal("55.140000"));
    private static final GeoPoint DROPOFF = new GeoPoint(new BigDecimal("25.253174"), new BigDecimal("55.365673"));
    private static final FareEstimate ESTIMATE = new FareEstimate(
            new BigDecimal("29.78"), new BigDecimal("71.5"), new BigDecimal("35.06"), "AED");

    @Mock
    private TripRepository tripRepository;

    @Mock
    private FareCalculator fareCalculator;

    private TripService tripService;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        tripService = new TripService(tripRepository, fareCalculator, clock);
    }

    private Trip requestedTrip() {
        return Trip.request(RIDER_ID, PICKUP, DROPOFF, ESTIMATE, NOW);
    }

    @Test
    @DisplayName("creates a priced, persisted trip in REQUESTED state")
    void createTripPersistsPricedTrip() {
        given(fareCalculator.estimate(PICKUP, DROPOFF)).willReturn(ESTIMATE);
        given(tripRepository.save(any(Trip.class))).willAnswer(invocation -> invocation.getArgument(0));

        Trip created = tripService.createTrip(RIDER_ID, PICKUP, DROPOFF);

        ArgumentCaptor<Trip> captor = ArgumentCaptor.forClass(Trip.class);
        verify(tripRepository).save(captor.capture());
        Trip persisted = captor.getValue();

        assertThat(persisted).isSameAs(created);
        assertThat(persisted.getStatus()).isEqualTo(TripStatus.REQUESTED);
        assertThat(persisted.getRiderId()).isEqualTo(RIDER_ID);
        assertThat(persisted.getPickup().getLatitude()).isEqualByComparingTo("25.080000");
        assertThat(persisted.getDropoff().getLongitude()).isEqualByComparingTo("55.365673");
        assertThat(persisted.getDistanceKm()).isEqualByComparingTo("29.78");
        assertThat(persisted.getFareAmount()).isEqualByComparingTo("35.06");
        assertThat(persisted.getCurrency()).isEqualTo("AED");
        // Timestamps come from the injected clock, never from a wall clock lookup.
        assertThat(persisted.getRequestedAt()).isEqualTo(NOW);
        assertThat(persisted.getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("rejects a trip whose pickup and dropoff are the same point")
    void createTripRejectsIdenticalEndpoints() {
        assertThatThrownBy(() -> tripService.createTrip(RIDER_ID, PICKUP, PICKUP))
                .isInstanceOf(InvalidTripRequestException.class)
                .hasMessageContaining("must be different");

        // Rejected before pricing and before touching the database.
        verifyNoInteractions(fareCalculator, tripRepository);
    }

    @Test
    @DisplayName("does not persist anything when fare calculation fails")
    void createTripDoesNotPersistWhenPricingFails() {
        given(fareCalculator.estimate(PICKUP, DROPOFF)).willThrow(new IllegalStateException("pricing down"));

        assertThatThrownBy(() -> tripService.createTrip(RIDER_ID, PICKUP, DROPOFF))
                .isInstanceOf(IllegalStateException.class);

        verify(tripRepository, never()).save(any(Trip.class));
    }

    @Test
    @DisplayName("returns an existing trip")
    void getTripReturnsTrip() {
        Trip trip = requestedTrip();
        given(tripRepository.findById(trip.getId())).willReturn(Optional.of(trip));

        assertThat(tripService.getTrip(trip.getId())).isSameAs(trip);
    }

    @Test
    @DisplayName("throws when the trip does not exist")
    void getTripThrowsWhenMissing() {
        UUID unknown = UUID.randomUUID();
        given(tripRepository.findById(unknown)).willReturn(Optional.empty());

        assertThatThrownBy(() -> tripService.getTrip(unknown))
                .isInstanceOf(TripNotFoundException.class)
                .hasMessageContaining(unknown.toString());
    }

    @Test
    @DisplayName("cancels a requested trip and persists the change")
    void cancelTripCancelsRequestedTrip() {
        Trip trip = requestedTrip();
        given(tripRepository.findById(trip.getId())).willReturn(Optional.of(trip));
        given(tripRepository.save(any(Trip.class))).willAnswer(invocation -> invocation.getArgument(0));

        Trip cancelled = tripService.cancelTrip(trip.getId(), "Rider changed plans");

        assertThat(cancelled.getStatus()).isEqualTo(TripStatus.CANCELLED);
        assertThat(cancelled.getCancelledAt()).isEqualTo(NOW);
        assertThat(cancelled.getCancellationReason()).isEqualTo("Rider changed plans");
        verify(tripRepository).save(trip);
    }

    @Test
    @DisplayName("throws when cancelling an unknown trip")
    void cancelTripThrowsWhenMissing() {
        UUID unknown = UUID.randomUUID();
        given(tripRepository.findById(unknown)).willReturn(Optional.empty());

        assertThatThrownBy(() -> tripService.cancelTrip(unknown, null))
                .isInstanceOf(TripNotFoundException.class);
    }

    @Test
    @DisplayName("refuses to cancel an already cancelled trip")
    void cancelTripRejectsAlreadyCancelledTrip() {
        Trip trip = requestedTrip();
        trip.cancel("first", NOW);
        given(tripRepository.findById(trip.getId())).willReturn(Optional.of(trip));

        assertThatThrownBy(() -> tripService.cancelTrip(trip.getId(), "second"))
                .isInstanceOf(InvalidTripStateException.class);

        verify(tripRepository, never()).save(any(Trip.class));
    }

    @Test
    @DisplayName("refuses to cancel a completed trip")
    void cancelTripRejectsCompletedTrip() {
        Trip trip = requestedTrip();
        trip.transitionTo(TripStatus.MATCHING, NOW);
        trip.transitionTo(TripStatus.DRIVER_ASSIGNED, NOW);
        trip.transitionTo(TripStatus.DRIVER_ARRIVING, NOW);
        trip.transitionTo(TripStatus.IN_PROGRESS, NOW);
        trip.transitionTo(TripStatus.COMPLETED, NOW);
        given(tripRepository.findById(trip.getId())).willReturn(Optional.of(trip));

        assertThatThrownBy(() -> tripService.cancelTrip(trip.getId(), null))
                .isInstanceOf(InvalidTripStateException.class);

        assertThat(trip.getStatus()).isEqualTo(TripStatus.COMPLETED);
    }
}
