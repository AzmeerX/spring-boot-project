package com.raahi.dispatch.integration;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.Select;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Test-only helpers for DynamoDB Local.
 *
 * <p>Tests share the tables configured for the test run (which are separate from
 * the ones the running service uses), so each test starts by emptying them.
 * Deletion is done by key through the real client — no direct file access, no
 * assumption about the storage engine.</p>
 */
final class DynamoDbTestSupport {

    private DynamoDbTestSupport() {
    }

    static void clearTable(DynamoDbClient client, String tableName, String keyAttribute) {
        Map<String, AttributeValue> startKey = null;
        do {
            ScanRequest.Builder request = ScanRequest.builder()
                    .tableName(tableName)
                    .projectionExpression("#k")
                    .expressionAttributeNames(Collections.singletonMap("#k", keyAttribute));
            if (startKey != null) {
                request.exclusiveStartKey(startKey);
            }
            ScanResponse response = client.scan(request.build());

            List<WriteRequest> deletes = new ArrayList<>();
            for (Map<String, AttributeValue> item : response.items()) {
                deletes.add(WriteRequest.builder()
                        .deleteRequest(DeleteRequest.builder()
                                .key(Collections.singletonMap(keyAttribute, item.get(keyAttribute)))
                                .build())
                        .build());
            }
            // BatchWriteItem accepts at most 25 requests per call.
            for (int index = 0; index < deletes.size(); index += 25) {
                int end = Math.min(index + 25, deletes.size());
                client.batchWriteItem(BatchWriteItemRequest.builder()
                        .requestItems(Collections.singletonMap(tableName, deletes.subList(index, end)))
                        .build());
            }
            startKey = response.lastEvaluatedKey();
        } while (startKey != null && !startKey.isEmpty());
    }

    static long countItems(DynamoDbClient client, String tableName) {
        long count = 0;
        Map<String, AttributeValue> startKey = null;
        do {
            // COUNT returns no items at all, so no projection expression is needed.
            ScanRequest.Builder request = ScanRequest.builder()
                    .tableName(tableName)
                    .select(Select.COUNT);
            if (startKey != null) {
                request.exclusiveStartKey(startKey);
            }
            ScanResponse response = client.scan(request.build());
            count += response.count();
            startKey = response.lastEvaluatedKey();
        } while (startKey != null && !startKey.isEmpty());
        return count;
    }
}
