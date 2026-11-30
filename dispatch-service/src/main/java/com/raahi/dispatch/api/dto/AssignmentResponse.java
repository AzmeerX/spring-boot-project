package com.raahi.dispatch.api.dto;

import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.service.DispatchResult;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Assignment representation returned by the internal dispatch API.
 *
 * <p>The driver is embedded so the caller (the Trip Service, or a demo script)
 * gets everything it needs in one round trip: riders must be shown the car and
 * its ETA, not just an opaque id.</p>
 */
public class AssignmentResponse {

    private final String tripId;
    private final String driverId;
    private final String status;
    private final DriverView driver;
    private final Location pickup;
    private final BigDecimal radiusKm;
    private final BigDecimal distanceKm;
    private final Instant assignedAt;
    private final Instant updatedAt;
    private final Instant acceptedAt;
    private final Instant cancelledAt;
    private final Instant completedAt;
    private final List<String> allowedNextStatuses;

    private AssignmentResponse(DispatchResult result) {
        Assignment assignment = result.getAssignment();
        Driver driver = result.getDriver();
        this.tripId = assignment.getTripId().toString();
        this.driverId = assignment.getDriverId().toString();
        this.status = assignment.getStatus().name();
        this.driver = new DriverView(driver);
        this.pickup = new Location(assignment.pickup());
        this.radiusKm = assignment.getRadiusKm();
        this.distanceKm = result.getDistanceKm();
        this.assignedAt = assignment.getAssignedAt();
        this.updatedAt = assignment.getUpdatedAt();
        this.acceptedAt = assignment.getAcceptedAt();
        this.cancelledAt = assignment.getCancelledAt();
        this.completedAt = assignment.getCompletedAt();
        this.allowedNextStatuses = new ArrayList<>();
        assignment.getStatus().allowedNextStatuses()
                .forEach(next -> allowedNextStatuses.add(next.name()));
    }

    public static AssignmentResponse from(DispatchResult result) {
        return new AssignmentResponse(result);
    }

    public String getTripId() {
        return tripId;
    }

    public String getDriverId() {
        return driverId;
    }

    public String getStatus() {
        return status;
    }

    public DriverView getDriver() {
        return driver;
    }

    public Location getPickup() {
        return pickup;
    }

    public BigDecimal getRadiusKm() {
        return radiusKm;
    }

    public BigDecimal getDistanceKm() {
        return distanceKm;
    }

    public Instant getAssignedAt() {
        return assignedAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getAcceptedAt() {
        return acceptedAt;
    }

    public Instant getCancelledAt() {
        return cancelledAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    /** Statuses this assignment may move to next, so callers need not hardcode the lifecycle. */
    public List<String> getAllowedNextStatuses() {
        return allowedNextStatuses;
    }

    /** The assigned driver, as the caller needs to see it. */
    public static class DriverView {

        private final String driverId;
        private final String name;
        private final DriverResponse.VehicleView vehicle;
        private final String status;
        private final Location location;

        DriverView(Driver driver) {
            this.driverId = driver.getDriverId().toString();
            this.name = driver.getName();
            this.vehicle = new DriverResponse.VehicleView(driver);
            this.status = driver.getStatus().name();
            this.location = driver.hasLocation() ? new Location(driver.location()) : null;
        }

        public String getDriverId() {
            return driverId;
        }

        public String getName() {
            return name;
        }

        public DriverResponse.VehicleView getVehicle() {
            return vehicle;
        }

        public String getStatus() {
            return status;
        }

        public Location getLocation() {
            return location;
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
