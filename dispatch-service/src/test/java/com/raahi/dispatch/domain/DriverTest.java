package com.raahi.dispatch.domain;

import com.raahi.dispatch.domain.exception.InvalidDriverStateException;
import com.raahi.dispatch.domain.exception.InvalidRequestException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DriverTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final UUID DRIVER_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID TRIP_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final GeoPoint DUBAI = GeoPoint.of(25.08, 55.14);

    private static Vehicle vehicle() {
        return new Vehicle(Vehicle.Type.SEDAN, "Toyota Camry", "DXB-12345", "White");
    }

    private static Driver availableDriver() {
        return Driver.register(DRIVER_ID, "Ayesha Khan", vehicle(), DriverStatus.AVAILABLE,
                DUBAI, "thrnw", NOW);
    }

    @Test
    @DisplayName("registration defaults to OFFLINE and carries the vehicle")
    void registersOfflineByDefault() {
        Driver driver = Driver.register(DRIVER_ID, "Ayesha Khan", vehicle(), null, null, null, NOW);

        assertThat(driver.getStatus()).isEqualTo(DriverStatus.OFFLINE);
        assertThat(driver.getDriverId()).isEqualTo(DRIVER_ID);
        assertThat(driver.getVehicle().getPlateNumber()).isEqualTo("DXB-12345");
        assertThat(driver.getCreatedAt()).isEqualTo(NOW);
        assertThat(driver.hasLocation()).isFalse();
        assertThat(driver.availabilityKey()).isNull();
    }

    @Test
    @DisplayName("a driver cannot register as AVAILABLE without a location")
    void rejectsAvailableWithoutLocation() {
        assertThatThrownBy(() -> Driver.register(DRIVER_ID, "Ayesha", vehicle(),
                DriverStatus.AVAILABLE, null, null, NOW))
                .isInstanceOf(InvalidDriverStateException.class)
                .hasMessageContaining("location");
    }

    @Test
    @DisplayName("a driver cannot register directly as RESERVED or ON_TRIP")
    void rejectsSystemStatusAtRegistration() {
        assertThatThrownBy(() -> Driver.register(DRIVER_ID, "Ayesha", vehicle(),
                DriverStatus.ON_TRIP, DUBAI, "thrnw", NOW))
                .isInstanceOf(InvalidDriverStateException.class)
                .hasMessageContaining("OFFLINE or AVAILABLE");
    }

    @Test
    @DisplayName("a blank name is rejected")
    void rejectsBlankName() {
        assertThatThrownBy(() -> Driver.register(DRIVER_ID, "  ", vehicle(), null, null, null, NOW))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    @DisplayName("going AVAILABLE requires a location")
    void goingAvailableRequiresLocation() {
        Driver driver = Driver.register(DRIVER_ID, "Ayesha", vehicle(), null, null, null, NOW);

        assertThatThrownBy(() -> driver.goAvailable(NOW))
                .isInstanceOf(InvalidDriverStateException.class)
                .hasMessageContaining("no location");
    }

    @Test
    @DisplayName("a driver with a location can go AVAILABLE and back OFFLINE")
    void availabilityRoundTrip() {
        Driver driver = Driver.register(DRIVER_ID, "Ayesha", vehicle(), null, null, null, NOW);
        driver.updateLocation(DUBAI, "thrnw", NOW, NOW);
        driver.goAvailable(NOW);

        assertThat(driver.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(driver.availabilityKey()).isEqualTo("AVAILABLE#thrnw");

        driver.goOffline(NOW);

        assertThat(driver.getStatus()).isEqualTo(DriverStatus.OFFLINE);
        assertThat(driver.availabilityKey()).isNull();
    }

    @Test
    @DisplayName("a reserved driver cannot take itself offline")
    void reservedDriverCannotGoOffline() {
        Driver driver = availableDriver();
        driver.reserve(TRIP_ID, NOW);

        assertThatThrownBy(() -> driver.goOffline(NOW))
                .isInstanceOf(InvalidDriverStateException.class)
                .hasMessageContaining("RESERVED")
                .hasMessageContaining(TRIP_ID.toString());
    }

    @Test
    @DisplayName("a driver on a trip cannot take itself offline")
    void onTripDriverCannotGoOffline() {
        Driver driver = availableDriver();
        driver.reserve(TRIP_ID, NOW);
        driver.acceptTrip(NOW);

        assertThatThrownBy(() -> driver.goOffline(NOW))
                .isInstanceOf(InvalidDriverStateException.class)
                .hasMessageContaining("ON_TRIP");
    }

    @Test
    @DisplayName("reserving takes the driver out of the availability index")
    void reserveDropsIndexKey() {
        Driver driver = availableDriver();
        driver.reserve(TRIP_ID, NOW);

        assertThat(driver.getStatus()).isEqualTo(DriverStatus.RESERVED);
        assertThat(driver.getActiveTripId()).isEqualTo(TRIP_ID);
        assertThat(driver.availabilityKey()).isNull();
    }

    @Test
    @DisplayName("an already reserved driver cannot be reserved by a second trip")
    void cannotReserveTwice() {
        Driver driver = availableDriver();
        driver.reserve(TRIP_ID, NOW);

        assertThatThrownBy(() -> driver.reserve(UUID.randomUUID(), NOW))
                .isInstanceOf(InvalidDriverStateException.class);
    }

    @Test
    @DisplayName("accept moves RESERVED to ON_TRIP")
    void acceptMovesToOnTrip() {
        Driver driver = availableDriver();
        driver.reserve(TRIP_ID, NOW);
        driver.acceptTrip(NOW);

        assertThat(driver.getStatus()).isEqualTo(DriverStatus.ON_TRIP);
        assertThat(driver.getActiveTripId()).isEqualTo(TRIP_ID);
        assertThat(driver.availabilityKey()).isNull();
    }

    @Test
    @DisplayName("releasing returns the driver to AVAILABLE and restores its index key")
    void releaseRestoresAvailability() {
        Driver driver = availableDriver();
        driver.reserve(TRIP_ID, NOW);
        driver.release(TRIP_ID, NOW);

        assertThat(driver.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(driver.getActiveTripId()).isNull();
        assertThat(driver.availabilityKey()).isEqualTo("AVAILABLE#thrnw");
    }

    @Test
    @DisplayName("a driver can only release the trip it is actually on")
    void releaseRequiresMatchingTrip() {
        Driver driver = availableDriver();
        driver.reserve(TRIP_ID, NOW);

        assertThatThrownBy(() -> driver.release(UUID.randomUUID(), NOW))
                .isInstanceOf(InvalidDriverStateException.class);
    }

    @Test
    @DisplayName("a location update does not change status or assignment")
    void locationUpdateLeavesAssignmentAlone() {
        Driver driver = availableDriver();
        driver.reserve(TRIP_ID, NOW);

        driver.updateLocation(GeoPoint.of(25.10, 55.16), "thrq1", NOW.plusSeconds(30), NOW.plusSeconds(30));

        assertThat(driver.getStatus()).isEqualTo(DriverStatus.RESERVED);
        assertThat(driver.getActiveTripId()).isEqualTo(TRIP_ID);
        assertThat(driver.getGeoCell()).isEqualTo("thrq1");
        assertThat(driver.availabilityKey()).isNull();
        assertThat(driver.getLocationUpdatedAt()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    @DisplayName("updatedAt follows the server clock even when the device reports an old position")
    void updatedAtUsesServerClock() {
        Driver driver = availableDriver();
        Instant deviceTimestamp = NOW.minusSeconds(600);

        driver.updateLocation(GeoPoint.of(25.09, 55.15), "thrnq", deviceTimestamp, NOW);

        assertThat(driver.getLocationUpdatedAt()).isEqualTo(deviceTimestamp);
        assertThat(driver.getUpdatedAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("copy() is independent of the original")
    void copyIsIndependent() {
        Driver driver = availableDriver();
        Driver copy = driver.copy();

        copy.reserve(TRIP_ID, NOW);

        assertThat(driver.getStatus()).isEqualTo(DriverStatus.AVAILABLE);
        assertThat(copy.getStatus()).isEqualTo(DriverStatus.RESERVED);
    }
}
