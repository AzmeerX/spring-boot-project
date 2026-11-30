package com.raahi.dispatch.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class AssignmentStatusTest {

    @ParameterizedTest(name = "{0} -> {1} is allowed")
    @CsvSource({
            "ASSIGNED, ACCEPTED",
            "ASSIGNED, CANCELLED",
            "ACCEPTED, COMPLETED"
    })
    void allowsLegalTransitions(AssignmentStatus from, AssignmentStatus to) {
        assertThat(from.canTransitionTo(to)).isTrue();
    }

    @ParameterizedTest(name = "{0} -> {1} is rejected")
    @CsvSource({
            "ACCEPTED,  CANCELLED",
            "ACCEPTED,  ASSIGNED",
            "CANCELLED, ACCEPTED",
            "CANCELLED, COMPLETED",
            "COMPLETED, CANCELLED",
            "COMPLETED, ACCEPTED",
            "ASSIGNED,  COMPLETED",
            "ASSIGNED,  ASSIGNED"
    })
    void rejectsIllegalTransitions(AssignmentStatus from, AssignmentStatus to) {
        assertThat(from.canTransitionTo(to)).isFalse();
    }

    @Test
    @DisplayName("only CANCELLED and COMPLETED are terminal")
    void terminalStates() {
        assertThat(AssignmentStatus.CANCELLED.isTerminal()).isTrue();
        assertThat(AssignmentStatus.COMPLETED.isTerminal()).isTrue();
        assertThat(AssignmentStatus.ASSIGNED.isTerminal()).isFalse();
        assertThat(AssignmentStatus.ACCEPTED.isTerminal()).isFalse();
    }

    @Test
    @DisplayName("null never transitions")
    void rejectsNull() {
        for (AssignmentStatus status : AssignmentStatus.values()) {
            assertThat(status.canTransitionTo(null)).isFalse();
        }
    }

    @Test
    @DisplayName("assignment lifecycle methods move the status and stamp the timestamp")
    void lifecycleMethodsStampTimestamps() {
        Assignment assignment = Assignment.assigned(
                java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), "fingerprint",
                GeoPoint.of(25.08, 55.14), new java.math.BigDecimal("5"),
                java.time.Instant.parse("2026-03-01T10:00:00Z"));

        assignment.accept(java.time.Instant.parse("2026-03-01T10:05:00Z"));
        assertThat(assignment.getStatus()).isEqualTo(AssignmentStatus.ACCEPTED);
        assertThat(assignment.getAcceptedAt()).isEqualTo(java.time.Instant.parse("2026-03-01T10:05:00Z"));

        assignment.complete(java.time.Instant.parse("2026-03-01T10:20:00Z"));
        assertThat(assignment.getStatus()).isEqualTo(AssignmentStatus.COMPLETED);
        assertThat(assignment.getCompletedAt()).isEqualTo(java.time.Instant.parse("2026-03-01T10:20:00Z"));
    }

    @Test
    @DisplayName("fingerprint matching is exact")
    void fingerprintMatching() {
        Assignment assignment = Assignment.assigned(
                java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), "abc123",
                GeoPoint.of(25.08, 55.14), new java.math.BigDecimal("5"),
                java.time.Instant.parse("2026-03-01T10:00:00Z"));

        assertThat(assignment.matches("abc123")).isTrue();
        assertThat(assignment.matches("different")).isFalse();
        assertThat(assignment.matches(null)).isFalse();
    }
}
