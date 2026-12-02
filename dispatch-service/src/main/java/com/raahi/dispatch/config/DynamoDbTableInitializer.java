package com.raahi.dispatch.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableResponse;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Creates the two DynamoDB tables (and the availability index) if they are
 * missing, then blocks until they are usable.
 *
 * <p>Idempotent by design: {@code ResourceInUseException} means "already there",
 * which is the normal path on the second and every later start. Nothing here is
 * destructive — an existing table keeps its data.</p>
 *
 * <p>Started as an {@link ApplicationRunner} so a broken DynamoDB fails the
 * application at boot rather than at the first request.</p>
 */
@Component
public class DynamoDbTableInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DynamoDbTableInitializer.class);

    /** Attribute names used by the item schema. */
    static final String DRIVER_ID = "driverId";
    static final String AVAILABILITY_KEY = "availabilityKey";
    static final String TRIP_ID = "tripId";

    static final String AVAILABILITY_INDEX = "availability-index";

    private static final Duration POLL_INTERVAL = Duration.ofMillis(100);

    private final DynamoDbClient client;
    private final DispatchProperties properties;

    public DynamoDbTableInitializer(DynamoDbClient client, DispatchProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        String drivers = properties.getDynamoDb().getDriversTable();
        String assignments = properties.getDynamoDb().getAssignmentsTable();

        String outbox = properties.getDynamoDb().getOutboxTable();
        String inbox = properties.getDynamoDb().getInboxTable();
        String cancellations = properties.getDynamoDb().getCancellationsTable();
        String incidents = properties.getDynamoDb().getIncidentsTable();

        createDriversTable(drivers);
        createTripKeyedTable(assignments);
        createEventTable(outbox);
        createEventTable(inbox);
        createTripKeyedTable(cancellations);
        createTripKeyedTable(incidents);

        Duration timeout = properties.getDynamoDb().getTableReadyTimeout();
        awaitReady(drivers, timeout);
        awaitReady(assignments, timeout);
        awaitReady(outbox, timeout);
        awaitReady(inbox, timeout);
        awaitReady(cancellations, timeout);
        awaitReady(incidents, timeout);

        log.info("DynamoDB ready: drivers={} (index {}), assignments={}, outbox={}, inbox={}, cancellations={}, incidents={}",
                drivers, AVAILABILITY_INDEX, assignments, outbox, inbox, cancellations, incidents);
    }

    private void createDriversTable(String tableName) {
        try {
            client.createTable(CreateTableRequest.builder()
                    .tableName(tableName)
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(
                            attribute(DRIVER_ID),
                            attribute(AVAILABILITY_KEY))
                    .keySchema(KeySchemaElement.builder()
                            .attributeName(DRIVER_ID)
                            .keyType(KeyType.HASH)
                            .build())
                    .globalSecondaryIndexes(GlobalSecondaryIndex.builder()
                            .indexName(AVAILABILITY_INDEX)
                            // Sparse index: only AVAILABLE drivers carry availabilityKey,
                            // so offline/reserved drivers cost nothing in the index.
                            .keySchema(
                                    KeySchemaElement.builder()
                                            .attributeName(AVAILABILITY_KEY)
                                            .keyType(KeyType.HASH)
                                            .build(),
                                    KeySchemaElement.builder()
                                            .attributeName(DRIVER_ID)
                                            .keyType(KeyType.RANGE)
                                            .build())
                            .projection(Projection.builder().projectionType(ProjectionType.ALL).build())
                            .build())
                    .build());
            log.info("Created DynamoDB table {}", tableName);
        } catch (ResourceInUseException alreadyExists) {
            log.info("DynamoDB table {} already exists", tableName);
        }
    }

    /** Outbox and inbox: one item per event, keyed by eventId. */
    private void createEventTable(String tableName) {
        try {
            client.createTable(CreateTableRequest.builder()
                    .tableName(tableName)
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(attribute("eventId"))
                    .keySchema(KeySchemaElement.builder()
                            .attributeName("eventId")
                            .keyType(KeyType.HASH)
                            .build())
                    .build());
            log.info("Created DynamoDB table {}", tableName);
        } catch (ResourceInUseException alreadyExists) {
            log.info("DynamoDB table {} already exists", tableName);
        }
    }

    /** A table keyed by tripId: assignments, and the cancellation tombstone. */
    private void createTripKeyedTable(String tableName) {
        try {
            client.createTable(CreateTableRequest.builder()
                    .tableName(tableName)
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .attributeDefinitions(attribute(TRIP_ID))
                    .keySchema(KeySchemaElement.builder()
                            .attributeName(TRIP_ID)
                            .keyType(KeyType.HASH)
                            .build())
                    .build());
            log.info("Created DynamoDB table {}", tableName);
        } catch (ResourceInUseException alreadyExists) {
            log.info("DynamoDB table {} already exists", tableName);
        }
    }

    private static AttributeDefinition attribute(String name) {
        return AttributeDefinition.builder()
                .attributeName(name)
                .attributeType(ScalarAttributeType.S)
                .build();
    }

    /**
     * Polls DescribeTable until the table (and its indexes) are ACTIVE.
     * Bounded by the configured timeout so a stuck DynamoDB fails startup
     * loudly instead of hanging forever.
     */
    private void awaitReady(String tableName, Duration timeout) {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            DescribeTableResponse description = client.describeTable(
                    DescribeTableRequest.builder().tableName(tableName).build());

            boolean tableActive = TableStatus.ACTIVE.equals(description.table().tableStatus());
            boolean indexesActive = indexStatuses(description).stream()
                    .allMatch(status -> "ACTIVE".equals(status));

            if (tableActive && indexesActive) {
                return;
            }
            sleep(POLL_INTERVAL);
        }
        throw new IllegalStateException(
                "DynamoDB table " + tableName + " did not become ACTIVE within " + timeout);
    }

    private static List<String> indexStatuses(DescribeTableResponse description) {
        List<String> statuses = new ArrayList<>();
        description.table().globalSecondaryIndexes().forEach(index -> statuses.add(index.indexStatusAsString()));
        return statuses;
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for DynamoDB", interrupted);
        }
    }
}
