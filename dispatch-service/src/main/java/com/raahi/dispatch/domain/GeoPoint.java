package com.raahi.dispatch.domain;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * An immutable WGS-84 coordinate pair.
 *
 * <p>Range validation lives here rather than only in the DTO: the domain must
 * not be able to hold a coordinate that does not exist on Earth, whatever calls
 * it.</p>
 */
public final class GeoPoint {

    public static final BigDecimal MIN_LATITUDE = new BigDecimal("-90");
    public static final BigDecimal MAX_LATITUDE = new BigDecimal("90");
    public static final BigDecimal MIN_LONGITUDE = new BigDecimal("-180");
    public static final BigDecimal MAX_LONGITUDE = new BigDecimal("180");

    private final BigDecimal latitude;
    private final BigDecimal longitude;

    public GeoPoint(BigDecimal latitude, BigDecimal longitude) {
        if (latitude == null || longitude == null) {
            throw new IllegalArgumentException("Latitude and longitude are required");
        }
        if (latitude.compareTo(MIN_LATITUDE) < 0 || latitude.compareTo(MAX_LATITUDE) > 0) {
            throw new IllegalArgumentException("Latitude must be between -90 and 90");
        }
        if (longitude.compareTo(MIN_LONGITUDE) < 0 || longitude.compareTo(MAX_LONGITUDE) > 0) {
            throw new IllegalArgumentException("Longitude must be between -180 and 180");
        }
        this.latitude = latitude;
        this.longitude = longitude;
    }

    public static GeoPoint of(double latitude, double longitude) {
        return new GeoPoint(BigDecimal.valueOf(latitude), BigDecimal.valueOf(longitude));
    }

    public BigDecimal getLatitude() {
        return latitude;
    }

    public BigDecimal getLongitude() {
        return longitude;
    }

    public double latitudeAsDouble() {
        return latitude.doubleValue();
    }

    public double longitudeAsDouble() {
        return longitude.doubleValue();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof GeoPoint)) {
            return false;
        }
        GeoPoint geoPoint = (GeoPoint) o;
        return latitude.compareTo(geoPoint.latitude) == 0 && longitude.compareTo(geoPoint.longitude) == 0;
    }

    @Override
    public int hashCode() {
        return Objects.hash(latitude.stripTrailingZeros(), longitude.stripTrailingZeros());
    }

    @Override
    public String toString() {
        return "(" + latitude.toPlainString() + ", " + longitude.toPlainString() + ')';
    }
}
