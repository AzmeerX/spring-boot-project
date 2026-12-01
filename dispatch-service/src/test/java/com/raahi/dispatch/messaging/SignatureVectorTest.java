package com.raahi.dispatch.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shared signing vector from docs/EVENT_CONTRACTS.md. The Trip Service test
 * asserts the same string: if either implementation's canonicalisation drifts,
 * one of the two tests fails.
 */
class SignatureVectorTest {

    static final String SECRET = "raahi-local-dev-event-secret-0123456789";
    static final String EXPECTED_SIGNATURE =
            "9ed13ff231bcd71854d7bf6436221183ab840bff4479c03d5570dee7da95b0f8";

    static ObjectNode envelope() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode payload = mapper.createObjectNode();
        payload.put("tripId", "0b9e1f2a-3c4d-4e5f-8a9b-0c1d2e3f4a5b");
        payload.put("riderId", "3f0c8f4e-24b0-4a4e-9f2a-4b1c9d7e5a11");
        payload.put("pickupLatitude", 25.08);
        payload.put("pickupLongitude", 55.14);
        payload.put("fareAmount", new BigDecimal("42.50"));
        payload.put("currency", "AED");
        payload.put("requestedAt", "2026-11-30T12:00:00Z");

        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("eventId", "5f4b8a2e-9c1d-4c3e-8a7f-2b1d0e9c8a76");
        envelope.put("eventType", "TripRequested");
        envelope.put("schemaVersion", 1);
        envelope.put("aggregateType", "Trip");
        envelope.put("aggregateId", "0b9e1f2a-3c4d-4e5f-8a9b-0c1d2e3f4a5b");
        envelope.put("aggregateVersion", 1);
        envelope.put("occurredAt", "2026-11-30T12:00:00Z");
        envelope.put("correlationId", "0b9e1f2a-3c4d-4e5f-8a9b-0c1d2e3f4a5b");
        envelope.putNull("causationId");
        envelope.set("payload", payload);
        return envelope;
    }

    @Test
    void matchesTheDocumentedVector() throws Exception {
        String canonical = CanonicalJson.signingString(envelope());
        String signature = new HmacSigner(SECRET).sign(canonical);

        assertThat(signature).isEqualTo(EXPECTED_SIGNATURE);
    }
}
