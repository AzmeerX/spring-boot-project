package com.raahi.dispatch.repository;

import com.raahi.dispatch.config.DispatchProperties;
import com.raahi.dispatch.domain.Driver;
import com.raahi.dispatch.domain.DriverStatus;
import com.raahi.dispatch.domain.exception.DriverAlreadyExistsException;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * DynamoDB implementation of the driver store.
 *
 * <p>All writes are conditional; a lost race is reported as {@code false} and
 * handled by the caller. No read-modify-write happens without a guard, so a slow
 * request cannot silently overwrite a reservation or a newer position.</p>
 */
@Repository
public class DynamoDbDriverRepository implements DriverRepository {

    private static final String STATUS = "status";
    private static final String DRIVER_ID = DriverItemMapper.DRIVER_ID;
    private static final String AVAILABILITY_INDEX = "availability-index";
    private static final int MAX_QUERY_PAGES = 20;

    private final DynamoDbClient client;
    private final String tableName;

    public DynamoDbDriverRepository(DynamoDbClient client, DispatchProperties properties) {
        this.client = client;
        this.tableName = properties.getDynamoDb().getDriversTable();
    }

    @Override
    public Optional<Driver> findById(UUID driverId) {
        GetItemResponse response = client.getItem(GetItemRequest.builder()
                .tableName(tableName)
                .key(key(driverId))
                .consistentRead(true)
                .build());
        if (!response.hasItem() || response.item().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(DriverItemMapper.fromItem(response.item()));
    }

    @Override
    public void create(Driver driver) {
        try {
            client.putItem(PutItemRequest.builder()
                    .tableName(tableName)
                    .item(DriverItemMapper.toItem(driver))
                    .conditionExpression("attribute_not_exists(" + DRIVER_ID + ")")
                    .build());
        } catch (ConditionalCheckFailedException alreadyThere) {
            throw new DriverAlreadyExistsException(driver.getDriverId());
        }
    }

    @Override
    public boolean saveAvailability(Driver driver, DriverStatus expectedStatus, long expectedRevision) {
        long newRevision = expectedRevision + 1;
        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":status", string(driver.getStatus().name()));
        values.put(":expected", string(expectedStatus.name()));
        values.put(":now", string(driver.getUpdatedAt().toString()));
        values.put(":expectedRevision", number(expectedRevision));
        values.put(":newRevision", number(newRevision));

        StringBuilder set = new StringBuilder("#s = :status, updatedAt = :now, #revision = :newRevision");
        List<String> remove = new ArrayList<>();

        if (driver.availabilityKey() != null) {
            set.append(", availabilityKey = :availabilityKey");
            values.put(":availabilityKey", string(driver.availabilityKey()));
        } else {
            remove.add("availabilityKey");
        }

        StringBuilder condition = new StringBuilder("#s = :expected");
        if (driver.getStatus() == DriverStatus.AVAILABLE) {
            // Going online while a trip is somehow still attached would produce a
            // driver that is both free and busy; refuse it at the storage layer.
            condition.append(" AND attribute_not_exists(activeTripId)");
        }
        condition.append(" AND ").append(RevisionGuard.condition(expectedRevision));

        String update = remove.isEmpty() ? "SET " + set : "SET " + set + " REMOVE " + String.join(", ", remove);

        try {
            client.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(key(driver.getDriverId()))
                    .updateExpression(update)
                    .conditionExpression(condition.toString())
                    .expressionAttributeNames(RevisionGuard.names("#s", STATUS))
                    .expressionAttributeValues(values)
                    .build());
            driver.applyRevision(newRevision);
            return true;
        } catch (ConditionalCheckFailedException someoneElseWon) {
            return false;
        }
    }

    @Override
    public boolean saveLocation(Driver driver, long expectedRevision) {
        long newRevision = expectedRevision + 1;
        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":latitude", DriverItemMapper.number(driver.getLatitude()));
        values.put(":longitude", DriverItemMapper.number(driver.getLongitude()));
        values.put(":geoCell", string(driver.getGeoCell()));
        values.put(":locationUpdatedAt", string(driver.getLocationUpdatedAt().toString()));
        values.put(":updatedAt", string(driver.getUpdatedAt().toString()));
        values.put(":expectedRevision", number(expectedRevision));
        values.put(":newRevision", number(newRevision));

        StringBuilder set = new StringBuilder(
                "latitude = :latitude, longitude = :longitude, geoCell = :geoCell, "
                        + "locationUpdatedAt = :locationUpdatedAt, updatedAt = :updatedAt, "
                        + "#revision = :newRevision");
        List<String> remove = new ArrayList<>();

        // The index key must follow the status: a RESERVED driver that moves must
        // not reappear in the availability index.
        if (driver.availabilityKey() != null) {
            set.append(", availabilityKey = :availabilityKey");
            values.put(":availabilityKey", string(driver.availabilityKey()));
        } else {
            remove.add("availabilityKey");
        }

        String condition = "attribute_exists(" + DRIVER_ID + ") AND " + RevisionGuard.condition(expectedRevision);
        String update = remove.isEmpty() ? "SET " + set : "SET " + set + " REMOVE " + String.join(", ", remove);

        try {
            client.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(key(driver.getDriverId()))
                    .updateExpression(update)
                    .conditionExpression(condition)
                    .expressionAttributeNames(RevisionGuard.names(null, null))
                    .expressionAttributeValues(values)
                    .build());
            driver.applyRevision(newRevision);
            return true;
        } catch (ConditionalCheckFailedException outOfOrder) {
            return false;
        }
    }

    @Override
    public List<Driver> findAvailableInCells(Collection<String> geoCells) {
        if (geoCells.isEmpty()) {
            return Collections.emptyList();
        }
        // Driver ids are unique, so a driver can only appear once per cell; the
        // map guards against a caller passing overlapping cells.
        Map<UUID, Driver> drivers = new LinkedHashMap<>();
        for (String cell : geoCells) {
            queryCell(Driver.AVAILABLE_PREFIX + cell, drivers);
        }
        return new ArrayList<>(drivers.values());
    }

    private void queryCell(String availabilityKey, Map<UUID, Driver> collected) {
        Map<String, AttributeValue> startKey = null;
        int pages = 0;
        do {
            QueryRequest.Builder request = QueryRequest.builder()
                    .tableName(tableName)
                    .indexName(AVAILABILITY_INDEX)
                    .keyConditionExpression("availabilityKey = :availabilityKey")
                    .expressionAttributeValues(Collections.singletonMap(
                            ":availabilityKey", string(availabilityKey)));
            if (startKey != null) {
                request.exclusiveStartKey(startKey);
            }
            QueryResponse response = client.query(request.build());
            for (Map<String, AttributeValue> item : response.items()) {
                Driver driver = DriverItemMapper.fromItem(item);
                // Defensive: the index is sparse and only written for AVAILABLE
                // drivers, but a stale entry must never leak into a search.
                if (driver.getStatus() == DriverStatus.AVAILABLE) {
                    collected.put(driver.getDriverId(), driver);
                }
            }
            startKey = response.lastEvaluatedKey();
        } while (startKey != null && !startKey.isEmpty() && ++pages < MAX_QUERY_PAGES);
    }

    private static AttributeValue number(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }

    private static Map<String, AttributeValue> key(UUID driverId) {
        return Collections.singletonMap(DRIVER_ID, string(driverId.toString()));
    }

    private static AttributeValue string(String value) {
        return AttributeValue.builder().s(value).build();
    }
}
