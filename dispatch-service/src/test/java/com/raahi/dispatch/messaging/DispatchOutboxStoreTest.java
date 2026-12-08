package com.raahi.dispatch.messaging;

import com.raahi.dispatch.config.DispatchProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;

import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A DynamoDB Scan applies {@code Limit} before its {@code FilterExpression}.
 * The relay therefore has to keep paginating: the first page can contain only
 * already-published rows, and stopping there strands every pending event as soon
 * as the outbox has history.
 */
class DispatchOutboxStoreTest {

    private static final String TABLE = "raahi-dispatch-test-outbox";

    private DispatchProperties properties() {
        DispatchProperties properties = new DispatchProperties();
        properties.getDynamoDb().setOutboxTable(TABLE);
        return properties;
    }

    private static Map<String, AttributeValue> pendingItem(String eventId) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("eventId", AttributeValue.builder().s(eventId).build());
        item.put("eventType", AttributeValue.builder().s("DriverAssigned").build());
        item.put("envelope", AttributeValue.builder().s("{}").build());
        item.put("status", AttributeValue.builder().s("PENDING").build());
        item.put("attempts", AttributeValue.builder().n("0").build());
        item.put("nextAttemptAt", AttributeValue.builder()
                .n(String.valueOf(Instant.now().minusSeconds(10).getEpochSecond())).build());
        return item;
    }

    @Test
    @DisplayName("pending scans past pages whose filtered items were all published")
    void paginatesPastPagesWithoutMatches() {
        DynamoDbClient client = mock(DynamoDbClient.class);

        // Page 1: the scan limit was consumed by published rows, so the filter
        // removed everything. DynamoDB still hands back a continuation key.
        Map<String, AttributeValue> startKey = Collections.singletonMap(
                "eventId", AttributeValue.builder().s("published-1").build());
        when(client.scan(any(ScanRequest.class)))
                .thenReturn(ScanResponse.builder()
                        .items(Collections.emptyList())
                        .lastEvaluatedKey(startKey)
                        .build())
                // Page 2: the pending row.
                .thenReturn(ScanResponse.builder()
                        .items(Collections.singletonList(pendingItem("pending-1")))
                        .build());

        DispatchOutboxStore store = new DispatchOutboxStore(client, properties());
        List<DispatchOutboxStore.OutboxRecord> records = store.pending(5, Instant.now());

        assertThat(records).extracting(DispatchOutboxStore.OutboxRecord::getEventId)
                .containsExactly("pending-1");
        verify(client, times(2)).scan(any(ScanRequest.class));
    }

    @Test
    @DisplayName("stops at the requested limit")
    void stopsAtLimit() {
        DynamoDbClient client = mock(DynamoDbClient.class);
        when(client.scan(any(ScanRequest.class)))
                .thenReturn(ScanResponse.builder()
                        .items(java.util.Arrays.asList(pendingItem("a"), pendingItem("b"), pendingItem("c")))
                        .build());

        DispatchOutboxStore store = new DispatchOutboxStore(client, properties());

        assertThat(store.pending(2, Instant.now())).hasSize(2);
    }
}
