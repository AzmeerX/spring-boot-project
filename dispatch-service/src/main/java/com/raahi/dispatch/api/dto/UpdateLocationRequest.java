package com.raahi.dispatch.api.dto;

import javax.validation.constraints.DecimalMax;
import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.Digits;
import javax.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Instant;

/**
 * Body of {@code PUT /api/v1/drivers/{id}/location}.
 *
 * <p>The timestamp is optional (server time when absent) and exists so a device
 * that reconnects can report when the position was actually taken; the service
 * ignores positions older than the one already stored.</p>
 */
public class UpdateLocationRequest {

    @NotNull(message = "is required")
    @DecimalMin(value = "-90.0", message = "must be greater than or equal to -90")
    @DecimalMax(value = "90.0", message = "must be less than or equal to 90")
    @Digits(integer = 3, fraction = 6, message = "must have at most 6 decimal places")
    private BigDecimal latitude;

    @NotNull(message = "is required")
    @DecimalMin(value = "-180.0", message = "must be greater than or equal to -180")
    @DecimalMax(value = "180.0", message = "must be less than or equal to 180")
    @Digits(integer = 3, fraction = 6, message = "must have at most 6 decimal places")
    private BigDecimal longitude;

    private Instant timestamp;

    public BigDecimal getLatitude() {
        return latitude;
    }

    public void setLatitude(BigDecimal latitude) {
        this.latitude = latitude;
    }

    public BigDecimal getLongitude() {
        return longitude;
    }

    public void setLongitude(BigDecimal longitude) {
        this.longitude = longitude;
    }

    public Instant getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(Instant timestamp) {
        this.timestamp = timestamp;
    }
}
