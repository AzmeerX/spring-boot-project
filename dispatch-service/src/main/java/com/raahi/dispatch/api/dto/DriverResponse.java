package com.raahi.dispatch.api.dto;

import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.GeoPoint;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Driver representation returned by the API.
 *
 * <p>A driver without a position yet returns {@code "location": null} rather than
 * zeros: zero degrees is a real place in the Gulf of Guinea and must never be
 * mistaken for "unknown".</p>
 */
public class DriverResponse {

    private final String driverId;
    private final String name;
    private final VehicleView vehicle;
    private final String status;
    private final Location location;
    private final String geoCell;
    private final Instant locationUpdatedAt;
    private final String activeTripId;
    private final Instant createdAt;
    private final Instant updatedAt;

    private DriverResponse(Driver driver) {
        this.driverId = driver.getDriverId().toString();
        this.name = driver.getName();
        this.vehicle = new VehicleView(driver);
        this.status = driver.getStatus().name();
        this.location = driver.hasLocation() ? new Location(driver.location()) : null;
        this.geoCell = driver.getGeoCell();
        this.locationUpdatedAt = driver.getLocationUpdatedAt();
        this.activeTripId = driver.getActiveTripId() == null ? null : driver.getActiveTripId().toString();
        this.createdAt = driver.getCreatedAt();
        this.updatedAt = driver.getUpdatedAt();
    }

    public static DriverResponse from(Driver driver) {
        return new DriverResponse(driver);
    }

    public String getDriverId() {
        return driverId;
    }

    public String getName() {
        return name;
    }

    public VehicleView getVehicle() {
        return vehicle;
    }

    public String getStatus() {
        return status;
    }

    public Location getLocation() {
        return location;
    }

    public String getGeoCell() {
        return geoCell;
    }

    public Instant getLocationUpdatedAt() {
        return locationUpdatedAt;
    }

    public String getActiveTripId() {
        return activeTripId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    /** Vehicle details as exposed to riders. */
    public static class VehicleView {

        private final String type;
        private final String model;
        private final String plateNumber;
        private final String color;

        VehicleView(Driver driver) {
            this.type = driver.getVehicle().getType().name();
            this.model = driver.getVehicle().getModel();
            this.plateNumber = driver.getVehicle().getPlateNumber();
            this.color = driver.getVehicle().getColor();
        }

        public String getType() {
            return type;
        }

        public String getModel() {
            return model;
        }

        public String getPlateNumber() {
            return plateNumber;
        }

        public String getColor() {
            return color;
        }
    }

    /** A coordinate pair. */
    public static class Location {

        private final BigDecimal latitude;
        private final BigDecimal longitude;

        Location(GeoPoint point) {
            this.latitude = point.getLatitude();
            this.longitude = point.getLongitude();
        }

        public BigDecimal getLatitude() {
            return latitude;
        }

        public BigDecimal getLongitude() {
            return longitude;
        }
    }
}
