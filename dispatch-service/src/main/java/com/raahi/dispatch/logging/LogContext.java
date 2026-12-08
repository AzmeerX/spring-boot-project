package com.raahi.dispatch.logging;

import com.raahi.dispatch.messaging.EventEnvelope;

/**
 * Puts an event's identity into the logging context for the duration of its
 * handling.
 *
 * <p>Consumers run on pooled threads, so the id must be both set and removed: a
 * leaked value would attribute one ride's log lines to the next one, which is
 * worse than no correlation at all.</p>
 */
public final class LogContext {

    public static final String CORRELATION = CorrelationContext.CORRELATION;
    public static final String CAUSATION = CorrelationContext.CAUSATION;
    public static final String EVENT_ID = CorrelationContext.EVENT_ID;
    public static final String EVENT_TYPE = CorrelationContext.EVENT_TYPE;
    public static final String AGGREGATE_ID = CorrelationContext.AGGREGATE_ID;
    public static final String OPERATION = CorrelationContext.OPERATION;
    public static final String OUTCOME = CorrelationContext.OUTCOME;

    private LogContext() {
    }

    /**
     * Binds the envelope's identity and, as the operation, the event type: a log
     * reader filters on the same unit an event represents ("every DriverAssigned
     * line for this correlation id").
     */
    public static void apply(EventEnvelope envelope) {
        if (envelope == null) {
            return;
        }
        CorrelationContext.put(CORRELATION, envelope.getCorrelationId());
        CorrelationContext.put(CAUSATION, envelope.getCausationId());
        CorrelationContext.put(EVENT_ID, envelope.getEventId());
        CorrelationContext.put(EVENT_TYPE, envelope.getEventType());
        CorrelationContext.put(AGGREGATE_ID, envelope.getAggregateId());
        CorrelationContext.put(OPERATION, envelope.getEventType());
    }

    public static void outcome(String outcome) {
        CorrelationContext.setOutcome(outcome);
    }

    public static void clear() {
        CorrelationContext.clearAll();
    }
}
