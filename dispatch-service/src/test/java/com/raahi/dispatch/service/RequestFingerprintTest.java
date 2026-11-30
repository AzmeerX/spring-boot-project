package com.raahi.dispatch.service;

import com.raahi.dispatch.domain.GeoPoint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RequestFingerprintTest {

    private static final UUID TRIP = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final GeoPoint PICKUP = new GeoPoint(new BigDecimal("24.8607"), new BigDecimal("67.0011"));

    private static String withRadius(String radius) {
        return RequestFingerprint.of(TRIP, PICKUP, new BigDecimal(radius));
    }

    @Test
    @DisplayName("is a deterministic 64-character SHA-256 hex digest")
    void isSha256Hex() {
        assertThat(withRadius("5")).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(withRadius("5")).isEqualTo(withRadius("5"));
    }

    @ParameterizedTest(name = "radius {0} and {1} hash identically")
    @DisplayName("equivalent decimal spellings hash identically")
    @CsvSource({"5, 5.00", "5.0, 5.000", "0.5, 0.50"})
    void normalisesScale(String first, String second) {
        assertThat(withRadius(first)).isEqualTo(withRadius(second));
    }

    @Test
    @DisplayName("a different radius is a different request")
    void radiusIsPartOfTheFingerprint() {
        assertThat(withRadius("5")).isNotEqualTo(withRadius("6"));
    }

    @Test
    @DisplayName("a different pickup is a different request")
    void pickupIsPartOfTheFingerprint() {
        String baseline = RequestFingerprint.of(TRIP, PICKUP, new BigDecimal("5"));
        String moved = RequestFingerprint.of(TRIP,
                new GeoPoint(new BigDecimal("24.8608"), new BigDecimal("67.0011")), new BigDecimal("5"));

        assertThat(moved).isNotEqualTo(baseline);
    }

    @Test
    @DisplayName("a different trip is a different request")
    void tripIsPartOfTheFingerprint() {
        assertThat(RequestFingerprint.of(UUID.randomUUID(), PICKUP, new BigDecimal("5")))
                .isNotEqualTo(withRadius("5"));
    }

    @Test
    @DisplayName("coordinate scale does not change the fingerprint")
    void coordinateScaleIsNormalised() {
        GeoPoint coarse = new GeoPoint(new BigDecimal("24.86"), new BigDecimal("67.0011"));
        GeoPoint precise = new GeoPoint(new BigDecimal("24.860000"), new BigDecimal("67.001100"));

        assertThat(RequestFingerprint.of(TRIP, coarse, new BigDecimal("5")))
                .isEqualTo(RequestFingerprint.of(TRIP, precise, new BigDecimal("5")));
    }
}
