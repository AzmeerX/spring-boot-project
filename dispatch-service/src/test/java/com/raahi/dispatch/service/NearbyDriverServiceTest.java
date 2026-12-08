package com.raahi.dispatch.service;

import com.raahi.dispatch.config.DispatchProperties;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverCandidate;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.Vehicle;
import com.raahi.dispatch.domain.exception.InvalidRequestException;
import com.raahi.dispatch.repository.DriverRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class NearbyDriverServiceTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final GeoPoint PICKUP = GeoPoint.of(24.8607, 67.0011);
    private static final Vehicle VEHICLE = new Vehicle(Vehicle.Type.SEDAN, "Corolla", "KHI-1", "White");

    @Mock
    private DriverRepository drivers;

    @Mock
    private com.raahi.dispatch.metrics.DispatchMetrics metrics;

    private DispatchProperties properties;
    private NearbyDriverService service;

    @BeforeEach
    void setUp() {
        properties = new DispatchProperties();
        service = new NearbyDriverService(drivers, properties, Clock.fixed(NOW, ZoneOffset.UTC), metrics);
    }

    private Driver driverAt(String idSuffix, double latitude, double longitude, Instant locationAt,
                            DriverStatus status) {
        java.util.UUID id = java.util.UUID.fromString("1111111" + idSuffix + "-1111-4111-8111-111111111111");
        Driver driver = Driver.register(id, "Driver " + idSuffix, VEHICLE, null, null, null, NOW);
        driver.updateLocation(GeoPoint.of(latitude, longitude),
                com.raahi.dispatch.domain.Geohash.encode(latitude, longitude, 5), locationAt, locationAt);
        if (status == DriverStatus.AVAILABLE) {
            driver.goAvailable(locationAt);
        }
        return driver;
    }

    @Test
    @DisplayName("returns candidates sorted by distance and excludes the ones beyond the radius")
    void sortsByDistance() {
        Driver near = driverAt("1", 24.8617, 67.0011, NOW, DriverStatus.AVAILABLE);   // ~0.11 km
        Driver middle = driverAt("2", 24.8707, 67.0011, NOW, DriverStatus.AVAILABLE); // ~1.11 km
        Driver far = driverAt("3", 24.9607, 67.0011, NOW, DriverStatus.AVAILABLE);    // ~11 km
        given(drivers.findAvailableInCells(anyCollection())).willReturn(Arrays.asList(far, near, middle));

        List<DriverCandidate> candidates = service.findNearby(PICKUP, new BigDecimal("2"));

        assertThat(candidates).hasSize(2);
        assertThat(candidates.get(0).getDriver().getDriverId()).isEqualTo(near.getDriverId());
        assertThat(candidates.get(1).getDriver().getDriverId()).isEqualTo(middle.getDriverId());
        assertThat(candidates.get(0).getDistanceKm()).isLessThan(candidates.get(1).getDistanceKm());
    }

    @Test
    @DisplayName("drivers outside the radius are excluded even when their cell was queried")
    void excludesOutsideRadius() {
        Driver inside = driverAt("1", 24.8617, 67.0011, NOW, DriverStatus.AVAILABLE);
        Driver outside = driverAt("2", 24.8800, 67.0011, NOW, DriverStatus.AVAILABLE); // ~2.1 km
        given(drivers.findAvailableInCells(anyCollection())).willReturn(Arrays.asList(inside, outside));

        List<DriverCandidate> candidates = service.findNearby(PICKUP, new BigDecimal("1.5"));

        assertThat(candidates).extracting(c -> c.getDriver().getDriverId())
                .containsExactly(inside.getDriverId());
    }

    @Test
    @DisplayName("a stale position is not used for dispatch")
    void excludesStaleLocations() {
        Driver fresh = driverAt("1", 24.8617, 67.0011, NOW, DriverStatus.AVAILABLE);
        Driver stale = driverAt("2", 24.8618, 67.0011, NOW.minusSeconds(3600), DriverStatus.AVAILABLE);
        given(drivers.findAvailableInCells(anyCollection())).willReturn(Arrays.asList(fresh, stale));

        List<DriverCandidate> candidates = service.findNearby(PICKUP, new BigDecimal("2"));

        assertThat(candidates).extracting(c -> c.getDriver().getDriverId())
                .containsExactly(fresh.getDriverId());
    }

    @Test
    @DisplayName("a driver without a position is never returned")
    void excludesDriversWithoutLocation() {
        Driver noLocation = Driver.register(
                java.util.UUID.fromString("99999999-1111-4111-8111-111111111111"),
                "No Location", VEHICLE, null, null, null, NOW);
        given(drivers.findAvailableInCells(anyCollection())).willReturn(Arrays.asList(noLocation));

        assertThat(service.findNearby(PICKUP, new BigDecimal("5"))).isEmpty();
    }

    @Test
    @DisplayName("equal distances are ordered by driver id, deterministically")
    void tieBreaksById() {
        Driver first = driverAt("1", 24.8617, 67.0011, NOW, DriverStatus.AVAILABLE);
        Driver second = driverAt("2", 24.8617, 67.0011, NOW, DriverStatus.AVAILABLE);
        given(drivers.findAvailableInCells(anyCollection())).willReturn(Arrays.asList(second, first));

        List<DriverCandidate> candidates = service.findNearby(PICKUP, new BigDecimal("2"));

        assertThat(candidates).extracting(c -> c.getDriver().getDriverId())
                .containsExactly(first.getDriverId(), second.getDriverId());
    }

    @Test
    @DisplayName("no radius means the configured default")
    void usesDefaultRadius() {
        properties.getSearch().setDefaultRadiusKm(new BigDecimal("3"));
        given(drivers.findAvailableInCells(anyCollection())).willReturn(java.util.Collections.emptyList());

        service.findNearby(PICKUP, null);

        assertThat(service.resolveRadius(null)).isEqualByComparingTo("3");
    }

    @Test
    @DisplayName("a radius above the configured maximum is rejected, not shrunk")
    void rejectsRadiusAboveMaximum() {
        assertThatThrownBy(() -> service.findNearby(PICKUP, new BigDecimal("50")))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("must not exceed");
        verify(drivers, never()).findAvailableInCells(anyCollection());
    }

    @Test
    @DisplayName("a non-positive radius is rejected")
    void rejectsNonPositiveRadius() {
        assertThatThrownBy(() -> service.findNearby(PICKUP, BigDecimal.ZERO))
                .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> service.findNearby(PICKUP, new BigDecimal("-1")))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    @DisplayName("a search needing more cells than the budget is refused")
    void rejectsOversizedCellFanOut() {
        properties.getSearch().setMaxCellsPerSearch(2);

        assertThatThrownBy(() -> service.findNearby(PICKUP, new BigDecimal("10")))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("geo cells");
    }
}
