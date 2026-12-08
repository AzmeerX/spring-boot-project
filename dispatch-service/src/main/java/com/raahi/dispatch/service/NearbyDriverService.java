package com.raahi.dispatch.service;

import com.raahi.dispatch.config.DispatchProperties;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverCandidate;
import com.raahi.dispatch.domain.Geo;
import com.raahi.dispatch.domain.GeoGrid;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.exception.InvalidRequestException;
import com.raahi.dispatch.metrics.DispatchMetrics;
import com.raahi.dispatch.repository.DriverRepository;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Nearby-driver search: geohash cells for candidate discovery, Haversine for
 * the exact answer.
 *
 * <p>Two filters in sequence, and the order matters:</p>
 * <ol>
 *   <li>the index narrows the table to the cells covering the search box — never
 *       a table scan;</li>
 *   <li>exact distance discards everything outside the radius, including
 *       drivers inside a covering cell but beyond the circle.</li>
 * </ol>
 *
 * <p>Drivers whose last position is older than the configured staleness window
 * are excluded: an ETA computed from a five-minute-old position promises
 * something the driver cannot deliver.</p>
 */
@Service
public class NearbyDriverService {

    private final DriverRepository drivers;
    private final DispatchProperties properties;
    private final Clock clock;
    private final DispatchMetrics metrics;

    public NearbyDriverService(DriverRepository drivers, DispatchProperties properties, Clock clock,
                               DispatchMetrics metrics) {
        this.drivers = drivers;
        this.properties = properties;
        this.clock = clock;
        this.metrics = metrics;
    }

    public List<DriverCandidate> findNearby(GeoPoint center, BigDecimal requestedRadiusKm) {
        metrics.nearbySearch();
        BigDecimal radiusKm = resolveRadius(requestedRadiusKm);
        DispatchProperties.Search search = properties.getSearch();

        Set<String> cells = GeoGrid.cellsCovering(center, radiusKm.doubleValue(),
                search.getCellPrecision(), search.getMaxCellsPerSearch());
        if (cells == null) {
            throw new InvalidRequestException("Search area for radius " + radiusKm.toPlainString()
                    + " km needs more than " + search.getMaxCellsPerSearch()
                    + " geo cells; reduce radiusKm");
        }

        Instant staleBefore = Instant.now(clock).minus(search.getStaleLocationAfter());
        List<DriverCandidate> candidates = new ArrayList<>();
        for (Driver driver : drivers.findAvailableInCells(cells)) {
            if (!driver.getStatus().isSearchable() || !driver.hasLocation()) {
                continue;
            }
            if (driver.getLocationUpdatedAt() == null || driver.getLocationUpdatedAt().isBefore(staleBefore)) {
                continue; // stale or unknown position
            }
            BigDecimal distance = Geo.distanceKm(center, driver.location());
            if (distance.compareTo(radiusKm) > 0) {
                continue; // inside the cell, outside the circle
            }
            candidates.add(new DriverCandidate(driver, distance));
        }
        Collections.sort(candidates);
        return candidates;
    }

    /**
     * Applies the configured default and the hard maximum. Rejecting an
     * oversized radius is deliberate: silently shrinking it would return a
     * misleading "no drivers" answer.
     */
    public BigDecimal resolveRadius(BigDecimal requestedRadiusKm) {
        DispatchProperties.Search search = properties.getSearch();
        BigDecimal radius = requestedRadiusKm == null ? search.getDefaultRadiusKm() : requestedRadiusKm;
        if (radius.signum() <= 0) {
            throw new InvalidRequestException("radiusKm must be greater than zero");
        }
        if (radius.compareTo(search.getMaxRadiusKm()) > 0) {
            throw new InvalidRequestException("radiusKm must not exceed "
                    + search.getMaxRadiusKm().toPlainString() + " km");
        }
        return radius;
    }
}
