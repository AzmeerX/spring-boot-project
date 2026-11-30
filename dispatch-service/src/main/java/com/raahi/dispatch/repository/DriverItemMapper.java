package com.raahi.dispatch.repository;

import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.Vehicle;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Maps {@link Driver} to and from a DynamoDB item.
 *
 * <p>Hand-written rather than generated: the item layout is part of the schema
 * and should be readable in one place. Timestamps are ISO-8601 strings — they
 * sort lexicographically, are human-readable in the console, and avoid the
 * precision ambiguity of numeric epochs.</p>
 */
final class DriverItemMapper {

    static final String DRIVER_ID = "driverId";
    static final String NAME = "name";
    static final String VEHICLE_TYPE = "vehicleType";
    static final String VEHICLE_MODEL = "vehicleModel";
    static final String VEHICLE_PLATE = "vehiclePlate";
    static final String VEHICLE_COLOR = "vehicleColor";
    static final String STATUS = "status";
    static final String LATITUDE = "latitude";
    static final String LONGITUDE = "longitude";
    static final String GEO_CELL = "geoCell";
    static final String LOCATION_UPDATED_AT = "locationUpdatedAt";
    static final String AVAILABILITY_KEY = "availabilityKey";
    static final String ACTIVE_TRIP_ID = "activeTripId";
    static final String CREATED_AT = "createdAt";
    static final String UPDATED_AT = "updatedAt";
    static final String REVISION = "revision";

    private DriverItemMapper() {
    }

    static Map<String, AttributeValue> toItem(Driver driver) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put(DRIVER_ID, string(driver.getDriverId().toString()));
        item.put(NAME, string(driver.getName()));
        item.put(VEHICLE_TYPE, string(driver.getVehicle().getType().name()));
        item.put(VEHICLE_MODEL, string(driver.getVehicle().getModel()));
        item.put(VEHICLE_PLATE, string(driver.getVehicle().getPlateNumber()));
        item.put(VEHICLE_COLOR, string(driver.getVehicle().getColor()));
        item.put(STATUS, string(driver.getStatus().name()));
        item.put(CREATED_AT, string(driver.getCreatedAt().toString()));
        item.put(UPDATED_AT, string(driver.getUpdatedAt().toString()));
        // Written explicitly on create so every new item has a revision from the
        // start; legacy items without it read as 0 and are initialised by their
        // first conditional write.
        item.put(REVISION, number(BigDecimal.valueOf(driver.getRevision())));

        if (driver.getLatitude() != null) {
            item.put(LATITUDE, number(driver.getLatitude()));
            item.put(LONGITUDE, number(driver.getLongitude()));
        }
        if (driver.getGeoCell() != null) {
            item.put(GEO_CELL, string(driver.getGeoCell()));
        }
        if (driver.getLocationUpdatedAt() != null) {
            item.put(LOCATION_UPDATED_AT, string(driver.getLocationUpdatedAt().toString()));
        }
        if (driver.availabilityKey() != null) {
            item.put(AVAILABILITY_KEY, string(driver.availabilityKey()));
        }
        if (driver.getActiveTripId() != null) {
            item.put(ACTIVE_TRIP_ID, string(driver.getActiveTripId().toString()));
        }
        return item;
    }

    static Driver fromItem(Map<String, AttributeValue> item) {
        BigDecimal latitude = item.containsKey(LATITUDE) ? new BigDecimal(item.get(LATITUDE).n()) : null;
        BigDecimal longitude = item.containsKey(LONGITUDE) ? new BigDecimal(item.get(LONGITUDE).n()) : null;
        return Driver.rehydrate(
                UUID.fromString(item.get(DRIVER_ID).s()),
                item.get(NAME).s(),
                new Vehicle(
                        Vehicle.Type.valueOf(item.get(VEHICLE_TYPE).s()),
                        item.get(VEHICLE_MODEL).s(),
                        item.get(VEHICLE_PLATE).s(),
                        item.get(VEHICLE_COLOR).s()),
                DriverStatus.valueOf(item.get(STATUS).s()),
                latitude,
                longitude,
                item.containsKey(GEO_CELL) ? item.get(GEO_CELL).s() : null,
                instant(item, LOCATION_UPDATED_AT),
                item.containsKey(ACTIVE_TRIP_ID) ? UUID.fromString(item.get(ACTIVE_TRIP_ID).s()) : null,
                instant(item, CREATED_AT),
                instant(item, UPDATED_AT),
                revision(item));
    }

    /** Missing revision = an item written before M2; it is revision 0. */
    private static long revision(Map<String, AttributeValue> item) {
        AttributeValue value = item.get(REVISION);
        return value == null || value.n() == null ? 0L : Long.parseLong(value.n());
    }

    static AttributeValue string(String value) {
        return AttributeValue.builder().s(value).build();
    }

    static AttributeValue number(BigDecimal value) {
        return AttributeValue.builder().n(value.toPlainString()).build();
    }

    private static Instant instant(Map<String, AttributeValue> item, String attribute) {
        AttributeValue value = item.get(attribute);
        return value == null ? null : Instant.parse(value.s());
    }
}
