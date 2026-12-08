package com.raahi.dispatch.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A log line is only useful to a machine if it parses. These tests pin the
 * field set and prove that quotes and newlines cannot break the JSON.
 */
class JsonLogLayoutTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    private LoggingEvent event(String message) {
        LoggerContext context = new LoggerContext();
        return new LoggingEvent("com.raahi.dispatch.Test", context.getLogger("com.raahi.dispatch.Test"),
                Level.INFO, message, null, null);
    }

    @Test
    @DisplayName("emits every correlation field as valid JSON")
    void emitsAllFields() throws Exception {
        MDC.put("correlationId", "corr-123");
        MDC.put("causationId", "4f6a1c7e-1111-4a11-8111-111111111111");
        MDC.put("eventId", "9a8b7c6d-2222-4b22-8222-222222222222");
        MDC.put("eventType", "DriverAssigned");
        MDC.put("aggregateId", "9a8b7c6d-3333-4c33-8333-333333333333");
        MDC.put("operation", "DriverAssigned");
        MDC.put("outcome", "APPLIED");

        JsonLogLayout layout = new JsonLogLayout();
        layout.setServiceName("dispatch-service");
        String line = layout.doLayout(event("trip_assigned"));

        JsonNode json = mapper.readTree(line);
        assertThat(json.path("timestamp").asText()).endsWith("Z");
        assertThat(json.path("level").asText()).isEqualTo("INFO");
        assertThat(json.path("service").asText()).isEqualTo("dispatch-service");
        assertThat(json.path("logger").asText()).isEqualTo("com.raahi.dispatch.Test");
        assertThat(json.path("correlationId").asText()).isEqualTo("corr-123");
        assertThat(json.path("causationId").asText()).isEqualTo("4f6a1c7e-1111-4a11-8111-111111111111");
        assertThat(json.path("eventId").asText()).isEqualTo("9a8b7c6d-2222-4b22-8222-222222222222");
        assertThat(json.path("eventType").asText()).isEqualTo("DriverAssigned");
        assertThat(json.path("aggregateId").asText()).isEqualTo("9a8b7c6d-3333-4c33-8333-333333333333");
        assertThat(json.path("operation").asText()).isEqualTo("DriverAssigned");
        assertThat(json.path("outcome").asText()).isEqualTo("APPLIED");
        assertThat(json.path("message").asText()).isEqualTo("trip_assigned");
        // Exactly one newline: one JSON object per line.
        assertThat(line.endsWith("}\n")).isTrue();
    }

    @Test
    @DisplayName("escapes quotes, backslashes and newlines instead of producing invalid JSON")
    void escapesUnsafeMessage() throws Exception {
        JsonLogLayout layout = new JsonLogLayout();
        String line = layout.doLayout(event("payload=\"{\\\"secret\\\":1}\"\\nforged line"));

        assertThat(line.split("\n")).hasSize(1);
        JsonNode json = mapper.readTree(line);
        assertThat(json.path("message").asText()).contains("forged line");
    }

    @Test
    @DisplayName("never adds environment, header or credential fields")
    void onlyEmitsWhitelistedFields() throws Exception {
        JsonLogLayout layout = new JsonLogLayout();
        String line = layout.doLayout(event("request handled"));
        JsonNode json = mapper.readTree(line);

        java.util.Set<String> names = new java.util.HashSet<>();
        json.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactlyInAnyOrder("timestamp", "level", "service", "logger", "thread",
                "correlationId", "causationId", "eventId", "eventType", "aggregateId", "operation",
                "outcome", "message");
    }
}
