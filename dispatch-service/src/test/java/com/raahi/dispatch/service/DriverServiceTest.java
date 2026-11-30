package com.raahi.dispatch.service;

import com.raahi.dispatch.config.DispatchProperties;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.GeoPoint;
import com.raahi.dispatch.domain.Vehicle;
import com.raahi.dispatch.domain.exception.ConcurrentUpdateException;
import com.raahi.dispatch.domain.exception.DriverAlreadyExistsException;
import com.raahi.dispatch.domain.exception.DriverNotFoundException;
import com.raahi.dispatch.domain.exception.InvalidDriverStateException;
import com.raahi.dispatch.domain.exception.InvalidRequestException;
import com.raahi.dispatch.repository.DriverRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class DriverServiceTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final UUID DRIVER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final GeoPoint DUBAI = GeoPoint.of(25.08, 55.14);
    private static final Vehicle VEHICLE = new Vehicle(Vehicle.Type.SUV, "Nissan Patrol", "DXB-999", "Black");

    @Mock
    private DriverRepository drivers;

    private DriverService service;

    @BeforeEach
    void setUp() {
        DispatchProperties properties = new DispatchProperties();
        service = new DriverService(drivers, properties, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private Driver offlineDriver() {
        return Driver.register(DRIVER_ID, "Ayesha Khan", VEHICLE, DriverStatus.OFFLINE, null, null, NOW);
    }

    /** Offline but with a known position: the only state from which going AVAILABLE is legal. */
    private Driver offlineDriverWithLocation() {
        Driver driver = offlineDriver();
        driver.updateLocation(DUBAI, "thrnw", NOW, NOW);
        return driver;
    }

    private Driver availableDriver() {
        return Driver.register(DRIVER_ID, "Ayesha Khan", VEHICLE, DriverStatus.AVAILABLE, DUBAI, "thrnw", NOW);
    }

    @Test
    @DisplayName("registering generates an id, computes the geohash cell and persists")
    void registerGeneratesIdAndCell() {
        Driver driver = service.register(null, "Ayesha Khan", VEHICLE, DriverStatus.AVAILABLE, DUBAI);

        assertThat(driver.getDriverId()).isNotNull();
        assertThat(driver.getGeoCell()).isEqualTo("thrnw");
        assertThat(driver.getLocationUpdatedAt()).isEqualTo(NOW);

        ArgumentCaptor<Driver> captor = ArgumentCaptor.forClass(Driver.class);
        verify(drivers).create(captor.capture());
        assertThat(captor.getValue().getDriverId()).isEqualTo(driver.getDriverId());
    }

    @Test
    @DisplayName("registering honours a client-supplied id and surfaces duplicates")
    void registerHonoursSuppliedId() {
        Driver driver = service.register(DRIVER_ID, "Ayesha Khan", VEHICLE, null, null);

        assertThat(driver.getDriverId()).isEqualTo(DRIVER_ID);
        assertThat(driver.getStatus()).isEqualTo(DriverStatus.OFFLINE);
        verify(drivers).create(driver);
    }

    @Test
    @DisplayName("a duplicate driver id propagates as a conflict")
    void registerPropagatesDuplicate() {
        willThrow(new DriverAlreadyExistsException(DRIVER_ID))
                .given(drivers).create(any(Driver.class));

        assertThatThrownBy(() -> service.register(DRIVER_ID, "Ayesha Khan", VEHICLE, null, null))
                .isInstanceOf(DriverAlreadyExistsException.class);
    }

    @Test
    @DisplayName("get returns the driver or a not-found error")
    void getDriver() {
        given(drivers.findById(DRIVER_ID)).willReturn(Optional.of(offlineDriver()));
        assertThat(service.get(DRIVER_ID).getDriverId()).isEqualTo(DRIVER_ID);

        UUID unknown = UUID.randomUUID();
        given(drivers.findById(unknown)).willReturn(Optional.empty());
        assertThatThrownBy(() -> service.get(unknown)).isInstanceOf(DriverNotFoundException.class);
    }

    @Test
    @DisplayName("going AVAILABLE persists a conditional write guarded by the previous status")
    void setAvailabilityToAvailable() {
        given(drivers.findById(DRIVER_ID)).willReturn(Optional.of(offlineDriverWithLocation()));
        given(drivers.saveAvailability(any(Driver.class), eq(DriverStatus.OFFLINE), anyLong())).willReturn(true);

        Driver result = service.setAvailability(DRIVER_ID, DriverStatus.AVAILABLE);

        assertThat(result.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(result.availabilityKey()).isEqualTo("AVAILABLE#thrnw");
        verify(drivers).saveAvailability(any(Driver.class), eq(DriverStatus.OFFLINE), anyLong());
    }

    @Test
    @DisplayName("asking for the state you are already in is a no-op, not a write")
    void setAvailabilityIsIdempotent() {
        given(drivers.findById(DRIVER_ID)).willReturn(Optional.of(availableDriver()));

        Driver result = service.setAvailability(DRIVER_ID, DriverStatus.AVAILABLE);

        assertThat(result.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        verify(drivers, never()).saveAvailability(any(Driver.class), any(DriverStatus.class), anyLong());
    }

    @Test
    @DisplayName("RESERVED and ON_TRIP cannot be set through the availability endpoint")
    void rejectsSystemStatuses() {
        assertThatThrownBy(() -> service.setAvailability(DRIVER_ID, DriverStatus.RESERVED))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("AVAILABLE or OFFLINE");
        assertThatThrownBy(() -> service.setAvailability(DRIVER_ID, DriverStatus.ON_TRIP))
                .isInstanceOf(InvalidRequestException.class);
        verify(drivers, never()).findById(any(UUID.class));
    }

    @Test
    @DisplayName("a reserved driver cannot go OFFLINE")
    void reservedDriverCannotGoOffline() {
        Driver reserved = availableDriver();
        reserved.reserve(UUID.randomUUID(), NOW);
        given(drivers.findById(DRIVER_ID)).willReturn(Optional.of(reserved));

        assertThatThrownBy(() -> service.setAvailability(DRIVER_ID, DriverStatus.OFFLINE))
                .isInstanceOf(InvalidDriverStateException.class);
        verify(drivers, never()).saveAvailability(any(Driver.class), any(DriverStatus.class), anyLong());
    }

    @Test
    @DisplayName("the availability write is guarded by the revision the caller read")
    void availabilityWriteCarriesReadRevision() {
        // The store had already written this item seven times; the conditional
        // write must carry 7, not the default 0, or it would be rejected.
        Driver driver = offlineDriverWithLocation();
        driver.applyRevision(7L);
        given(drivers.findById(DRIVER_ID)).willReturn(Optional.of(driver));
        given(drivers.saveAvailability(any(Driver.class), eq(DriverStatus.OFFLINE), eq(7L))).willReturn(true);

        Driver result = service.setAvailability(DRIVER_ID, DriverStatus.AVAILABLE);

        assertThat(result.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        verify(drivers).saveAvailability(any(Driver.class), eq(DriverStatus.OFFLINE), eq(7L));
    }

    @Test
    @DisplayName("a location write is guarded by the revision the caller read")
    void locationWriteCarriesReadRevision() {
        Driver driver = offlineDriver();
        driver.applyRevision(3L);
        given(drivers.findById(DRIVER_ID)).willReturn(Optional.of(driver));
        given(drivers.saveLocation(any(Driver.class), eq(3L))).willReturn(true);

        service.updateLocation(DRIVER_ID, GeoPoint.of(24.8607, 67.0011), null);

        verify(drivers).saveLocation(any(Driver.class), eq(3L));
    }

    @Test
    @DisplayName("a lost race is retried, and reported when it keeps losing")
    void retriesThenReportsConcurrentUpdate() {
        // Each read returns a fresh copy, as a real read would: the write never
        // lands, so the driver is still OFFLINE on every retry.
        given(drivers.findById(DRIVER_ID)).willAnswer(invocation -> Optional.of(offlineDriverWithLocation()));
        given(drivers.saveAvailability(any(Driver.class), any(DriverStatus.class), anyLong())).willReturn(false);

        assertThatThrownBy(() -> service.setAvailability(DRIVER_ID, DriverStatus.AVAILABLE))
                .isInstanceOf(ConcurrentUpdateException.class);

        verify(drivers, times(3)).saveAvailability(any(Driver.class), any(DriverStatus.class), anyLong());
    }

    @Test
    @DisplayName("a location update stores the position and its cell")
    void updateLocationStoresCell() {
        given(drivers.findById(DRIVER_ID)).willReturn(Optional.of(offlineDriver()));
        given(drivers.saveLocation(any(Driver.class), eq(0L))).willReturn(true);

        Driver result = service.updateLocation(DRIVER_ID, GeoPoint.of(24.8607, 67.0011), null);

        assertThat(result.getGeoCell()).isEqualTo("tkrtk");
        assertThat(result.getLocationUpdatedAt()).isEqualTo(NOW);
        assertThat(result.getStatus()).isEqualTo(DriverStatus.OFFLINE);
    }

    @Test
    @DisplayName("an older position is ignored and nothing is written")
    void ignoresOutOfOrderLocation() {
        Driver driver = availableDriver();
        given(drivers.findById(DRIVER_ID)).willReturn(Optional.of(driver));

        Driver result = service.updateLocation(DRIVER_ID, GeoPoint.of(24.86, 67.00), NOW.minusSeconds(120));

        assertThat(result.getLatitude()).isEqualByComparingTo("25.08");
        verify(drivers, never()).saveLocation(any(Driver.class), anyLong());
    }

    @Test
    @DisplayName("a timestamp in the future is rejected")
    void rejectsFutureTimestamp() {
        assertThatThrownBy(() -> service.updateLocation(DRIVER_ID, DUBAI, NOW.plusSeconds(600)))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("future");
        verify(drivers, never()).findById(any(UUID.class));
    }
}
