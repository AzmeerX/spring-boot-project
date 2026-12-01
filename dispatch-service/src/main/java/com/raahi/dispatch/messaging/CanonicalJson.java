package com.raahi.dispatch.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/**
 * Canonical form used for signing.
 *
 * <p>Signing the serialized envelope directly is fragile: two writers can emit
 * the same JSON with different key order or number formatting. Both sides
 * therefore canonicalise: object keys sorted, no whitespace, numbers rendered
 * without exponent or trailing zeros. The producer signs this string and the
 * consumer recomputes it from the parsed message — identical by construction
 * because it is derived from the JSON tree, not from Java field order.</p>
 */
public final class CanonicalJson {

    private CanonicalJson() {
    }

    /**
     * @param envelopeWithoutSignature parsed JSON object with the {@code signature}
     *                                 field removed
     */
    public static String signingString(JsonNode envelopeWithoutSignature) {
        StringBuilder text = new StringBuilder();
        append(text, envelopeWithoutSignature.path("eventId").asText());
        text.append('\u001f');
        append(text, envelopeWithoutSignature.path("eventType").asText());
        text.append('\u001f');
        text.append(envelopeWithoutSignature.path("schemaVersion").asInt());
        text.append('\u001f');
        append(text, envelopeWithoutSignature.path("aggregateType").asText());
        text.append('\u001f');
        append(text, envelopeWithoutSignature.path("aggregateId").asText());
        text.append('\u001f');
        text.append(envelopeWithoutSignature.path("aggregateVersion").asInt());
        text.append('\u001f');
        append(text, envelopeWithoutSignature.path("occurredAt").asText());
        text.append('\u001f');
        append(text, envelopeWithoutSignature.path("correlationId").asText());
        text.append('\u001f');
        JsonNode causation = envelopeWithoutSignature.path("causationId");
        append(text, causation.isNull() || causation.isMissingNode() ? "" : causation.asText());
        text.append('\u001f');
        text.append(canonical(envelopeWithoutSignature.path("payload")));
        return text.toString();
    }

    /** Compact JSON with sorted object keys. */
    public static String canonical(JsonNode node) {
        StringBuilder text = new StringBuilder();
        write(text, node);
        return text.toString();
    }

    private static void write(StringBuilder text, JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            text.append("null");
        } else if (node.isObject()) {
            List<String> names = new ArrayList<>();
            for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
                names.add(it.next());
            }
            Collections.sort(names);
            text.append('{');
            boolean first = true;
            for (String name : names) {
                if (!first) {
                    text.append(',');
                }
                first = false;
                append(text, name);
                text.append(':');
                write(text, node.get(name));
            }
            text.append('}');
        } else if (node.isArray()) {
            text.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    text.append(',');
                }
                write(text, node.get(i));
            }
            text.append(']');
        } else if (node.isNumber()) {
            BigDecimal value = node.decimalValue().stripTrailingZeros();
            text.append(value.signum() == 0 ? "0" : value.toPlainString());
        } else if (node.isBoolean()) {
            text.append(node.booleanValue());
        } else {
            append(text, node.asText());
        }
    }

    private static void append(StringBuilder text, String value) {
        text.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    text.append("\\\"");
                    break;
                case '\\':
                    text.append("\\\\");
                    break;
                case '\n':
                    text.append("\\n");
                    break;
                case '\r':
                    text.append("\\r");
                    break;
                case '\t':
                    text.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        text.append(String.format("\\u%04x", (int) c));
                    } else {
                        text.append(c);
                    }
            }
        }
        text.append('"');
    }

    /** Convenience for producers: sign the envelope's own JSON tree. */
    public static ObjectNode withoutSignature(ObjectNode envelope) {
        ObjectNode copy = envelope.deepCopy();
        copy.remove("signature");
        return copy;
    }
}
