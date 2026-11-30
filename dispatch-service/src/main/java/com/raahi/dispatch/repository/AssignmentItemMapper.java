package com.raahi.dispatch.repository;

import com.raahi.dispatch.domain.Assignment;
import com.raahi.dispatch.domain.AssignmentStatus;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Maps {@link Assignment} to and from a DynamoDB item. Partition key is
 * {@code tripId}, which is also the uniqueness constraint for "one assignment
 * per trip".
 */
final class AssignmentItemMapper {

    static final String TRIP_ID = "tripId";
    static final String DRIVER_ID = "driverId";
    static final String STATUS = "status";
    static final String REQUEST_FINGERPRINT = "requestFingerprint";
    static final String PICKUP_LATITUDE = "pickupLatitude";
    static final String PICKUP_LONGITUDE = "pickupLongitude";
    static final String RADIUS_KM = "radiusKm";
    static final String ASSIGNED_AT = "assignedAt";
    static final String UPDATED_AT = "updatedAt";
    static final String ACCEPTED_AT = "acceptedAt";
    static final String CANCELLED_AT = "cancelledAt";
    static final String COMPLETED_AT = "completedAt";

    private AssignmentItemMapper() {
    }

    static Map<String, AttributeValue> toItem(Assignment assignment) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put(TRIP_ID, DriverItemMapper.string(assignment.getTripId().toString()));
        item.put(DRIVER_ID, DriverItemMapper.string(assignment.getDriverId().toString()));
        item.put(STATUS, DriverItemMapper.string(assignment.getStatus().name()));
        item.put(REQUEST_FINGERPRINT, DriverItemMapper.string(assignment.getRequestFingerprint()));
        item.put(PICKUP_LATITUDE, DriverItemMapper.number(assignment.getPickupLatitude()));
        item.put(PICKUP_LONGITUDE, DriverItemMapper.number(assignment.getPickupLongitude()));
        item.put(RADIUS_KM, DriverItemMapper.number(assignment.getRadiusKm()));
        item.put(ASSIGNED_AT, DriverItemMapper.string(assignment.getAssignedAt().toString()));
        item.put(UPDATED_AT, DriverItemMapper.string(assignment.getUpdatedAt().toString()));

        putInstant(item, ACCEPTED_AT, assignment.getAcceptedAt());
        putInstant(item, CANCELLED_AT, assignment.getCancelledAt());
        putInstant(item, COMPLETED_AT, assignment.getCompletedAt());
        return item;
    }

    static Assignment fromItem(Map<String, AttributeValue> item) {
        return Assignment.rehydrate(
                UUID.fromString(item.get(TRIP_ID).s()),
                UUID.fromString(item.get(DRIVER_ID).s()),
                AssignmentStatus.valueOf(item.get(STATUS).s()),
                item.get(REQUEST_FINGERPRINT).s(),
                new BigDecimal(item.get(PICKUP_LATITUDE).n()),
                new BigDecimal(item.get(PICKUP_LONGITUDE).n()),
                new BigDecimal(item.get(RADIUS_KM).n()),
                Instant.parse(item.get(ASSIGNED_AT).s()),
                instant(item, UPDATED_AT),
                instant(item, ACCEPTED_AT),
                instant(item, CANCELLED_AT),
                instant(item, COMPLETED_AT));
    }

    private static void putInstant(Map<String, AttributeValue> item, String attribute, Instant value) {
        if (value != null) {
            item.put(attribute, DriverItemMapper.string(value.toString()));
        }
    }

    private static Instant instant(Map<String, AttributeValue> item, String attribute) {
        AttributeValue value = item.get(attribute);
        return value == null ? null : Instant.parse(value.s());
    }
}
