package com.raahi.dispatch.logging;

import com.raahi.dispatch.messaging.EventEnvelope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.assertj.core.api.Assertions.assertThat;

class LogContextTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    private EventEnvelope envelope() {
        EventEnvelope envelope = new EventEnvelope();
        envelope.setEventId("11111111-1111-4111-8111-111111111111");
        envelope.setEventType("DriverAssigned");
        envelope.setAggregateId("22222222-2222-4222-8222-222222222222");
        envelope.setCorrelationId("corr-abc");
        envelope.setCausationId("33333333-3333-4333-8333-333333333333");
        return envelope;
    }

    @Test
    @DisplayName("binds every field the JSON layout reads")
    void appliesEnvelopeIdentity() {
        LogContext.apply(envelope());

        assertThat(MDC.get("correlationId")).isEqualTo("corr-abc");
        assertThat(MDC.get("causationId")).isEqualTo("33333333-3333-4333-8333-333333333333");
        assertThat(MDC.get("eventId")).isEqualTo("11111111-1111-4111-8111-111111111111");
        assertThat(MDC.get("eventType")).isEqualTo("DriverAssigned");
        assertThat(MDC.get("aggregateId")).isEqualTo("22222222-2222-4222-8222-222222222222");
        assertThat(MDC.get("operation")).isEqualTo("DriverAssigned");
    }

    @Test
    @DisplayName("clears every key, so a reused worker thread carries nothing forward")
    void clearRemovesEverything() {
        LogContext.apply(envelope());
        LogContext.outcome("APPLIED");

        LogContext.clear();

        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
    }

    @Test
    @DisplayName("a null envelope leaves the previous context untouched, not half-cleared")
    void nullEnvelopeIsNoOp() {
        MDC.put("correlationId", "previous");
        LogContext.apply(null);
        assertThat(MDC.get("correlationId")).isEqualTo("previous");
    }
}
