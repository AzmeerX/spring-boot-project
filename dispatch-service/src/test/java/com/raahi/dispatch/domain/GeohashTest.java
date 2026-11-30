package com.raahi.dispatch.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GeohashTest {

    @Test
    @DisplayName("matches the canonical geohash reference value")
    void encodesKnownReference() {
        // The example used throughout the geohash literature.
        assertThat(Geohash.encode(57.64911, 10.40744, 11)).isEqualTo("u4pruydqqvj");
    }

    @ParameterizedTest(name = "({0}, {1}) at precision {2} = {3}")
    @CsvSource({
            "25.0800,   55.1400,   5, thrnw",
            "25.0800,   55.1400,   6, thrnwt",
            "24.8607,   67.0011,   5, tkrtk",
            "-33.8688,  151.2093,  5, r3gx2"
    })
    void encodesKnownCells(double latitude, double longitude, int precision, String expected) {
        assertThat(Geohash.encode(latitude, longitude, precision)).isEqualTo(expected);
    }

    @Test
    @DisplayName("precision determines the encoded length")
    void lengthEqualsPrecision() {
        for (int precision = 1; precision <= 9; precision++) {
            assertThat(Geohash.encode(24.86, 67.0, precision)).hasSize(precision);
        }
    }

    @Test
    @DisplayName("precision 5 cells are 0.0439453125 degrees on both axes")
    void cellGeometryForPrecisionFive() {
        assertThat(Geohash.longitudeBits(5)).isEqualTo(13);
        assertThat(Geohash.latitudeBits(5)).isEqualTo(12);
        assertThat(Geohash.cellWidthDegrees(5)).isEqualTo(0.0439453125);
        assertThat(Geohash.cellHeightDegrees(5)).isEqualTo(0.0439453125);
        assertThat(Geohash.columnCount(5)).isEqualTo(8192);
        assertThat(Geohash.rowCount(5)).isEqualTo(4096);
    }

    @Test
    @DisplayName("points a few metres apart share a precision-5 cell")
    void nearbyPointsShareCell() {
        String first = Geohash.encode(24.860700, 67.001100, 5);
        String second = Geohash.encode(24.860900, 67.001300, 5);

        assertThat(first).isEqualTo(second);
    }

    @Test
    @DisplayName("coordinates on an exact cell boundary land in the upper cell")
    void boundaryIsDeterministic() {
        // 0.0439453125 is the first latitude boundary above the equator for precision 5.
        String below = Geohash.encode(0.0439453124, 0, 5);
        String above = Geohash.encode(0.0439453126, 0, 5);

        assertThat(below).isNotEqualTo(above);
        assertThat(Geohash.encode(0.0439453125, 0, 5)).isEqualTo(above);
    }

    @Test
    @DisplayName("invalid precision is rejected")
    void rejectsInvalidPrecision() {
        assertThatThrownBy(() -> Geohash.encode(0, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Geohash.encode(0, 0, 13)).isInstanceOf(IllegalArgumentException.class);
    }
}
