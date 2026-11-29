package com.raahi.trip.api.dto;

import javax.validation.constraints.DecimalMax;
import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.Digits;
import javax.validation.constraints.NotNull;
import java.math.BigDecimal;

/**
 * Body of {@code POST /api/v1/trips}.
 *
 * <p>Bean Validation covers shape (presence, ranges, precision); semantic rules
 * that need the whole object (pickup == dropoff) are enforced in the domain.</p>
 */
public class CreateTripRequest {

    @NotNull(message = "is required")
    private java.util.UUID riderId;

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

    @NotNull(message = "is required")
    @DecimalMin(value = "-90.0", message = "must be greater than or equal to -90")
    @DecimalMax(value = "90.0", message = "must be less than or equal to 90")
    @Digits(integer = 3, fraction = 6, message = "must have at most 6 decimal places")
    private BigDecimal dropoffLatitude;

    @NotNull(message = "is required")
    @DecimalMin(value = "-180.0", message = "must be greater than or equal to -180")
    @DecimalMax(value = "180.0", message = "must be less than or equal to 180")
    @Digits(integer = 3, fraction = 6, message = "must have at most 6 decimal places")
    private BigDecimal dropoffLongitude;

    public java.util.UUID getRiderId() {
        return riderId;
    }

    public void setRiderId(java.util.UUID riderId) {
        this.riderId = riderId;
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

    public BigDecimal getDropoffLatitude() {
        return dropoffLatitude;
    }

    public void setDropoffLatitude(BigDecimal dropoffLatitude) {
        this.dropoffLatitude = dropoffLatitude;
    }

    public BigDecimal getDropoffLongitude() {
        return dropoffLongitude;
    }

    public void setDropoffLongitude(BigDecimal dropoffLongitude) {
        this.dropoffLongitude = dropoffLongitude;
    }
}
