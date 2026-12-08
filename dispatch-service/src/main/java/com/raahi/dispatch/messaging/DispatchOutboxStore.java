package com.raahi.dispatch.messaging;

import com.raahi.dispatch.config.DispatchProperties;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The Dispatch outbox lives in DynamoDB next to the assignment it describes.
 *
 * <p>Writes happen inside the assignment transaction (see
 * {@code DynamoDbAssignmentRepository}). This class is only the relay side: find
 * pending rows, claim one atomically, send, mark. The claim is a conditional
 * update on {@code nextAttemptAt}, so two relay instances cannot both send the
 * same row; a crashed relay simply lets the lease expire.</p>
 */
@Component
public class DispatchOutboxStore {

    private static final String EVENT_ID = "eventId";
    private static final String EVENT_TYPE = "eventType";
    private static final String ENVELOPE = "envelope";
    private static final String STATUS = "status";
    private static final String ATTEMPTS = "attempts";
    private static final String NEXT_ATTEMPT_AT = "nextAttemptAt";
    private static final String LAST_ERROR = "lastError";
    private static final String PUBLISHED_AT = "publishedAt";

    private final DynamoDbClient client;
    private final String outboxTable;

    public DispatchOutboxStore(DynamoDbClient client, DispatchProperties properties) {
        this.client = client;
        this.outboxTable = properties.getDynamoDb().getOutboxTable();
    }

    public List<OutboxRecord> pending(int limit, Instant now) {
        // A Scan's Limit is applied BEFORE the filter: asking for `limit` items
        // can return zero matches when the first page is all published rows, which
        // strands pending events once the table has history. Pagination is the
        // only correct way to combine Limit with FilterExpression on a Scan.
        List<OutboxRecord> records = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        while (records.size() < limit) {
            ScanRequest.Builder request = ScanRequest.builder()
                    .tableName(outboxTable)
                    .filterExpression("#s = :pending AND nextAttemptAt <= :now")
                    .expressionAttributeNames(Collections.singletonMap("#s", STATUS))
                    .expressionAttributeValues(values(
                            ":pending", string("PENDING"),
                            ":now", number(now.getEpochSecond())))
                    .limit(limit);
            if (startKey != null) {
                request.exclusiveStartKey(startKey);
            }
            ScanResponse response = client.scan(request.build());
            for (Map<String, AttributeValue> item : response.items()) {
                if (records.size() == limit) {
                    break;
                }
                records.add(new OutboxRecord(
                        item.get(EVENT_ID).s(),
                        item.get(EVENT_TYPE).s(),
                        item.get(ENVELOPE).s(),
                        Integer.parseInt(item.get(ATTEMPTS).n()),
                        Long.parseLong(item.get(NEXT_ATTEMPT_AT).n())));
            }
            startKey = response.lastEvaluatedKey();
            if (startKey == null || startKey.isEmpty()) {
                break;
            }
        }
        return records;
    }

    /** @return true when this relay instance won the claim */
    public boolean claim(String eventId, long expectedNextAttempt, Instant leaseUntil) {
        Map<String, AttributeValue> values = values(
                ":pending", string("PENDING"),
                ":expected", number(expectedNextAttempt),
                ":lease", number(leaseUntil.getEpochSecond()),
                ":zero", number(0),
                ":one", number(1));
        try {
            client.updateItem(UpdateItemRequest.builder()
                    .tableName(outboxTable)
                    .key(Collections.singletonMap(EVENT_ID, string(eventId)))
                    .updateExpression("SET nextAttemptAt = :lease, "
                            + "attempts = if_not_exists(attempts, :zero) + :one")
                    .conditionExpression("#s = :pending AND nextAttemptAt = :expected")
                    .expressionAttributeNames(Collections.singletonMap("#s", STATUS))
                    .expressionAttributeValues(values)
                    .build());
            return true;
        } catch (ConditionalCheckFailedException lostRace) {
            return false;
        }
    }

    public void markPublished(String eventId, Instant now) {
        client.updateItem(UpdateItemRequest.builder()
                .tableName(outboxTable)
                .key(Collections.singletonMap(EVENT_ID, string(eventId)))
                .updateExpression("SET #s = :published, publishedAt = :now, lastError = :none")
                .conditionExpression("#s = :pending")
                .expressionAttributeNames(Collections.singletonMap("#s", STATUS))
                .expressionAttributeValues(values(
                        ":published", string("PUBLISHED"),
                        ":pending", string("PENDING"),
                        ":now", string(now.toString()),
                        ":none", AttributeValue.builder().nul(true).build()))
                .build());
    }

    public void release(String eventId, int attempts, Instant nextAttempt, String error) {
        client.updateItem(UpdateItemRequest.builder()
                .tableName(outboxTable)
                .key(Collections.singletonMap(EVENT_ID, string(eventId)))
                .updateExpression("SET nextAttemptAt = :next, attempts = :attempts, lastError = :error")
                .conditionExpression("#s = :pending")
                .expressionAttributeNames(Collections.singletonMap("#s", STATUS))
                .expressionAttributeValues(values(
                        ":next", number(nextAttempt.getEpochSecond()),
                        ":attempts", number(attempts),
                        ":error", string(truncate(error)),
                        ":pending", string("PENDING")))
                .build());
    }

    public long pendingCount() {
        ScanResponse response = client.scan(ScanRequest.builder()
                .tableName(outboxTable)
                .filterExpression("#s = :pending")
                .expressionAttributeNames(Collections.singletonMap("#s", STATUS))
                .expressionAttributeValues(Collections.singletonMap(":pending", string("PENDING")))
                .select(software.amazon.awssdk.services.dynamodb.model.Select.COUNT)
                .build());
        return response.count() == null ? 0 : response.count();
    }

    private static Map<String, AttributeValue> values(Object... pairs) {
        Map<String, AttributeValue> values = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            values.put((String) pairs[i], (AttributeValue) pairs[i + 1]);
        }
        return values;
    }

    private static AttributeValue string(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue number(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }

    private static String truncate(String error) {
        if (error == null) {
            return "";
        }
        String text = error.replaceAll("\\s+", " ");
        return text.length() <= 400 ? text : text.substring(0, 400);
    }

    /** One pending outbox row. */
    public static final class OutboxRecord {

        private final String eventId;
        private final String eventType;
        private final String envelope;
        private final int attempts;
        private final long nextAttemptAt;

        public OutboxRecord(String eventId, String eventType, String envelope,
                            int attempts, long nextAttemptAt) {
            this.eventId = eventId;
            this.eventType = eventType;
            this.envelope = envelope;
            this.attempts = attempts;
            this.nextAttemptAt = nextAttemptAt;
        }

        public String getEventId() {
            return eventId;
        }

        public String getEventType() {
            return eventType;
        }

        public String getEnvelope() {
            return envelope;
        }

        public int getAttempts() {
            return attempts;
        }

        public long getNextAttemptAt() {
            return nextAttemptAt;
        }
    }
}
