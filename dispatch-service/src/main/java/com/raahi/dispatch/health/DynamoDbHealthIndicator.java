package com.raahi.dispatch.health;

import com.raahi.dispatch.config.DispatchProperties;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableRequest;

/**
 * DynamoDB readiness: is the driver table reachable?
 *
 * <p>Part of readiness only. Without DynamoDB the service cannot assign or read a
 * driver, so it should be taken out of rotation — but the process is perfectly
 * alive, and restarting it would not create a table. Liveness therefore never
 * includes this indicator.</p>
 */
@Component("dynamodb")
public class DynamoDbHealthIndicator implements HealthIndicator {

    private final DynamoDbClient dynamoDb;
    private final DispatchProperties properties;

    public DynamoDbHealthIndicator(DynamoDbClient dynamoDb, DispatchProperties properties) {
        this.dynamoDb = dynamoDb;
        this.properties = properties;
    }

    @Override
    public Health health() {
        String table = properties.getDynamoDb().getDriversTable();
        try {
            String status = dynamoDb.describeTable(DescribeTableRequest.builder().tableName(table).build())
                    .table()
                    .tableStatusAsString();
            return Health.up().withDetail("table", table).withDetail("status", status).build();
        } catch (RuntimeException e) {
            return Health.down()
                    .withDetail("table", table)
                    .withDetail("reason", e.getMessage())
                    .build();
        }
    }
}
