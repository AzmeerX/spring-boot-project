package com.raahi.trip.api.dto;

import com.raahi.trip.domain.GeoPoint;
import com.raahi.trip.domain.Trip;
import com.raahi.trip.domain.TripStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Representation of a trip returned by the API.
 *
 * <p>Deliberately a separate type from the JPA entity: the persistence model
 * can evolve (extra columns, associations, optimistic-lock versions) without
 * silently changing the public contract.</p>
 */
public class TripResponse {

    private final String id;
    private final String riderId;
    private final TripStatus status;
    private final Location pickup;
    private final Location dropoff;
    private final BigDecimal distanceKm;
    private final BigDecimal estimatedDurationMinutes;
    private final Fare fare;
    private final Instant requestedAt;
    private final Instant updatedAt;
    private final Instant cancelledAt;
    private final String cancellationReason;
    private final String dispatchStatus;
    private final String assignedDriverId;
    private final Instant assignedAt;
    private final Instant completedAt;
    private final String dispatchFailureReason;
    private final List<TripStatus> allowedNextStatuses;

    private TripResponse(Trip trip) {
        this.id = trip.getId().toString();
        this.riderId = trip.getRiderId().toString();
        this.status = trip.getStatus();
        this.pickup = Location.from(trip.getPickup());
        this.dropoff = Location.from(trip.getDropoff());
        this.distanceKm = trip.getDistanceKm();
        this.estimatedDurationMinutes = trip.getEstimatedDurationMinutes();
        this.fare = new Fare(trip.getFareAmount(), trip.getCurrency());
        this.requestedAt = trip.getRequestedAt();
        this.updatedAt = trip.getUpdatedAt();
        this.cancelledAt = trip.getCancelledAt();
        this.cancellationReason = trip.getCancellationReason();
        this.dispatchStatus = trip.getDispatchStatus() == null ? null : trip.getDispatchStatus().name();
        this.assignedDriverId = trip.getAssignedDriverId() == null ? null : trip.getAssignedDriverId().toString();
        this.assignedAt = trip.getAssignedAt();
        this.completedAt = trip.getCompletedAt();
        this.dispatchFailureReason = trip.getDispatchFailureReason();
        this.allowedNextStatuses = new ArrayList<>(trip.getStatus().allowedNextStatuses());
    }

    public static TripResponse from(Trip trip) {
        return new TripResponse(trip);
    }

    public String getId() {
        return id;
    }

    public String getRiderId() {
        return riderId;
    }

    public String getDispatchStatus() {
        return dispatchStatus;
    }

    public String getAssignedDriverId() {
        return assignedDriverId;
    }

    public Instant getAssignedAt() {
        return assignedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public String getDispatchFailureReason() {
        return dispatchFailureReason;
    }

    public TripStatus getStatus() {
        return status;
    }

    public Location getPickup() {
        return pickup;
    }

    public Location getDropoff() {
        return dropoff;
    }

    public BigDecimal getDistanceKm() {
        return distanceKm;
    }

    public BigDecimal getEstimatedDurationMinutes() {
        return estimatedDurationMinutes;
    }

    public Fare getFare() {
        return fare;
    }

    public Instant getRequestedAt() {
        return requestedAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Instant getCancelledAt() {
        return cancelledAt;
    }

    public String getCancellationReason() {
        return cancellationReason;
    }

    /**
     * Statuses this trip may legally move to next, so a client can drive the
     * UI without hard-coding the lifecycle.
     */
    public List<TripStatus> getAllowedNextStatuses() {
        return allowedNextStatuses;
    }

    /** A coordinate pair in the API representation. */
    public static class Location {

        private final BigDecimal latitude;
        private final BigDecimal longitude;

        Location(BigDecimal latitude, BigDecimal longitude) {
            this.latitude = latitude;
            this.longitude = longitude;
        }

        static Location from(GeoPoint point) {
            return new Location(point.getLatitude(), point.getLongitude());
        }

        public BigDecimal getLatitude() {
            return latitude;
        }

        public BigDecimal getLongitude() {
            return longitude;
        }
    }

    /** A monetary amount with its ISO 4217 currency. */
    public static class Fare {

        private final BigDecimal amount;
        private final String currency;

        Fare(BigDecimal amount, String currency) {
            this.amount = amount;
            this.currency = currency;
        }

        public BigDecimal getAmount() {
            return amount;
        }

        public String getCurrency() {
            return currency;
        }
    }
}
