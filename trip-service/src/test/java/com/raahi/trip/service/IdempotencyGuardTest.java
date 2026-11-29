package com.raahi.trip.service;

import com.raahi.trip.domain.GeoPoint;
import com.raahi.trip.domain.IdempotencyRecord;
import com.raahi.trip.domain.exception.IdempotencyKeyConflictException;
import com.raahi.trip.repository.IdempotencyRecordRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class IdempotencyGuardTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final String KEY = "8d1f0c2a-1111-4a4a-9f2a-4b1c9d7e5a11";
    private static final UUID RIDER = UUID.fromString("3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");
    private static final UUID TRIP = UUID.fromString("9116dac1-59c8-4391-85d0-f17dc9f05383");
    private static final String FINGERPRINT = RequestFingerprint.of(RIDER,
            new GeoPoint(new BigDecimal("25.08"), new BigDecimal("55.14")),
            new GeoPoint(new BigDecimal("25.25"), new BigDecimal("55.36")));

    @Mock
    private IdempotencyRecordRepository repository;

    private IdempotencyGuard guard() {
        return new IdempotencyGuard(repository);
    }

    @Test
    @DisplayName("a free key is reserved and the caller is told to create the trip")
    void reservesFreeKey() {
        given(repository.tryReserve(eq(KEY), eq(RIDER), eq(FINGERPRINT), any(Timestamp.class))).willReturn(1);

        Optional<UUID> replay = guard().reserve(KEY, RIDER, FINGERPRINT, NOW);

        assertThat(replay).isEmpty();
        verify(repository, never()).findById(anyString());
    }

    @Test
    @DisplayName("a key already used by the same request replays that trip")
    void replaysCompletedKey() {
        IdempotencyRecord existing = new IdempotencyRecord(KEY, RIDER, FINGERPRINT, NOW);
        existing.attachTrip(TRIP);
        given(repository.tryReserve(eq(KEY), eq(RIDER), eq(FINGERPRINT), any(Timestamp.class))).willReturn(0);
        given(repository.findById(KEY)).willReturn(Optional.of(existing));

        Optional<UUID> replay = guard().reserve(KEY, RIDER, FINGERPRINT, NOW);

        assertThat(replay).contains(TRIP);
    }

    @Test
    @DisplayName("a key reused for a different payload is rejected, not replayed")
    void rejectsKeyReusedForDifferentPayload() {
        IdempotencyRecord existing = new IdempotencyRecord(KEY, RIDER, "a-different-fingerprint", NOW);
        existing.attachTrip(TRIP);
        given(repository.tryReserve(eq(KEY), eq(RIDER), eq(FINGERPRINT), any(Timestamp.class))).willReturn(0);
        given(repository.findById(KEY)).willReturn(Optional.of(existing));

        assertThatThrownBy(() -> guard().reserve(KEY, RIDER, FINGERPRINT, NOW))
                .isInstanceOf(IdempotencyKeyConflictException.class)
                .hasMessageContaining(KEY);
    }

    @Test
    @DisplayName("a taken key that cannot be read fails loudly instead of creating a duplicate")
    void failsWhenReservedRowIsMissing() {
        given(repository.tryReserve(eq(KEY), eq(RIDER), eq(FINGERPRINT), any(Timestamp.class))).willReturn(0);
        given(repository.findById(KEY)).willReturn(Optional.empty());

        assertThatThrownBy(() -> guard().reserve(KEY, RIDER, FINGERPRINT, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be read");
    }

    @Test
    @DisplayName("a reserved row without a trip never silently succeeds")
    void failsWhenReservationIsIncomplete() {
        IdempotencyRecord half = new IdempotencyRecord(KEY, RIDER, FINGERPRINT, NOW);
        given(repository.tryReserve(eq(KEY), eq(RIDER), eq(FINGERPRINT), any(Timestamp.class))).willReturn(0);
        given(repository.findById(KEY)).willReturn(Optional.of(half));

        assertThatThrownBy(() -> guard().reserve(KEY, RIDER, FINGERPRINT, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no trip");
    }

    @Test
    @DisplayName("completing a key updates exactly one row")
    void completesKey() {
        given(repository.complete(KEY, TRIP)).willReturn(1);

        guard().complete(KEY, TRIP);

        verify(repository).complete(KEY, TRIP);
    }

    @Test
    @DisplayName("a completion that touches no row is an error, not a silent no-op")
    void failingCompletionIsReported() {
        given(repository.complete(KEY, TRIP)).willReturn(0);

        assertThatThrownBy(() -> guard().complete(KEY, TRIP))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("could not be completed");
    }

    @Test
    @DisplayName("the reservation timestamp is bound as UTC, independent of the JVM zone")
    void bindsUtcTimestamp() {
        given(repository.tryReserve(eq(KEY), eq(RIDER), eq(FINGERPRINT), any(Timestamp.class))).willReturn(1);

        guard().reserve(KEY, RIDER, FINGERPRINT, NOW);

        ArgumentCaptor<Timestamp> captor = ArgumentCaptor.forClass(Timestamp.class);
        verify(repository).tryReserve(eq(KEY), eq(RIDER), eq(FINGERPRINT), captor.capture());

        assertThat(captor.getValue().toLocalDateTime())
                .isEqualTo(LocalDateTime.of(2026, 3, 1, 10, 0, 0));
    }
}
