package com.raahi.dispatch.service;

import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.AssignmentStatus;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverCandidate;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.Vehicle;
import com.raahi.dispatch.domain.exception.AssignmentConflictException;
import com.raahi.dispatch.domain.exception.AssignmentNotFoundException;
import com.raahi.dispatch.domain.exception.ConcurrentUpdateException;
import com.raahi.dispatch.domain.exception.InvalidAssignmentStateException;
import com.raahi.dispatch.domain.exception.NoDriverAvailableException;
import com.raahi.dispatch.repository.AssignmentRepository;
import com.raahi.dispatch.repository.DriverRepository;
import com.raahi.dispatch.repository.ReservationOutcome;
import com.raahi.dispatch.repository.TransitionOutcome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class DispatchServiceTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final UUID TRIP_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID NEAR_DRIVER = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID FAR_DRIVER = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final GeoPoint PICKUP = GeoPoint.of(24.8607, 67.0011);
    private static final BigDecimal RADIUS = new BigDecimal("5");
    private static final Vehicle VEHICLE = new Vehicle(Vehicle.Type.SEDAN, "Corolla", "KHI-1", "White");

    @Mock
    private AssignmentRepository assignments;

    @Mock
    private DriverRepository drivers;

    @Mock
    private NearbyDriverService nearby;

    @Mock
    private com.raahi.dispatch.messaging.EventCodec eventCodec;

    @Mock
    private com.raahi.dispatch.metrics.DispatchMetrics metrics;

    private DispatchService dispatchService;
    private String fingerprint;

    @BeforeEach
    void setUp() {
        dispatchService = new DispatchService(assignments, drivers, nearby, eventCodec,
                new com.fasterxml.jackson.databind.ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC),
                metrics);
        fingerprint = RequestFingerprint.of(TRIP_ID, PICKUP, RADIUS);
        // Not every test reaches the radius validation (the lifecycle ones do not),
        // so this stub is lenient and returns whatever radius the caller asked for.
        lenient().when(nearby.resolveRadius(any())).thenAnswer(invocation -> invocation.getArgument(0));
        // The lifecycle transitions build and sign an outbox event; the codec is a
        // mock here, so give it a usable envelope instead of returning null.
        lenient().when(eventCodec.event(any(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    com.raahi.dispatch.messaging.EventEnvelope envelope =
                            new com.raahi.dispatch.messaging.EventEnvelope();
                    envelope.setEventId(java.util.UUID.randomUUID().toString());
                    envelope.setEventType(invocation.getArgument(0));
                    envelope.setAggregateId(invocation.getArgument(1).toString());
                    envelope.setSchemaVersion(1);
                    envelope.setAggregateType("Trip");
                    envelope.setOccurredAt(NOW);
                    return envelope;
                });
        lenient().when(eventCodec.encode(any())).thenReturn("{}");
    }

    private Driver availableDriver(UUID driverId) {
        return Driver.register(driverId, "Driver " + driverId, VEHICLE, DriverStatus.AVAILABLE,
                PICKUP, "tkrtk", NOW);
    }

    private Assignment assignment(UUID driverId, AssignmentStatus status) {
        Assignment assignment = Assignment.assigned(TRIP_ID, driverId, fingerprint, PICKUP, RADIUS, NOW);
        if (status == AssignmentStatus.ACCEPTED) {
            assignment.accept(NOW);
        } else if (status == AssignmentStatus.CANCELLED) {
            assignment.cancel(NOW);
        } else if (status == AssignmentStatus.COMPLETED) {
            assignment.accept(NOW);
            assignment.complete(NOW);
        }
        return assignment;
    }

    private DriverCandidate candidate(UUID driverId, String distance) {
        return new DriverCandidate(availableDriver(driverId), new BigDecimal(distance));
    }

    // ---------------------------------------------------------------------
    // Assignment
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("reserves the nearest candidate and returns it")
    void assignsNearestCandidate() {
        Driver near = availableDriver(NEAR_DRIVER);
        Assignment stored = assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED);

        given(assignments.findByTripId(TRIP_ID)).willReturn(Optional.empty(), Optional.of(stored));
        given(nearby.findNearby(PICKUP, RADIUS)).willReturn(Collections.singletonList(candidate(NEAR_DRIVER, "0.4")));
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(near));
        given(assignments.tryReserve(any(Assignment.class), any(Driver.class)))
                .willReturn(ReservationOutcome.RESERVED);

        DispatchResult result = dispatchService.assign(TRIP_ID, PICKUP, RADIUS);

        assertThat(result.isReplayed()).isFalse();
        assertThat(result.getAssignment().getDriverId()).isEqualTo(NEAR_DRIVER);
        assertThat(result.getDriver().getStatus()).isEqualTo(DriverStatus.RESERVED);
        verify(assignments).tryReserve(any(Assignment.class), any(Driver.class));
    }

    @Test
    @DisplayName("falls through to the next candidate when the nearest is taken")
    void skipsTakenCandidate() {
        Assignment stored = assignment(FAR_DRIVER, AssignmentStatus.ASSIGNED);
        given(assignments.findByTripId(TRIP_ID)).willReturn(Optional.empty(), Optional.of(stored));
        given(nearby.findNearby(PICKUP, RADIUS)).willReturn(Arrays.asList(
                candidate(NEAR_DRIVER, "0.4"), candidate(FAR_DRIVER, "1.2")));
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(availableDriver(NEAR_DRIVER)));
        given(drivers.findById(FAR_DRIVER)).willReturn(Optional.of(availableDriver(FAR_DRIVER)));
        given(assignments.tryReserve(any(Assignment.class), any(Driver.class)))
                .willReturn(ReservationOutcome.DRIVER_TAKEN, ReservationOutcome.RESERVED);

        DispatchResult result = dispatchService.assign(TRIP_ID, PICKUP, RADIUS);

        assertThat(result.getAssignment().getDriverId()).isEqualTo(FAR_DRIVER);
    }

    @Test
    @DisplayName("reports no-driver-available when every candidate loses")
    void reportsNoDriverAvailable() {
        given(assignments.findByTripId(TRIP_ID)).willReturn(Optional.empty());
        given(nearby.findNearby(PICKUP, RADIUS)).willReturn(Arrays.asList(
                candidate(NEAR_DRIVER, "0.4"), candidate(FAR_DRIVER, "1.2")));
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(availableDriver(NEAR_DRIVER)));
        given(drivers.findById(FAR_DRIVER)).willReturn(Optional.of(availableDriver(FAR_DRIVER)));
        given(assignments.tryReserve(any(Assignment.class), any(Driver.class)))
                .willReturn(ReservationOutcome.DRIVER_TAKEN);

        assertThatThrownBy(() -> dispatchService.assign(TRIP_ID, PICKUP, RADIUS))
                .isInstanceOf(NoDriverAvailableException.class)
                .hasMessageContaining("2 candidate(s)");
    }

    @Test
    @DisplayName("an empty candidate set is a no-driver-available, not an error")
    void reportsNoDriverWhenNoneNearby() {
        given(assignments.findByTripId(TRIP_ID)).willReturn(Optional.empty());
        given(nearby.findNearby(PICKUP, RADIUS)).willReturn(Collections.emptyList());

        assertThatThrownBy(() -> dispatchService.assign(TRIP_ID, PICKUP, RADIUS))
                .isInstanceOf(NoDriverAvailableException.class)
                .hasMessageContaining("0 candidate(s)");
    }

    @Test
    @DisplayName("a retried assignment request replays the stored assignment")
    void replaysExistingAssignment() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED)));
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(availableDriver(NEAR_DRIVER)));

        DispatchResult result = dispatchService.assign(TRIP_ID, PICKUP, RADIUS);

        assertThat(result.isReplayed()).isTrue();
        assertThat(result.getAssignment().getDriverId()).isEqualTo(NEAR_DRIVER);
        verify(nearby, never()).findNearby(any(), any());
    }

    @Test
    @DisplayName("the same trip with different details is a conflict")
    void rejectsConflictingRetry() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED)));

        assertThatThrownBy(() -> dispatchService.assign(TRIP_ID, PICKUP, new BigDecimal("6")))
                .isInstanceOf(AssignmentConflictException.class);
    }

    @Test
    @DisplayName("a reservation lost to a duplicate request replays the winner")
    void replaysWhenAnotherRequestWon() {
        Assignment stored = assignment(FAR_DRIVER, AssignmentStatus.ASSIGNED);
        given(assignments.findByTripId(TRIP_ID)).willReturn(Optional.empty(), Optional.of(stored));
        given(nearby.findNearby(PICKUP, RADIUS))
                .willReturn(Collections.singletonList(candidate(NEAR_DRIVER, "0.4")));
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(availableDriver(NEAR_DRIVER)));
        given(assignments.tryReserve(any(Assignment.class), any(Driver.class)))
                .willReturn(ReservationOutcome.TRIP_ALREADY_ASSIGNED);
        given(drivers.findById(FAR_DRIVER)).willReturn(Optional.of(availableDriver(FAR_DRIVER)));

        DispatchResult result = dispatchService.assign(TRIP_ID, PICKUP, RADIUS);

        assertThat(result.isReplayed()).isTrue();
        assertThat(result.getAssignment().getDriverId()).isEqualTo(FAR_DRIVER);
    }

    @Test
    @DisplayName("a candidate whose stored status is no longer AVAILABLE is skipped without a write")
    void skipsStaleIndexEntry() {
        Driver busy = availableDriver(NEAR_DRIVER);
        busy.reserve(UUID.randomUUID(), NOW);
        given(assignments.findByTripId(TRIP_ID)).willReturn(Optional.empty());
        given(nearby.findNearby(PICKUP, RADIUS))
                .willReturn(Collections.singletonList(candidate(NEAR_DRIVER, "0.4")));
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(busy));

        assertThatThrownBy(() -> dispatchService.assign(TRIP_ID, PICKUP, RADIUS))
                .isInstanceOf(NoDriverAvailableException.class);

        verify(assignments, never()).tryReserve(any(Assignment.class), any(Driver.class));
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("accept moves the assignment to ACCEPTED and the driver to ON_TRIP")
    void acceptAppliesTransition() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED)));
        Driver reserved = availableDriver(NEAR_DRIVER);
        reserved.reserve(TRIP_ID, NOW);
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(reserved));
        given(assignments.applyTransition(any(), any(), any(), any(), any())).willReturn(TransitionOutcome.APPLIED);

        DispatchResult result = dispatchService.accept(TRIP_ID);

        assertThat(result.getAssignment().getStatus()).isEqualTo(AssignmentStatus.ACCEPTED);
        assertThat(result.getDriver().getStatus()).isEqualTo(DriverStatus.ON_TRIP);
    }

    @Test
    @DisplayName("accepting twice is idempotent")
    void acceptIsIdempotent() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ACCEPTED)));
        Driver onTrip = availableDriver(NEAR_DRIVER);
        onTrip.reserve(TRIP_ID, NOW);
        onTrip.acceptTrip(NOW);
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(onTrip));

        DispatchResult result = dispatchService.accept(TRIP_ID);

        assertThat(result.getAssignment().getStatus()).isEqualTo(AssignmentStatus.ACCEPTED);
        verify(assignments, never()).applyTransition(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("accepting a cancelled assignment is rejected")
    void acceptRejectedAfterCancel() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.CANCELLED)));

        assertThatThrownBy(() -> dispatchService.accept(TRIP_ID))
                .isInstanceOf(InvalidAssignmentStateException.class)
                .hasMessageContaining("CANCELLED");
    }

    @Test
    @DisplayName("cancel releases the driver back to AVAILABLE")
    void cancelReleasesDriver() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED)));
        Driver reserved = availableDriver(NEAR_DRIVER);
        reserved.reserve(TRIP_ID, NOW);
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(reserved));
        given(assignments.applyTransition(any(), any(), any(), any(), any())).willReturn(TransitionOutcome.APPLIED);

        DispatchResult result = dispatchService.cancel(TRIP_ID);

        assertThat(result.getAssignment().getStatus()).isEqualTo(AssignmentStatus.CANCELLED);
        assertThat(result.getDriver().getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(result.getDriver().getActiveTripId()).isNull();
        assertThat(result.getDriver().availabilityKey()).isEqualTo("AVAILABLE#tkrtk");
    }

    @Test
    @DisplayName("cancelling an accepted assignment is rejected")
    void cancelRejectedAfterAccept() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ACCEPTED)));

        assertThatThrownBy(() -> dispatchService.cancel(TRIP_ID))
                .isInstanceOf(InvalidAssignmentStateException.class);
    }

    @Test
    @DisplayName("complete closes an accepted assignment and frees the driver")
    void completeAppliesTransition() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ACCEPTED)));
        Driver onTrip = availableDriver(NEAR_DRIVER);
        onTrip.reserve(TRIP_ID, NOW);
        onTrip.acceptTrip(NOW);
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(onTrip));
        given(assignments.applyTransition(any(), any(), any(), any(), any())).willReturn(TransitionOutcome.APPLIED);

        DispatchResult result = dispatchService.complete(TRIP_ID);

        assertThat(result.getAssignment().getStatus()).isEqualTo(AssignmentStatus.COMPLETED);
        assertThat(result.getDriver().getStatus()).isEqualTo(DriverStatus.AVAILABLE);
    }

    @Test
    @DisplayName("completing an assignment that was never accepted is rejected")
    void completeRejectedForAssigned() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED)));

        assertThatThrownBy(() -> dispatchService.complete(TRIP_ID))
                .isInstanceOf(InvalidAssignmentStateException.class);
    }

    @Test
    @DisplayName("losing a transition race is resolved by re-reading, not by guessing")
    void lostTransitionRaceIsResolved() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED)),
                        Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.CANCELLED)));
        Driver reserved = availableDriver(NEAR_DRIVER);
        reserved.reserve(TRIP_ID, NOW);
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(reserved));
        given(assignments.applyTransition(any(), any(), any(), any(), any()))
                .willReturn(TransitionOutcome.ASSIGNMENT_CONFLICT);

        assertThatThrownBy(() -> dispatchService.accept(TRIP_ID))
                .isInstanceOf(InvalidAssignmentStateException.class)
                .hasMessageContaining("CANCELLED");
    }

    @Test
    @DisplayName("a driver revision conflict is re-planned against the fresh state")
    void driverConflictIsReplanned() {
        Driver reserved = availableDriver(NEAR_DRIVER);
        reserved.reserve(TRIP_ID, NOW);
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED)));
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(reserved));
        given(assignments.applyTransition(any(), any(), any(), any(), any()))
                .willReturn(TransitionOutcome.DRIVER_CONFLICT, TransitionOutcome.APPLIED);

        DispatchResult result = dispatchService.accept(TRIP_ID);

        assertThat(result.getAssignment().getStatus()).isEqualTo(AssignmentStatus.ACCEPTED);
        assertThat(result.getDriver().getStatus()).isEqualTo(DriverStatus.ON_TRIP);
        verify(assignments, times(2)).applyTransition(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("a transition that keeps losing the race is reported, not retried forever")
    void exhaustedTransitionRetriesAreReported() {
        Driver reserved = availableDriver(NEAR_DRIVER);
        reserved.reserve(TRIP_ID, NOW);
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED)));
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(reserved));
        given(assignments.applyTransition(any(), any(), any(), any(), any()))
                .willReturn(TransitionOutcome.DRIVER_CONFLICT);

        assertThatThrownBy(() -> dispatchService.accept(TRIP_ID))
                .isInstanceOf(ConcurrentUpdateException.class);
        verify(assignments, times(3)).applyTransition(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("an unknown trip has no assignment")
    void unknownTripIsNotFound() {
        given(assignments.findByTripId(TRIP_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> dispatchService.get(TRIP_ID))
                .isInstanceOf(AssignmentNotFoundException.class);
    }

    @Test
    @DisplayName("get returns the assignment with the driver and distance")
    void getReturnsAssignment() {
        given(assignments.findByTripId(TRIP_ID))
                .willReturn(Optional.of(assignment(NEAR_DRIVER, AssignmentStatus.ASSIGNED)));
        given(drivers.findById(NEAR_DRIVER)).willReturn(Optional.of(availableDriver(NEAR_DRIVER)));

        DispatchResult result = dispatchService.get(TRIP_ID);

        assertThat(result.getAssignment().getStatus()).isEqualTo(AssignmentStatus.ASSIGNED);
        assertThat(result.getDistanceKm()).isEqualByComparingTo("0.000");
    }
}
