package com.raahi.trip.domain;

import javax.persistence.Column;
import javax.persistence.Embeddable;
import java.math.BigDecimal;
import java.util.Objects;

/**
 * An immutable WGS-84 coordinate pair.
 *
 * <p>Range validation lives in the value object itself, so an out-of-range
 * coordinate cannot exist in the domain even if a caller bypasses the API
 * layer. The API layer additionally reports the violation as a field error
 * before the domain is reached.</p>
 */
@Embeddable
public class GeoPoint {

    public static final BigDecimal MIN_LATITUDE = new BigDecimal("-90");
    public static final BigDecimal MAX_LATITUDE = new BigDecimal("90");
    public static final BigDecimal MIN_LONGITUDE = new BigDecimal("-180");
    public static final BigDecimal MAX_LONGITUDE = new BigDecimal("180");

    @Column(name = "latitude")
    private BigDecimal latitude;

    @Column(name = "longitude")
    private BigDecimal longitude;

    /** Required by JPA. */
    protected GeoPoint() {
    }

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

    public BigDecimal getLatitude() {
        return latitude;
    }

    public BigDecimal getLongitude() {
        return longitude;
    }

    /**
     * @return true when both coordinates describe exactly the same point.
     */
    public boolean isSameAs(GeoPoint other) {
        return other != null
                && latitude.compareTo(other.latitude) == 0
                && longitude.compareTo(other.longitude) == 0;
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
        return latitude.compareTo(geoPoint.latitude) == 0
                && longitude.compareTo(geoPoint.longitude) == 0;
    }

    @Override
    public int hashCode() {
        return Objects.hash(latitude.stripTrailingZeros(), longitude.stripTrailingZeros());
    }

    @Override
    public String toString() {
        return "GeoPoint{lat=" + latitude + ", lon=" + longitude + '}';
    }
}
