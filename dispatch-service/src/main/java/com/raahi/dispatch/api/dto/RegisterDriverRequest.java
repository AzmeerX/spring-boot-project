package com.raahi.dispatch.api.dto;

import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.Vehicle;

import javax.validation.Valid;
import javax.validation.constraints.DecimalMax;
import javax.validation.constraints.DecimalMin;
import javax.validation.constraints.Digits;
import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;

/**
 * Body of {@code POST /api/v1/drivers}.
 *
 * <p>The id is optional: a client that already knows the driver id (e.g. after a
 * retry) can supply it, and the duplicate check turns a retry into a clean 409.
 * Latitude and longitude must be supplied together — a half position is not a
 * position.</p>
 */
public class RegisterDriverRequest {

    private UUID driverId;

    @NotBlank(message = "is required")
    @Size(max = 120, message = "must be at most 120 characters")
    private String name;

    @NotNull(message = "is required")
    @Valid
    private VehicleDto vehicle;

    @DecimalMin(value = "-90.0", message = "must be greater than or equal to -90")
    @DecimalMax(value = "90.0", message = "must be less than or equal to 90")
    @Digits(integer = 3, fraction = 6, message = "must have at most 6 decimal places")
    private BigDecimal latitude;

    @DecimalMin(value = "-180.0", message = "must be greater than or equal to -180")
    @DecimalMax(value = "180.0", message = "must be less than or equal to 180")
    @Digits(integer = 3, fraction = 6, message = "must have at most 6 decimal places")
    private BigDecimal longitude;

    /** Optional initial status; OFFLINE when omitted. */
    private DriverStatus status;

    public boolean hasCompleteLocation() {
        return (latitude == null) == (longitude == null);
    }

    public UUID getDriverId() {
        return driverId;
    }

    public void setDriverId(UUID driverId) {
        this.driverId = driverId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public VehicleDto getVehicle() {
        return vehicle;
    }

    public void setVehicle(VehicleDto vehicle) {
        this.vehicle = vehicle;
    }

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

    public DriverStatus getStatus() {
        return status;
    }

    public void setStatus(DriverStatus status) {
        this.status = status;
    }

    /** Nested vehicle payload. */
    public static class VehicleDto {

        @NotNull(message = "is required")
        private Vehicle.Type type;

        @NotBlank(message = "is required")
        @Size(max = 60)
        private String model;

        @NotBlank(message = "is required")
        @Size(max = 20)
        private String plateNumber;

        @NotBlank(message = "is required")
        @Size(max = 30)
        private String color;

        public Vehicle toDomain() {
            return new Vehicle(type, model, plateNumber, color);
        }

        public Vehicle.Type getType() {
            return type;
        }

        public void setType(Vehicle.Type type) {
            this.type = type;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model;
        }

        public String getPlateNumber() {
            return plateNumber;
        }

        public void setPlateNumber(String plateNumber) {
            this.plateNumber = plateNumber;
        }

        public String getColor() {
            return color;
        }

        public void setColor(String color) {
            this.color = color;
        }
    }
}
