package com.raahi.dispatch.api.dto;

import javax.validation.constraints.DecimalMax;
import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.Digits;
import javax.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * Body of {@code POST /internal/v1/dispatch/assignments}.
 *
 * <p>{@code radiusKm} is optional; when absent the configured default is used.
 * The upper bound is enforced by the service against configuration, not by a
 * hardcoded annotation, so the limit can be tuned per environment.</p>
 */
public class AssignmentRequest {

    @NotNull(message = "is required")
    private UUID tripId;

    @NotNull(message = "is required")
    @DecimalMin(value = "-90.0", message = "must be greater than or equal to -90")
    @DecimalMax(value = "90.0", message = "must be less than or equal to 90")
    @Digits(integer = 3, fraction = 6, message = "must have at most 6 decimal places")
    private BigDecimal pickupLatitude;

    @NotNull(message = "is required")
    @DecimalMin(value = "-180.0", message = "must be greater than or equal to -180")
    @DecimalMax(value = "180.0", message = "must be less than or equal to 180")
    @Digits(integer = 3, fraction = 6, message = "must have at most 6 decimal places")
    private BigDecimal pickupLongitude;

    @DecimalMin(value = "0.1", message = "must be at least 0.1")
    @Digits(integer = 3, fraction = 2, message = "must have at most 2 decimal places")
    private BigDecimal radiusKm;

    public UUID getTripId() {
        return tripId;
    }

    public void setTripId(UUID tripId) {
        this.tripId = tripId;
    }

    public BigDecimal getPickupLatitude() {
        return pickupLatitude;
    }

    public void setPickupLatitude(BigDecimal pickupLatitude) {
        this.pickupLatitude = pickupLatitude;
    }

    public BigDecimal getPickupLongitude() {
        return pickupLongitude;
    }

    public void setPickupLongitude(BigDecimal pickupLongitude) {
        this.pickupLongitude = pickupLongitude;
    }

    public BigDecimal getRadiusKm() {
        return radiusKm;
    }

    public void setRadiusKm(BigDecimal radiusKm) {
        this.radiusKm = radiusKm;
    }
}
