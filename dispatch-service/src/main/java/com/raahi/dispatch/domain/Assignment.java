package com.raahi.dispatch.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * The durable record of "driver X was given trip Y".
 *
 * <p>Keyed by {@code tripId}, which is what makes an assignment idempotent per
 * trip: the primary key itself is the uniqueness constraint, so two dispatchers
 * racing on the same trip cannot both create a record — DynamoDB rejects the
 * second {@code Put} with a conditional check failure.</p>
 */
public class Assignment {

    private UUID tripId;
    private UUID driverId;
    private AssignmentStatus status;

    /** SHA-256 of the request that created it; a mismatch means "different trip request". */
    private String requestFingerprint;

    private BigDecimal pickupLatitude;
    private BigDecimal pickupLongitude;
    private BigDecimal radiusKm;

    private Instant assignedAt;
    private Instant updatedAt;
    private Instant acceptedAt;
    private Instant cancelledAt;
    private Instant completedAt;

    protected Assignment() {
    }

    private Assignment(UUID tripId,
                       UUID driverId,
                       AssignmentStatus status,
                       String requestFingerprint,
                       BigDecimal pickupLatitude,
                       BigDecimal pickupLongitude,
                       BigDecimal radiusKm,
                       Instant assignedAt) {
        this.tripId = tripId;
        this.driverId = driverId;
        this.status = status;
        this.requestFingerprint = requestFingerprint;
        this.pickupLatitude = pickupLatitude;
        this.pickupLongitude = pickupLongitude;
        this.radiusKm = radiusKm;
        this.assignedAt = assignedAt;
        this.updatedAt = assignedAt;
    }

    public static Assignment assigned(UUID tripId,
                                      UUID driverId,
                                      String requestFingerprint,
                                      GeoPoint pickup,
                                      BigDecimal radiusKm,
                                      Instant now) {
        return new Assignment(tripId, driverId, AssignmentStatus.ASSIGNED, requestFingerprint,
                pickup.getLatitude(), pickup.getLongitude(), radiusKm, now);
    }

    /**
     * Rehydrates an assignment from storage (see {@link #assigned} for the
     * creation path). Used only by the repository.
     */
    public static Assignment rehydrate(UUID tripId,
                                       UUID driverId,
                                       AssignmentStatus status,
                                       String requestFingerprint,
                                       BigDecimal pickupLatitude,
                                       BigDecimal pickupLongitude,
                                       BigDecimal radiusKm,
                                       Instant assignedAt,
                                       Instant updatedAt,
                                       Instant acceptedAt,
                                       Instant cancelledAt,
                                       Instant completedAt) {
        Assignment assignment = new Assignment(tripId, driverId, status, requestFingerprint,
                pickupLatitude, pickupLongitude, radiusKm, assignedAt);
        assignment.updatedAt = updatedAt;
        assignment.acceptedAt = acceptedAt;
        assignment.cancelledAt = cancelledAt;
        assignment.completedAt = completedAt;
        return assignment;
    }

    public void accept(Instant now) {
        this.status = AssignmentStatus.ACCEPTED;
        this.acceptedAt = now;
        this.updatedAt = now;
    }

    public void cancel(Instant now) {
        this.status = AssignmentStatus.CANCELLED;
        this.cancelledAt = now;
        this.updatedAt = now;
    }

    public void complete(Instant now) {
        this.status = AssignmentStatus.COMPLETED;
        this.completedAt = now;
        this.updatedAt = now;
    }

    public boolean matches(String fingerprint) {
        return requestFingerprint != null && requestFingerprint.equals(fingerprint);
    }

    /** Field-by-field replica, used to plan a transition against a known state. */
    public Assignment copy() {
        return rehydrate(tripId, driverId, status, requestFingerprint,
                pickupLatitude, pickupLongitude, radiusKm,
                assignedAt, updatedAt, acceptedAt, cancelledAt, completedAt);
    }

    public GeoPoint pickup() {
        return new GeoPoint(pickupLatitude, pickupLongitude);
    }

    public UUID getTripId() {
        return tripId;
    }

    public UUID getDriverId() {
        return driverId;
    }

    public AssignmentStatus getStatus() {
        return status;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public BigDecimal getPickupLatitude() {
        return pickupLatitude;
    }

    public BigDecimal getPickupLongitude() {
        return pickupLongitude;
    }

    public BigDecimal getRadiusKm() {
        return radiusKm;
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

    @Override
    public String toString() {
        return "Assignment{trip=" + tripId + ", driver=" + driverId + ", " + status + '}';
    }
}
