package com.raahi.dispatch.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventSignatureTest {

    private static final String SECRET = "raahi-test-secret-0123456789abcdef";

    private EventCodec codec(String secret) {
        MessagingProperties properties = new MessagingProperties();
        properties.setHmacSecret(secret);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        // Mirrors the service configuration: timestamps are ISO strings, so the
        // canonical bytes are stable across producer and consumer.
        mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return new EventCodec(mapper, properties);
    }

    private EventEnvelope event(EventCodec codec) {
        ObjectNode payload = new ObjectMapper().createObjectNode();
        payload.put("tripId", UUID.randomUUID().toString());
        payload.put("pickupLatitude", 25.08);
        payload.put("pickupLongitude", 55.14);
        return codec.event(EventTypes.TRIP_REQUESTED, UUID.randomUUID(), 1,
                "corr-1", null, payload, Instant.parse("2026-11-30T12:00:00Z"));
    }

    @Test
    void roundTripsASignedEnvelope() {
        EventCodec codec = codec(SECRET);
        EventEnvelope original = event(codec);

        EventEnvelope decoded = codec.decode(codec.encode(original));

        assertThat(decoded.getEventId()).isEqualTo(original.getEventId());
        assertThat(decoded.getEventType()).isEqualTo(EventTypes.TRIP_REQUESTED);
        assertThat(decoded.getCorrelationId()).isEqualTo("corr-1");
        assertThat(decoded.getPayload().get("pickupLatitude").asDouble()).isEqualTo(25.08);
    }

    @Test
    void rejectsATamperedPayload() {
        EventCodec codec = codec(SECRET);
        String body = codec.encode(event(codec));
        String tampered = body.replace("\"pickupLatitude\":25.08", "\"pickupLatitude\":25.09");

        assertThatThrownBy(() -> codec.decode(tampered))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("signature");
    }

    @Test
    void rejectsASignatureFromAnotherSecret() {
        // Must be a different secret of valid length (>= 32 chars), otherwise the
        // codec rejects it at construction and this never exercises verification.
        String otherSecret = "different-secret-0123456789abcdef";
        String body = codec(SECRET).encode(event(codec(SECRET)));
        assertThatThrownBy(() -> codec(otherSecret).decode(body))
                .isInstanceOf(InvalidEventException.class);
    }

    @Test
    void rejectsAShortSecretAtStartup() {
        assertThatThrownBy(() -> codec("too-short"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32");
    }

    @Test
    void rejectsAnUnknownSchemaVersion() {
        EventCodec codec = codec(SECRET);
        EventEnvelope envelope = event(codec);
        envelope.setSchemaVersion(99);
        String body = codec.encode(envelope);

        assertThatThrownBy(() -> codec.decode(body))
                .isInstanceOf(InvalidEventException.class)
                .hasMessageContaining("schemaVersion");
    }

    @Test
    void signatureIsStableAcrossSerialisationOfEquivalentPayloads() {
        EventCodec codec = codec(SECRET);
        ObjectMapper mapper = new ObjectMapper();

        ObjectNode first = mapper.createObjectNode();
        first.put("b", 2);
        first.put("a", 1);
        ObjectNode second = mapper.createObjectNode();
        second.put("a", 1);
        second.put("b", 2);

        assertThat(CanonicalJson.canonical(first)).isEqualTo(CanonicalJson.canonical(second));
        assertThat(CanonicalJson.canonical(first)).isEqualTo("{\"a\":1,\"b\":2}");
    }

    @Test
    void serialisesInstantsAsIso8601UtcAndSignsNumbersScaleIndependently() throws Exception {
        // Surefire forces Asia/Karachi, so an Instant rendered through the JVM zone
        // would come out as +05:00 here. Production config disables numeric dates.
        EventCodec codec = codec(SECRET);
        ObjectMapper mapper = new ObjectMapper();

        ObjectNode payload = mapper.createObjectNode();
        payload.put("fareAmount", new java.math.BigDecimal("42.50"));
        EventEnvelope envelope = codec.event(EventTypes.TRIP_REQUESTED, UUID.randomUUID(), 1,
                "corr-1", null, payload, Instant.parse("2026-11-30T12:00:00Z"));

        String wire = codec.encode(envelope);
        com.fasterxml.jackson.databind.JsonNode tree = mapper.readTree(wire);

        assertThat(tree.get("occurredAt").asText()).isEqualTo("2026-11-30T12:00:00Z");
        assertThat(wire).contains("\"occurredAt\":\"2026-11-30T12:00:00Z\"");

        // 42.50 and 42.5 must canonicalise to the same bytes, so a producer that
        // keeps scale and a consumer that re-parses still agree on the signature.
        String canonicalFromWire = CanonicalJson.signingString(CanonicalJson.withoutSignature((ObjectNode) tree));
        EventEnvelope tolerant = codec.event(EventTypes.TRIP_REQUESTED, UUID.randomUUID(), 1,
                "corr-1", null, payload, Instant.parse("2026-11-30T12:00:00Z"));
        assertThat(canonicalFromWire).contains("\"fareAmount\":42.5}").doesNotContain("42.50");
        assertThat(tolerant.getPayload().get("fareAmount").decimalValue().stripTrailingZeros().toPlainString())
                .isEqualTo("42.5");
    }
}
