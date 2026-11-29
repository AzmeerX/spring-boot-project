package com.raahi.trip.service;

import com.raahi.trip.domain.GeoPoint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RequestFingerprintTest {

    private static final UUID RIDER = UUID.fromString("3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");
    private static final UUID OTHER_RIDER = UUID.fromString("11111111-2222-3333-4444-555555555555");

    private static GeoPoint point(String latitude, String longitude) {
        return new GeoPoint(new BigDecimal(latitude), new BigDecimal(longitude));
    }

    @Test
    @DisplayName("is a deterministic 64-character SHA-256 hex digest")
    void isSha256Hex() {
        String fingerprint = RequestFingerprint.of(RIDER, point("25.08", "55.14"), point("25.25", "55.36"));

        assertThat(fingerprint).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(RequestFingerprint.of(RIDER, point("25.08", "55.14"), point("25.25", "55.36")))
                .isEqualTo(fingerprint);
    }

    @ParameterizedTest(name = "{0} vs {1} hash identically")
    @DisplayName("coordinate scale does not change the fingerprint")
    @CsvSource({
            "25.080000, 25.08",
            "25.0800,   25.080000",
            "0.000000,  0",
            "55.140000, 55.14"
    })
    void normalisesScale(String first, String second) {
        String withFirstScale = RequestFingerprint.of(RIDER, point(first, "55.14"), point("25.25", "55.36"));
        String withSecondScale = RequestFingerprint.of(RIDER, point(second, "55.14"), point("25.25", "55.36"));

        assertThat(withFirstScale).isEqualTo(withSecondScale);
    }

    @Test
    @DisplayName("a different rider produces a different fingerprint")
    void riderIsPartOfTheFingerprint() {
        assertThat(RequestFingerprint.of(RIDER, point("25.08", "55.14"), point("25.25", "55.36")))
                .isNotEqualTo(RequestFingerprint.of(OTHER_RIDER, point("25.08", "55.14"), point("25.25", "55.36")));
    }

    @Test
    @DisplayName("a moved coordinate produces a different fingerprint")
    void coordinatesArePartOfTheFingerprint() {
        String baseline = RequestFingerprint.of(RIDER, point("25.08", "55.14"), point("25.25", "55.36"));

        assertThat(RequestFingerprint.of(RIDER, point("25.09", "55.14"), point("25.25", "55.36")))
                .isNotEqualTo(baseline);
        assertThat(RequestFingerprint.of(RIDER, point("25.08", "55.14"), point("25.25", "55.37")))
                .isNotEqualTo(baseline);
        // Swapping pickup and dropoff is a different trip, not a retry.
        assertThat(RequestFingerprint.of(RIDER, point("25.25", "55.36"), point("25.08", "55.14")))
                .isNotEqualTo(baseline);
    }
}
