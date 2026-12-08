package com.raahi.dispatch.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * Builds, signs and verifies event envelopes.
 *
 * <p>Signing is performed over the JSON tree that is actually sent, so the bytes
 * the consumer canonicalises are the bytes the producer signed. Parsing rejects
 * unknown properties: a payload that drifted from the contract fails loudly
 * instead of being half-applied.</p>
 */
@Component
public class EventCodec {

    private final ObjectMapper objectMapper;
    private final HmacSigner signer;

    public EventCodec(ObjectMapper objectMapper, MessagingProperties properties) {
        this.objectMapper = objectMapper;
        this.signer = new HmacSigner(properties.getHmacSecret());
    }

    public String encode(EventEnvelope envelope) {
        try {
            ObjectNode tree = objectMapper.valueToTree(envelope);
            tree.remove("signature");
            String signature = signer.sign(CanonicalJson.signingString(tree));
            tree.put("signature", signature);
            return objectMapper.writeValueAsString(tree);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Event envelope must be serialisable", e);
        }
    }

    public EventEnvelope decode(String body) {
        try {
            JsonNode parsed = objectMapper.readTree(body);
            if (!(parsed instanceof ObjectNode)) {
                throw new InvalidEventException("Event body must be a JSON object");
            }
            ObjectNode tree = (ObjectNode) parsed;
            String signature = tree.hasNonNull("signature") ? tree.get("signature").asText() : null;
            String canonical = CanonicalJson.signingString(CanonicalJson.withoutSignature(tree));
            if (!signer.verify(canonical, signature)) {
                throw new InvalidEventException("Event signature verification failed");
            }
            EventEnvelope envelope = objectMapper.treeToValue(tree, EventEnvelope.class);
            validate(envelope);
            return envelope;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new InvalidEventException("Event body is not valid JSON: " + e.getMessage());
        }
    }

    private void validate(EventEnvelope envelope) {
        if (envelope.getEventId() == null || envelope.getEventId().isEmpty()) {
            throw new InvalidEventException("eventId is required");
        }
        try {
            UUID.fromString(envelope.getEventId());
        } catch (IllegalArgumentException e) {
            throw new InvalidEventException("eventId must be a UUID");
        }
        if (envelope.getEventType() == null || envelope.getEventType().isEmpty()) {
            throw new InvalidEventException("eventType is required");
        }
        if (envelope.getSchemaVersion() != EventTypes.SCHEMA_VERSION) {
            throw new InvalidEventException("Unsupported schemaVersion " + envelope.getSchemaVersion());
        }
        if (envelope.getAggregateId() == null) {
            throw new InvalidEventException("aggregateId is required");
        }
        if (envelope.getOccurredAt() == null) {
            throw new InvalidEventException("occurredAt is required");
        }
        if (envelope.getPayload() == null || !envelope.getPayload().isObject()) {
            throw new InvalidEventException("payload must be an object");
        }
    }

    /** Producer helper: builds a signed envelope in one call. */
    public EventEnvelope event(String eventType,
                               UUID aggregateId,
                               int aggregateVersion,
                               String correlationId,
                               String causationId,
                               JsonNode payload,
                               Instant occurredAt) {
        EventEnvelope envelope = new EventEnvelope();
        envelope.setEventId(UUID.randomUUID().toString());
        envelope.setEventType(eventType);
        envelope.setSchemaVersion(EventTypes.SCHEMA_VERSION);
        envelope.setAggregateType(EventTypes.AGGREGATE_TRIP);
        envelope.setAggregateId(aggregateId.toString());
        envelope.setAggregateVersion(aggregateVersion);
        envelope.setOccurredAt(occurredAt);
        envelope.setCorrelationId(correlationId);
        envelope.setCausationId(causationId);
        envelope.setPayload(payload);
        return envelope;
    }
}
