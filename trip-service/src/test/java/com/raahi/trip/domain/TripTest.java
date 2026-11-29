package com.raahi.trip.domain;

import com.raahi.trip.domain.exception.InvalidTripStateException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

class TripTest {

    private static final Instant REQUESTED_AT = Instant.parse("2026-03-01T08:15:00Z");
    private static final Instant LATER = Instant.parse("2026-03-01T08:20:00Z");
    private static final UUID RIDER_ID = UUID.fromString("3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");
    private static final GeoPoint PICKUP = new GeoPoint(new BigDecimal("25.080000"), new BigDecimal("55.140000"));
    private static final GeoPoint DROPOFF = new GeoPoint(new BigDecimal("25.253174"), new BigDecimal("55.365673"));

    private Trip trip;

    @BeforeEach
    void setUp() {
        FareEstimate estimate = new FareEstimate(
                new BigDecimal("29.78"), new BigDecimal("71.5"), new BigDecimal("35.06"), "AED");
        trip = Trip.request(RIDER_ID, PICKUP, DROPOFF, estimate, REQUESTED_AT);
    }

    @Test
    @DisplayName("a requested trip starts in REQUESTED with its fare snapshot")
    void newTripStartsRequested() {
        assertThat(trip.getId()).isNotNull();
        assertThat(trip.getRiderId()).isEqualTo(RIDER_ID);
        assertThat(trip.getStatus()).isEqualTo(TripStatus.REQUESTED);
        assertThat(trip.getRequestedAt()).isEqualTo(REQUESTED_AT);
        assertThat(trip.getUpdatedAt()).isEqualTo(REQUESTED_AT);
        assertThat(trip.getDistanceKm()).isEqualByComparingTo("29.78");
        assertThat(trip.getEstimatedDurationMinutes()).isEqualByComparingTo("71.5");
        assertThat(trip.getFareAmount()).isEqualByComparingTo("35.06");
        assertThat(trip.getCurrency()).isEqualTo("AED");
        assertThat(trip.getCancelledAt()).isNull();
    }

    @Test
    @DisplayName("cancelling records the status, timestamp and reason")
    void cancelRecordsEverything() {
        trip.cancel("Rider changed plans", LATER);

        assertThat(trip.getStatus()).isEqualTo(TripStatus.CANCELLED);
        assertThat(trip.isCancelled()).isTrue();
        assertThat(trip.getCancelledAt()).isEqualTo(LATER);
        assertThat(trip.getUpdatedAt()).isEqualTo(LATER);
        assertThat(trip.getCancellationReason()).isEqualTo("Rider changed plans");
    }

    @Test
    @DisplayName("cancelling without a reason is allowed")
    void cancelWithoutReason() {
        trip.cancel(null, LATER);

        assertThat(trip.getStatus()).isEqualTo(TripStatus.CANCELLED);
        assertThat(trip.getCancellationReason()).isNull();
    }

    @Test
    @DisplayName("a trip cannot be cancelled twice")
    void cannotCancelTwice() {
        trip.cancel("first", LATER);

        assertThatThrownBy(() -> trip.cancel("second", LATER.plusSeconds(60)))
                .isInstanceOf(InvalidTripStateException.class)
                .hasMessageContaining("already CANCELLED")
                .hasMessageContaining("allowed next statuses");
        assertThat(trip.getCancellationReason()).isEqualTo("first");
    }

    @Test
    @DisplayName("a completed trip cannot be cancelled")
    void cannotCancelCompletedTrip() {
        trip.transitionTo(TripStatus.MATCHING, LATER);
        trip.transitionTo(TripStatus.DRIVER_ASSIGNED, LATER);
        trip.transitionTo(TripStatus.DRIVER_ARRIVING, LATER);
        trip.transitionTo(TripStatus.IN_PROGRESS, LATER);
        trip.transitionTo(TripStatus.COMPLETED, LATER);

        assertThatThrownBy(() -> trip.cancel("too late", LATER))
                .isInstanceOf(InvalidTripStateException.class);
        assertThat(trip.getStatus()).isEqualTo(TripStatus.COMPLETED);
        assertThat(trip.getCancelledAt()).isNull();
    }

    @Test
    @DisplayName("an illegal transition leaves the trip untouched")
    void illegalTransitionDoesNotMutateState() {
        assertThatThrownBy(() -> trip.transitionTo(TripStatus.COMPLETED, LATER))
                .isInstanceOf(InvalidTripStateException.class)
                .hasMessageContaining("REQUESTED")
                .hasMessageContaining("COMPLETED");

        assertThat(trip.getStatus()).isEqualTo(TripStatus.REQUESTED);
        assertThat(trip.getUpdatedAt()).isEqualTo(REQUESTED_AT);
    }

    @Test
    @DisplayName("a legal dispatch transition updates the timestamp")
    void legalTransitionUpdatesTimestamp() {
        trip.transitionTo(TripStatus.MATCHING, LATER);

        assertThat(trip.getStatus()).isEqualTo(TripStatus.MATCHING);
        assertThat(trip.getUpdatedAt()).isEqualTo(LATER);
    }

    @Test
    @DisplayName("an over-long cancellation reason is rejected before reaching the database")
    void rejectsOverlongCancellationReason() {
        StringBuilder reason = new StringBuilder();
        for (int i = 0; i < Trip.MAX_CANCELLATION_REASON_LENGTH + 1; i++) {
            reason.append('x');
        }

        assertThatThrownBy(() -> trip.cancel(reason.toString(), LATER))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(trip.getStatus()).isEqualTo(TripStatus.REQUESTED);
    }

    @Test
    @DisplayName("a reason of exactly the maximum length is accepted")
    void acceptsMaximumLengthReason() {
        StringBuilder reason = new StringBuilder();
        for (int i = 0; i < Trip.MAX_CANCELLATION_REASON_LENGTH; i++) {
            reason.append('x');
        }

        assertThatCode(() -> trip.cancel(reason.toString(), LATER)).doesNotThrowAnyException();
        assertThat(trip.getCancellationReason()).hasSize(Trip.MAX_CANCELLATION_REASON_LENGTH);
    }

    @Test
    @DisplayName("trips are identified by id, not by object identity")
    void equalityIsById() {
        Trip sameIdDifferentState = Trip.request(RIDER_ID, PICKUP, DROPOFF,
                new FareEstimate(new BigDecimal("1.00"), new BigDecimal("1.0"), new BigDecimal("9.99"), "AED"),
                REQUESTED_AT);

        assertThat(trip).isNotEqualTo(sameIdDifferentState); // different generated ids
        assertThat(trip).isEqualTo(trip);
    }
}
