package com.raahi.dispatch.repository;

import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Driver persistence port.
 *
 * <p>Every write is guarded by the driver {@code revision} the caller read and
 * stores {@code revision + 1}. The write methods return {@code false} instead of
 * throwing when that condition fails, because "somebody changed this driver
 * first" is an expected outcome of concurrent driver traffic, not an error: the
 * caller re-reads the fresh state, re-plans and retries a bounded number of
 * times. Nothing may write a driver without this guard — that is what stops a
 * stale snapshot from rewriting {@code geoCell} / {@code availabilityKey}.</p>
 */
public interface DriverRepository {

    Optional<Driver> findById(UUID driverId);

    /**
     * Inserts a new driver.
     *
     * @throws com.raahi.dispatch.domain.exception.DriverAlreadyExistsException
     *         when the id is taken
     */
    void create(Driver driver);

    /**
     * Persists a driver-controlled status change (AVAILABLE / OFFLINE), guarded
     * by the status and revision the caller read.
     *
     * @return false when the stored status is no longer {@code expectedStatus}
     *         or the revision moved on
     */
    boolean saveAvailability(Driver driver, DriverStatus expectedStatus, long expectedRevision);

    /**
     * Persists a location update, guarded by the revision the caller read. The
     * revision guard also covers the previously read location timestamp: any
     * concurrent mutation (location, availability, reservation, transition)
     * changes the revision, so an out-of-order or stale write cannot land.
     *
     * @return false when another mutation landed first
     */
    boolean saveLocation(Driver driver, long expectedRevision);

    /**
     * Queries the sparse availability index for every AVAILABLE driver in the
     * given geohash cells.
     */
    List<Driver> findAvailableInCells(Collection<String> geoCells);
}
