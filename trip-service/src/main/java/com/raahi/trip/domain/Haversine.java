package com.raahi.trip.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Great-circle distance on a spherical Earth (Haversine formula).
 *
 * <p>Kept as a pure, stateless function so it can be reasoned about and tested
 * without a Spring context. Distances are rounded to 2 decimal places
 * (10 metre resolution), which is well inside the accuracy of a spherical
 * Earth model and keeps the stored fare reproducible.</p>
 *
 * <p>Formula:</p>
 * <pre>
 *   a = sin²(Δφ/2) + cos φ1 · cos φ2 · sin²(Δλ/2)
 *   c = 2 · atan2(√a, √(1−a))
 *   d = R · c
 * </pre>
 * <p>{@code atan2} is used instead of {@code asin} because it stays numerically
 * stable for antipodal points and short hops alike.</p>
 */
public final class Haversine {

    /** Mean Earth radius in kilometres (IUGG). */
    public static final double EARTH_RADIUS_KM = 6371.0088;

    public static final int DISTANCE_SCALE = 2;

    private Haversine() {
    }

    public static BigDecimal distanceKm(GeoPoint from, GeoPoint to) {
        if (from == null || to == null) {
            throw new IllegalArgumentException("Both origin and destination are required");
        }
        double lat1 = Math.toRadians(from.getLatitude().doubleValue());
        double lon1 = Math.toRadians(from.getLongitude().doubleValue());
        double lat2 = Math.toRadians(to.getLatitude().doubleValue());
        double lon2 = Math.toRadians(to.getLongitude().doubleValue());

        double deltaLat = lat2 - lat1;
        double deltaLon = lon2 - lon1;

        double sinLat = Math.sin(deltaLat / 2d);
        double sinLon = Math.sin(deltaLon / 2d);

        double a = sinLat * sinLat + Math.cos(lat1) * Math.cos(lat2) * sinLon * sinLon;
        // Guard against floating point drift pushing `a` outside [0, 1].
        double clamped = Math.min(1d, Math.max(0d, a));
        double c = 2d * Math.atan2(Math.sqrt(clamped), Math.sqrt(1d - clamped));

        return BigDecimal.valueOf(EARTH_RADIUS_KM * c)
                .setScale(DISTANCE_SCALE, RoundingMode.HALF_UP);
    }
}
