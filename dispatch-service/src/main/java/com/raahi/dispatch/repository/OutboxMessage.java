package com.raahi.dispatch.repository;

import java.time.Instant;
import java.util.UUID;

/**
 * One dispatch outbox event, built by the service and persisted by the
 * repository inside the same DynamoDB transaction as the assignment.
 */
public final class OutboxMessage {

    private final UUID eventId;
    private final String eventType;
    private final UUID aggregateId;
    private final String body;
    private final Instant createdAt;

    public OutboxMessage(UUID eventId, String eventType, UUID aggregateId, String body, Instant createdAt) {
        this.eventId = eventId;
        this.eventType = eventType;
        this.aggregateId = aggregateId;
        this.body = body;
        this.createdAt = createdAt;
    }

    public UUID getEventId() {
        return eventId;
    }

    public String getEventType() {
        return eventType;
    }

    public UUID getAggregateId() {
        return aggregateId;
    }

    public String getBody() {
        return body;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
