package com.raahi.dispatch.api.dto;

import com.raahi.dispatch.domain.DriverCandidate;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * One entry of {@code GET /api/v1/drivers/nearby}: a driver plus the exact
 * distance that decided its rank. The response is a flat array, already sorted
 * by distance and then by driver id, so the client does not have to re-sort.
 */
public class NearbyDriverResponse {

    private final String driverId;
    private final String name;
    private final DriverResponse.VehicleView vehicle;
    private final BigDecimal distanceKm;
    private final BigDecimal latitude;
    private final BigDecimal longitude;
    private final Instant locationUpdatedAt;

    private NearbyDriverResponse(DriverCandidate candidate) {
        this.driverId = candidate.getDriver().getDriverId().toString();
        this.name = candidate.getDriver().getName();
        this.vehicle = new DriverResponse.VehicleView(candidate.getDriver());
        this.distanceKm = candidate.getDistanceKm();
        this.latitude = candidate.getDriver().getLatitude();
        this.longitude = candidate.getDriver().getLongitude();
        this.locationUpdatedAt = candidate.getDriver().getLocationUpdatedAt();
    }

    public static NearbyDriverResponse from(DriverCandidate candidate) {
        return new NearbyDriverResponse(candidate);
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

    public BigDecimal getDistanceKm() {
        return distanceKm;
    }

    public BigDecimal getLatitude() {
        return latitude;
    }

    public BigDecimal getLongitude() {
        return longitude;
    }

    public Instant getLocationUpdatedAt() {
        return locationUpdatedAt;
    }
}
