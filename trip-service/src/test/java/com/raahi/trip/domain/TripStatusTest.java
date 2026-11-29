package com.raahi.trip.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

class TripStatusTest {

    @ParameterizedTest(name = "{0} -> {1} is allowed")
    @DisplayName("legal forward transitions")
    @CsvSource({
            "REQUESTED,       MATCHING",
            "MATCHING,        DRIVER_ASSIGNED",
            "DRIVER_ASSIGNED, DRIVER_ARRIVING",
            "DRIVER_ARRIVING, IN_PROGRESS",
            "IN_PROGRESS,     COMPLETED"
    })
    void allowsForwardTransitions(TripStatus from, TripStatus to) {
        assertThat(from.canTransitionTo(to)).isTrue();
    }

    @ParameterizedTest(name = "{0} -> CANCELLED is allowed")
    @DisplayName("cancellation is allowed until the ride starts")
    @EnumSource(value = TripStatus.class, names = {"REQUESTED", "MATCHING", "DRIVER_ASSIGNED", "DRIVER_ARRIVING"})
    void allowsCancellationBeforeRideStarts(TripStatus from) {
        assertThat(from.canTransitionTo(TripStatus.CANCELLED)).isTrue();
    }

    @Test
    @DisplayName("a ride in progress cannot be cancelled through the normal flow")
    void rejectsCancellationOfStartedRide() {
        assertThat(TripStatus.IN_PROGRESS.canTransitionTo(TripStatus.CANCELLED)).isFalse();
        assertThat(TripStatus.IN_PROGRESS.allowedNextStatuses()).containsExactly(TripStatus.COMPLETED);
    }

    @Test
    @DisplayName("states cannot be skipped")
    void rejectsSkippedStates() {
        assertThat(TripStatus.REQUESTED.canTransitionTo(TripStatus.IN_PROGRESS)).isFalse();
        assertThat(TripStatus.REQUESTED.canTransitionTo(TripStatus.DRIVER_ASSIGNED)).isFalse();
        assertThat(TripStatus.REQUESTED.canTransitionTo(TripStatus.COMPLETED)).isFalse();
        assertThat(TripStatus.MATCHING.canTransitionTo(TripStatus.IN_PROGRESS)).isFalse();
    }

    @Test
    @DisplayName("terminal states accept nothing")
    void terminalStatesHaveNoSuccessors() {
        assertThat(TripStatus.COMPLETED.isTerminal()).isTrue();
        assertThat(TripStatus.CANCELLED.isTerminal()).isTrue();
        assertThat(TripStatus.COMPLETED.allowedNextStatuses()).isEmpty();
        assertThat(TripStatus.CANCELLED.allowedNextStatuses()).isEmpty();
    }

    @Test
    @DisplayName("a state cannot transition to itself or to null")
    void rejectsSelfAndNullTransitions() {
        for (TripStatus status : TripStatus.values()) {
            assertThat(status.canTransitionTo(status)).isFalse();
            assertThat(status.canTransitionTo(null)).isFalse();
        }
    }

    @Test
    @DisplayName("every state declares its successors")
    void everyStateIsCoveredByTheTransitionTable() {
        for (TripStatus status : TripStatus.values()) {
            assertThat(status.allowedNextStatuses()).isNotNull();
        }
        // Only the two terminal states have no successors.
        long terminalCount = 0;
        for (TripStatus status : TripStatus.values()) {
            if (status.allowedNextStatuses().isEmpty()) {
                terminalCount++;
            }
        }
        assertThat(terminalCount).isEqualTo(2);
    }
}
