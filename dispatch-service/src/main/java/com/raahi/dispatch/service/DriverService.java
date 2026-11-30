package com.raahi.dispatch.service;

import com.raahi.dispatch.config.DispatchProperties;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.Geohash;
import com.raahi.dispatch.domain.Vehicle;
import com.raahi.dispatch.domain.exception.ConcurrentUpdateException;
import com.raahi.dispatch.domain.exception.DriverNotFoundException;
import com.raahi.dispatch.domain.exception.InvalidRequestException;
import com.raahi.dispatch.repository.DriverRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * Driver registration, availability and location ingestion.
 *
 * <p>Writes are optimistic: the service reads, applies the domain rule, then
 * asks the repository to write with a condition on what it read. A lost race is
 * retried once and then reported, never silently overwritten.</p>
 */
@Service
public class DriverService {

    /** Tolerated clock skew for driver-reported position timestamps. */
    private static final Duration MAX_CLOCK_SKEW = Duration.ofMinutes(1);

    private static final int MAX_WRITE_ATTEMPTS = 3;

    private final DriverRepository drivers;
    private final DispatchProperties properties;
    private final Clock clock;

    public DriverService(DriverRepository drivers, DispatchProperties properties, Clock clock) {
        this.drivers = drivers;
        this.properties = properties;
        this.clock = clock;
    }

    public Driver register(UUID requestedId,
                           String name,
                           Vehicle vehicle,
                           DriverStatus initialStatus,
                           GeoPoint location) {
        UUID driverId = requestedId == null ? UUID.randomUUID() : requestedId;
        String geoCell = location == null ? null : cell(location);
        Driver driver = Driver.register(driverId, name, vehicle, initialStatus, location, geoCell, Instant.now(clock));
        drivers.create(driver);
        return driver;
    }

    public Driver get(UUID driverId) {
        return drivers.findById(driverId)
                .orElseThrow(() -> new DriverNotFoundException(driverId));
    }

    /**
     * Driver-controlled availability. Idempotent: asking for the state you are
     * already in returns the current record instead of failing.
     */
    public Driver setAvailability(UUID driverId, DriverStatus target) {
        if (target == null || (target != DriverStatus.AVAILABLE && target != DriverStatus.OFFLINE)) {
            throw new InvalidRequestException("Status must be AVAILABLE or OFFLINE; "
                    + "RESERVED and ON_TRIP are managed by dispatch");
        }

        for (int attempt = 0; attempt < MAX_WRITE_ATTEMPTS; attempt++) {
            Driver driver = get(driverId);
            if (driver.getStatus() == target) {
                return driver;
            }
            DriverStatus expected = driver.getStatus();
            long expectedRevision = driver.getRevision();
            Instant now = Instant.now(clock);
            if (target == DriverStatus.AVAILABLE) {
                driver.goAvailable(now);
            } else {
                driver.goOffline(now);
            }
            if (drivers.saveAvailability(driver, expected, expectedRevision)) {
                return driver;
            }
        }
        throw new ConcurrentUpdateException(
                "Driver " + driverId + " was updated concurrently; retry the request");
    }

    /**
     * Records a driver position.
     *
     * <p>An update that is older than the stored position is ignored rather than
     * applied: a device that reconnects and replays a queue must not teleport the
     * driver backwards. The current record is returned so the caller still sees a
     * consistent view.</p>
     */
    public Driver updateLocation(UUID driverId, GeoPoint location, Instant reportedAt) {
        Instant now = Instant.now(clock);
        Instant timestamp = reportedAt == null ? now : reportedAt;
        if (timestamp.isAfter(now.plus(MAX_CLOCK_SKEW))) {
            throw new InvalidRequestException("Location timestamp must not be in the future");
        }

        for (int attempt = 0; attempt < MAX_WRITE_ATTEMPTS; attempt++) {
            Driver driver = get(driverId);
            Instant previousTimestamp = driver.getLocationUpdatedAt();
            if (previousTimestamp != null && !timestamp.isAfter(previousTimestamp)) {
                return driver; // out of order, keep the newer position we already have
            }
            long expectedRevision = driver.getRevision();
            driver.updateLocation(location, cell(location), timestamp, now);
            if (drivers.saveLocation(driver, expectedRevision)) {
                return driver;
            }
        }
        throw new ConcurrentUpdateException(
                "Driver " + driverId + " location was updated concurrently; retry the request");
    }

    private String cell(GeoPoint point) {
        return Geohash.encode(point.latitudeAsDouble(), point.longitudeAsDouble(),
                properties.getSearch().getCellPrecision());
    }
}
