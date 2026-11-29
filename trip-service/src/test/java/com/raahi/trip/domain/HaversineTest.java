package com.raahi.trip.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HaversineTest {

    private static GeoPoint point(String latitude, String longitude) {
        return new GeoPoint(new BigDecimal(latitude), new BigDecimal(longitude));
    }

    /**
     * Reference distances computed independently of this implementation
     * (spherical Earth, R = 6371.0088 km) and rounded to 2 decimal places.
     */
    @ParameterizedTest(name = "{0} => {5} km")
    @DisplayName("known great-circle distances")
    @CsvSource({
            "London to Paris,              51.5074,   -0.1278,  48.8566,   2.3522, 343.56",
            "One degree on the equator,     0.0,        0.0,     0.0,       1.0,   111.20",
            "Across the antimeridian,       0.0,      179.9,     0.0,    -179.9,    22.24",
            "Dubai Marina to DXB,          25.080000, 55.140000, 25.253174, 55.365673, 29.78",
            "A short city hop,            -33.8688,  151.2093, -33.8700,  151.2100,  0.15"
    })
    void computesKnownDistances(String label, double lat1, double lon1, double lat2, double lon2, String expectedKm) {
        BigDecimal distance = Haversine.distanceKm(point(Double.toString(lat1), Double.toString(lon1)),
                point(Double.toString(lat2), Double.toString(lon2)));

        assertThat(distance).isEqualByComparingTo(expectedKm);
    }

    @Test
    @DisplayName("identical points have zero distance")
    void identicalPointsHaveZeroDistance() {
        GeoPoint point = point("24.8607", "67.0011");

        assertThat(Haversine.distanceKm(point, point)).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("distance is symmetric")
    void distanceIsSymmetric() {
        GeoPoint pickup = point("24.8607", "67.0011");
        GeoPoint dropoff = point("31.5204", "74.3587");

        assertThat(Haversine.distanceKm(pickup, dropoff))
                .isEqualByComparingTo(Haversine.distanceKm(dropoff, pickup));
    }

    @Test
    @DisplayName("distance is rounded to two decimal places")
    void distanceIsRoundedToTwoDecimals() {
        BigDecimal distance = Haversine.distanceKm(point("24.8607", "67.0011"), point("31.5204", "74.3587"));

        assertThat(distance.scale()).isEqualTo(Haversine.DISTANCE_SCALE);
    }

    @Test
    @DisplayName("antipodal points produce half the circumference, not NaN")
    void antipodalPointsAreStable() {
        // atan2 keeps this well defined; the asin variant needs clamping here.
        // Half the Earth's circumference: pi * 6371.0088 = 20015.1144 km.
        BigDecimal distance = Haversine.distanceKm(point("0.0", "0.0"), point("0.0", "180.0"));

        assertThat(distance).isEqualByComparingTo("20015.11");
    }

    @Test
    @DisplayName("null inputs are rejected")
    void rejectsNullInputs() {
        GeoPoint point = point("1.0", "1.0");

        assertThatThrownBy(() -> Haversine.distanceKm(null, point))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("required");
        assertThatThrownBy(() -> Haversine.distanceKm(point, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("required");
    }
}
