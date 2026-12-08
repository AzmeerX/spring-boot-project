package com.raahi.dispatch.repository;

import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.util.HashMap;
import java.util.Map;

/** Builds the outbox item and the inbox item used inside transactions. */
final class MessagingItems {

    static final String EVENT_ID = "eventId";
    static final String EVENT_TYPE = "eventType";
    static final String STATUS = "status";
    static final String ENVELOPE = "envelope";
    static final String ATTEMPTS = "attempts";
    static final String NEXT_ATTEMPT_AT = "nextAttemptAt";
    static final String CREATED_AT = "createdAt";
    static final String PUBLISHED_AT = "publishedAt";
    static final String LAST_ERROR = "lastError";
    static final String AGGREGATE_ID = "aggregateId";
    static final String PROCESSED_AT = "processedAt";

    static final String PENDING = "PENDING";
    static final String PUBLISHED = "PUBLISHED";

    private MessagingItems() {
    }

    static Put outboxPut(String outboxTable, OutboxMessage message, long nextAttemptAt) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put(EVENT_ID, string(message.getEventId().toString()));
        item.put(EVENT_TYPE, string(message.getEventType()));
        item.put(AGGREGATE_ID, string(message.getAggregateId().toString()));
        item.put(ENVELOPE, string(message.getBody()));
        item.put(STATUS, string(PENDING));
        item.put(ATTEMPTS, number(0));
        item.put(NEXT_ATTEMPT_AT, number(nextAttemptAt));
        item.put(CREATED_AT, string(message.getCreatedAt().toString()));
        return Put.builder()
                .tableName(outboxTable)
                .item(item)
                .conditionExpression("attribute_not_exists(" + EVENT_ID + ")")
                .build();
    }

    static Put inboxPut(String inboxTable, String eventId, String eventType, String processedAt) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put(EVENT_ID, string(eventId));
        item.put(EVENT_TYPE, string(eventType));
        item.put(PROCESSED_AT, string(processedAt));
        return Put.builder()
                .tableName(inboxTable)
                .item(item)
                .conditionExpression("attribute_not_exists(" + EVENT_ID + ")")
                .build();
    }

    static TransactWriteItem transactionItem(Put put) {
        return TransactWriteItem.builder().put(put).build();
    }

    static AttributeValue string(String value) {
        return AttributeValue.builder().s(value).build();
    }

    static AttributeValue number(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
