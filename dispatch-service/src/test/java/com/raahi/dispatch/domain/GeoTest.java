package com.raahi.dispatch.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class GeoTest {

    private static GeoPoint point(double latitude, double longitude) {
        return GeoPoint.of(latitude, longitude);
    }

    /** Reference distances computed independently (spherical Earth, R = 6371.0088 km). */
    @ParameterizedTest(name = "{0} => {5} km")
    @CsvSource({
            "London to Paris,          51.5074,  -0.1278,  48.8566,  2.3522,  343.557",
            "Dubai Marina to DXB,      25.0800,  55.1400,  25.253174, 55.365673, 29.776",
            "One degree on the equator, 0.0,      0.0,      0.0,      1.0,     111.195",
            "One kilometre north,      24.8607,  67.0011,  24.8697,  67.0011,   1.001"
    })
    void computesKnownDistances(String label, double lat1, double lon1, double lat2, double lon2, String expected) {
        assertThat(Geo.distanceKm(point(lat1, lon1), point(lat2, lon2))).isEqualByComparingTo(expected);
    }

    @Test
    @DisplayName("distance is symmetric and zero for the same point")
    void symmetricAndZero() {
        GeoPoint a = point(24.8607, 67.0011);
        GeoPoint b = point(31.5204, 74.3587);

        assertThat(Geo.distanceKm(a, b)).isEqualByComparingTo(Geo.distanceKm(b, a));
        assertThat(Geo.distanceKm(a, a)).isEqualByComparingTo("0.000");
    }

    @Test
    @DisplayName("distance is reported to the metre")
    void distanceScaleIsThree() {
        assertThat(Geo.distanceKm(point(24.8607, 67.0011), point(24.8697, 67.0011)).scale()).isEqualTo(3);
    }

    @Test
    @DisplayName("bounding box contains the search circle")
    void boundingBoxWrapsTheCircle() {
        Geo.BoundingBox box = Geo.boundingBox(point(25.08, 55.14), 5d);

        assertThat(box.getMinLatitude()).isCloseTo(25.035034, within(1e-5));
        assertThat(box.getMaxLatitude()).isCloseTo(25.124966, within(1e-5));
        assertThat(box.getMinLongitude()).isCloseTo(55.090353, within(1e-5));
        assertThat(box.getMaxLongitude()).isCloseTo(55.189647, within(1e-5));
    }

    @Test
    @DisplayName("longitude span grows with latitude, capped at a full circle")
    void longitudeSpanAccountsForLatitude() {
        Geo.BoundingBox equator = Geo.boundingBox(point(0, 0), 5d);
        Geo.BoundingBox dubai = Geo.boundingBox(point(25.08, 55.14), 5d);

        double equatorSpan = equator.getMaxLongitude() - equator.getMinLongitude();
        double dubaiSpan = dubai.getMaxLongitude() - dubai.getMinLongitude();
        assertThat(dubaiSpan).isGreaterThan(equatorSpan);

        Geo.BoundingBox pole = Geo.boundingBox(point(89.99, 0), 5d);
        assertThat(pole.getMaxLongitude() - pole.getMinLongitude()).isLessThanOrEqualTo(360d);
    }

    @Test
    @DisplayName("a non-positive radius is rejected")
    void rejectsNonPositiveRadius() {
        assertThatThrownBy(() -> Geo.boundingBox(point(0, 0), 0d))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("null points are rejected")
    void rejectsNulls() {
        assertThatThrownBy(() -> Geo.distanceKm(null, point(0, 0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("GeoPoint rejects coordinates that do not exist")
    void geoPointValidatesRange() {
        assertThatThrownBy(() -> new GeoPoint(new BigDecimal("91"), BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Latitude");
        assertThatThrownBy(() -> new GeoPoint(BigDecimal.ZERO, new BigDecimal("-180.5")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Longitude");
    }
}
