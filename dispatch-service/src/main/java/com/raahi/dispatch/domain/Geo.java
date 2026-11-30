package com.raahi.dispatch.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Geodesy helpers: great-circle distance and the bounding box of a search
 * radius. Pure functions, no state, no Spring.
 */
public final class Geo {

    /** Mean Earth radius in kilometres (IUGG). */
    public static final double EARTH_RADIUS_KM = 6371.0088;

    /** Kilometres per degree of latitude, on the same sphere. */
    public static final double KM_PER_DEGREE_LATITUDE = EARTH_RADIUS_KM * Math.PI / 180.0;

    public static final int DISTANCE_SCALE = 3;

    private Geo() {
    }

    /**
     * Haversine distance between two points, rounded to 3 decimals (metres).
     *
     * <p>{@code atan2} keeps antipodal and very short distances well defined;
     * the intermediate is clamped against floating-point drift.</p>
     */
    public static BigDecimal distanceKm(GeoPoint from, GeoPoint to) {
        if (from == null || to == null) {
            throw new IllegalArgumentException("Both points are required");
        }
        double lat1 = Math.toRadians(from.latitudeAsDouble());
        double lon1 = Math.toRadians(from.longitudeAsDouble());
        double lat2 = Math.toRadians(to.latitudeAsDouble());
        double lon2 = Math.toRadians(to.longitudeAsDouble());

        double sinLat = Math.sin((lat2 - lat1) / 2d);
        double sinLon = Math.sin((lon2 - lon1) / 2d);

        double a = sinLat * sinLat + Math.cos(lat1) * Math.cos(lat2) * sinLon * sinLon;
        double clamped = Math.min(1d, Math.max(0d, a));
        double c = 2d * Math.atan2(Math.sqrt(clamped), Math.sqrt(1d - clamped));

        return BigDecimal.valueOf(EARTH_RADIUS_KM * c).setScale(DISTANCE_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Axis-aligned bounding box that contains the whole search circle.
     *
     * <p>Degrees of longitude shrink with latitude, so the longitude half-span is
     * divided by {@code cos(latitude)}. Near the poles that factor explodes; the
     * span is capped at a full circle (180 degrees) instead.</p>
     */
    public static BoundingBox boundingBox(GeoPoint center, double radiusKm) {
        if (radiusKm <= 0) {
            throw new IllegalArgumentException("radiusKm must be positive");
        }
        double lat = center.latitudeAsDouble();
        double deltaLat = radiusKm / KM_PER_DEGREE_LATITUDE;

        double cosLat = Math.cos(Math.toRadians(lat));
        double deltaLon = Math.abs(cosLat) < 1e-9
                ? 180d
                : Math.min(180d, radiusKm / (KM_PER_DEGREE_LATITUDE * Math.abs(cosLat)));

        return new BoundingBox(
                Math.max(-90d, lat - deltaLat),
                Math.min(90d, lat + deltaLat),
                center.longitudeAsDouble() - deltaLon,
                center.longitudeAsDouble() + deltaLon);
    }

    /** Immutable axis-aligned box in degrees; longitudes may cross the antimeridian. */
    public static final class BoundingBox {

        private final double minLatitude;
        private final double maxLatitude;
        private final double minLongitude;
        private final double maxLongitude;

        public BoundingBox(double minLatitude, double maxLatitude, double minLongitude, double maxLongitude) {
            this.minLatitude = minLatitude;
            this.maxLatitude = maxLatitude;
            this.minLongitude = minLongitude;
            this.maxLongitude = maxLongitude;
        }

        public double getMinLatitude() {
            return minLatitude;
        }

        public double getMaxLatitude() {
            return maxLatitude;
        }

        public double getMinLongitude() {
            return minLongitude;
        }

        public double getMaxLongitude() {
            return maxLongitude;
        }
    }
}
