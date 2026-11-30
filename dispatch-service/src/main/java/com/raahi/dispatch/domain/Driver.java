package com.raahi.dispatch.domain;

import com.raahi.dispatch.domain.exception.InvalidDriverStateException;
import com.raahi.dispatch.domain.exception.InvalidRequestException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A driver and its live dispatch state.
 *
 * <p>Mutable because it is a read-modify-write projection of a DynamoDB item,
 * but every mutation goes through a method that enforces the state rules, so
 * the object cannot hold a combination the API would not allow. The database
 * enforces the same rules with conditional expressions — this is the readable
 * copy, DynamoDB is the authoritative one.</p>
 */
public class Driver {

    /** Availability index key prefix; only AVAILABLE drivers carry the attribute. */
    public static final String AVAILABLE_PREFIX = "AVAILABLE#";

    private UUID driverId;
    private String name;
    private Vehicle vehicle;
    private DriverStatus status;

    private BigDecimal latitude;
    private BigDecimal longitude;
    private String geoCell;
    private Instant locationUpdatedAt;

    private UUID activeTripId;
    private Instant createdAt;
    private Instant updatedAt;

    /**
     * Optimistic-concurrency version of this item. Every write that changes a
     * driver requires the revision it read and stores {@code revision + 1}, so a
     * writer holding an older snapshot can never overwrite newer state — in
     * particular it can never rewrite {@code geoCell} / {@code availabilityKey}
     * from a position that has since moved. Items written before M2 landed carry
     * no attribute; they read as revision 0 and are initialised atomically by the
     * first conditional write.
     */
    private long revision;

    protected Driver() {
    }

    private Driver(UUID driverId,
                   String name,
                   Vehicle vehicle,
                   DriverStatus status,
                   BigDecimal latitude,
                   BigDecimal longitude,
                   String geoCell,
                   Instant locationUpdatedAt,
                   UUID activeTripId,
                   Instant createdAt,
                   Instant updatedAt,
                   long revision) {
        this.driverId = driverId;
        this.name = name;
        this.vehicle = vehicle;
        this.status = status;
        this.latitude = latitude;
        this.longitude = longitude;
        this.geoCell = geoCell;
        this.locationUpdatedAt = locationUpdatedAt;
        this.activeTripId = activeTripId;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.revision = revision;
    }

    /**
     * Registers a driver. A driver that starts AVAILABLE must already have a
     * location, otherwise it could be matched but never ranked.
     */
    public static Driver register(UUID driverId,
                                  String name,
                                  Vehicle vehicle,
                                  DriverStatus initialStatus,
                                  GeoPoint location,
                                  String geoCell,
                                  Instant now) {
        Objects.requireNonNull(driverId, "driverId");
        if (name == null || name.trim().isEmpty()) {
            throw new InvalidRequestException("Driver name is required");
        }
        Objects.requireNonNull(vehicle, "vehicle");
        Objects.requireNonNull(now, "now");
        DriverStatus status = initialStatus == null ? DriverStatus.OFFLINE : initialStatus;
        if (status != DriverStatus.OFFLINE && status != DriverStatus.AVAILABLE) {
            throw new InvalidDriverStateException(
                    "A driver can only be registered as OFFLINE or AVAILABLE, not " + status);
        }
        if (status == DriverStatus.AVAILABLE && location == null) {
            throw new InvalidDriverStateException("A driver cannot be AVAILABLE without a location");
        }
        return new Driver(driverId, name.trim(), vehicle, status,
                location == null ? null : location.getLatitude(),
                location == null ? null : location.getLongitude(),
                location == null ? null : geoCell,
                location == null ? null : now,
                null, now, now, 0L);
    }

    /**
     * Rehydrates a driver from storage.
     *
     * <p>Bypasses the transition rules on purpose: the stored state is the
     * authoritative one, and replaying historical transitions on load is both
     * impossible (the DTO has no history) and wrong. Only the repository calls
     * this.</p>
     */
    public static Driver rehydrate(UUID driverId,
                                   String name,
                                   Vehicle vehicle,
                                   DriverStatus status,
                                   BigDecimal latitude,
                                   BigDecimal longitude,
                                   String geoCell,
                                   Instant locationUpdatedAt,
                                   UUID activeTripId,
                                   Instant createdAt,
                                   Instant updatedAt,
                                   long revision) {
        return new Driver(driverId, name, vehicle, status, latitude, longitude, geoCell,
                locationUpdatedAt, activeTripId, createdAt, updatedAt, revision);
    }

    /** Driver-initiated: go online. Requires a known location. */
    public void goAvailable(Instant now) {
        if (!status.canGoOffline()) {
            throw new InvalidDriverStateException(
                    "Driver " + driverId + " is " + status + " and cannot become AVAILABLE; "
                            + "finish or release the current trip first");
        }
        if (latitude == null || longitude == null) {
            throw new InvalidDriverStateException(
                    "Driver " + driverId + " has no location yet; update the location before going AVAILABLE");
        }
        this.status = DriverStatus.AVAILABLE;
        this.updatedAt = now;
    }

    /** Driver-initiated: go offline. Refused while reserved or on a trip. */
    public void goOffline(Instant now) {
        if (!status.canGoOffline()) {
            throw new InvalidDriverStateException(
                    "Driver " + driverId + " is " + status + " and cannot go OFFLINE"
                            + (activeTripId == null ? "" : "; active trip " + activeTripId));
        }
        this.status = DriverStatus.OFFLINE;
        this.updatedAt = now;
    }

    /** Location updates never touch status, reservation or assignment state. */
    public void updateLocation(GeoPoint point, String geoCell, Instant locationTimestamp, Instant now) {
        Objects.requireNonNull(point, "point");
        this.latitude = point.getLatitude();
        this.longitude = point.getLongitude();
        this.geoCell = geoCell;
        this.locationUpdatedAt = locationTimestamp;
        // `updatedAt` follows the server clock, not the device clock: a driver
        // reporting an old position must not make the record look older.
        this.updatedAt = now;
    }

    /** Field-by-field replica, used to plan a transition against a known state. */
    public Driver copy() {
        return new Driver(driverId, name, vehicle, status, latitude, longitude, geoCell,
                locationUpdatedAt, activeTripId, createdAt, updatedAt, revision);
    }

    public void reserve(UUID tripId, Instant now) {
        if (status != DriverStatus.AVAILABLE || activeTripId != null) {
            throw new InvalidDriverStateException("Driver " + driverId + " is not reservable (status " + status + ')');
        }
        this.status = DriverStatus.RESERVED;
        this.activeTripId = tripId;
        this.updatedAt = now;
    }

    public void acceptTrip(Instant now) {
        if (status != DriverStatus.RESERVED) {
            throw new InvalidDriverStateException("Driver " + driverId + " is not RESERVED (status " + status + ')');
        }
        this.status = DriverStatus.ON_TRIP;
        this.updatedAt = now;
    }

    public void release(UUID tripId, Instant now) {
        if (!status.isEngaged() || !Objects.equals(activeTripId, tripId)) {
            throw new InvalidDriverStateException(
                    "Driver " + driverId + " is not engaged with trip " + tripId + " (status " + status + ')');
        }
        this.status = DriverStatus.AVAILABLE;
        this.activeTripId = null;
        this.updatedAt = now;
    }

    /**
     * Value of the sparse availability index key, or {@code null} when the
     * driver must not appear in the index at all (offline, reserved, on a trip,
     * or without a location).
     */
    public String availabilityKey() {
        if (!status.isSearchable() || geoCell == null) {
            return null;
        }
        return AVAILABLE_PREFIX + geoCell;
    }

    public GeoPoint location() {
        if (latitude == null || longitude == null) {
            return null;
        }
        return new GeoPoint(latitude, longitude);
    }

    public boolean hasLocation() {
        return latitude != null && longitude != null;
    }

    public UUID getDriverId() {
        return driverId;
    }

    public String getName() {
        return name;
    }

    public Vehicle getVehicle() {
        return vehicle;
    }

    public DriverStatus getStatus() {
        return status;
    }

    public BigDecimal getLatitude() {
        return latitude;
    }

    public BigDecimal getLongitude() {
        return longitude;
    }

    public String getGeoCell() {
        return geoCell;
    }

    public Instant getLocationUpdatedAt() {
        return locationUpdatedAt;
    }

    public UUID getActiveTripId() {
        return activeTripId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public long getRevision() {
        return revision;
    }

    /**
     * Records the revision the store persisted after a successful conditional
     * write, so the in-memory object does not lag behind the item. Only the
     * repository calls this, and only after DynamoDB accepted the write.
     */
    public void applyRevision(long persistedRevision) {
        this.revision = persistedRevision;
    }

    @Override
    public String toString() {
        return "Driver{" + driverId + ", " + status + ", cell=" + geoCell
                + ", activeTrip=" + activeTripId + '}';
    }
}
