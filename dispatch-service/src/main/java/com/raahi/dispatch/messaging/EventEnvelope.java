package com.raahi.dispatch.messaging;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;

/**
 * The versioned envelope every Raahi event travels in.
 *
 * <p>Deliberately a plain data holder: it carries no behaviour and no domain
 * types, so the same shape can be produced and consumed by any service without a
 * shared module. The contract is documented in {@code docs/EVENT_CONTRACTS.md}.</p>
 */
public class EventEnvelope {

    private String eventId;
    private String eventType;
    private int schemaVersion;
    private String aggregateType;
    private String aggregateId;
    private int aggregateVersion;
    private Instant occurredAt;
    private String correlationId;
    private String causationId;
    private JsonNode payload;
    private String signature;

    public String getEventId() {
        return eventId;
    }

    public void setEventId(String eventId) {
        this.eventId = eventId;
    }

    public String getEventType() {
        return eventType;
    }

    public void setEventType(String eventType) {
        this.eventType = eventType;
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public void setSchemaVersion(int schemaVersion) {
        this.schemaVersion = schemaVersion;
    }

    public String getAggregateType() {
        return aggregateType;
    }

    public void setAggregateType(String aggregateType) {
        this.aggregateType = aggregateType;
    }

    public String getAggregateId() {
        return aggregateId;
    }

    public void setAggregateId(String aggregateId) {
        this.aggregateId = aggregateId;
    }

    public int getAggregateVersion() {
        return aggregateVersion;
    }

    public void setAggregateVersion(int aggregateVersion) {
        this.aggregateVersion = aggregateVersion;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }

    public void setOccurredAt(Instant occurredAt) {
        this.occurredAt = occurredAt;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public void setCorrelationId(String correlationId) {
        this.correlationId = correlationId;
    }

    public String getCausationId() {
        return causationId;
    }

    public void setCausationId(String causationId) {
        this.causationId = causationId;
    }

    public JsonNode getPayload() {
        return payload;
    }

    public void setPayload(JsonNode payload) {
        this.payload = payload;
    }

    public String getSignature() {
        return signature;
    }

    public void setSignature(String signature) {
        this.signature = signature;
    }
}
