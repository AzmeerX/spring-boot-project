package com.raahi.dispatch.logging;

import org.slf4j.MDC;

import java.util.UUID;

/**
 * The correlation state of the unit of work running on this thread.
 *
 * <p>Two entry points feed it: the HTTP filter (a request id, supplied or
 * generated) and the message consumer (the id carried by the event envelope).
 * Everything downstream — controllers, services, scheduled publishers — reads
 * the current value from here instead of threading a parameter through every
 * signature.</p>
 *
 * <p>MDC is thread-local and servlet/scheduler threads are pooled, so a value
 * that is set must also be removed. {@link #clearAll()} is the single place
 * that knows every key this service writes; filters and consumers call it in a
 * {@code finally} block.</p>
 */
public final class CorrelationContext {

    public static final String CORRELATION = "correlationId";
    public static final String CAUSATION = "causationId";
    public static final String EVENT_ID = "eventId";
    public static final String EVENT_TYPE = "eventType";
    public static final String AGGREGATE_ID = "aggregateId";
    public static final String OPERATION = "operation";
    public static final String OUTCOME = "outcome";

    private CorrelationContext() {
    }

    /** @return the id currently bound to this thread, or {@code null} */
    public static String currentCorrelationId() {
        return MDC.get(CORRELATION);
    }

    /**
     * @return the bound id, or a fresh UUID when the caller is not an HTTP
     *         request or message (tests, command-line use, scheduled work)
     */
    public static String currentCorrelationIdOrGenerate() {
        String current = MDC.get(CORRELATION);
        if (current != null && !current.isEmpty()) {
            return current;
        }
        return UUID.randomUUID().toString();
    }

    public static String currentCausationId() {
        return MDC.get(CAUSATION);
    }

    public static void setOperation(String operation) {
        put(OPERATION, operation);
    }

    public static void setOutcome(String outcome) {
        put(OUTCOME, outcome);
    }

    public static void put(String key, String value) {
        if (value == null || value.isEmpty()) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }

    /**
     * Removes every key this service writes. Called after each request and each
     * message so a reused worker thread cannot attribute one ride's log lines to
     * the next one.
     */
    public static void clearAll() {
        MDC.remove(CORRELATION);
        MDC.remove(CAUSATION);
        MDC.remove(EVENT_ID);
        MDC.remove(EVENT_TYPE);
        MDC.remove(AGGREGATE_ID);
        MDC.remove(OPERATION);
        MDC.remove(OUTCOME);
    }
}
