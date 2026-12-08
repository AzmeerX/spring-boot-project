package com.raahi.dispatch.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.LayoutBase;
import org.slf4j.MDC;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * One JSON object per line.
 *
 * <p>Hand-written rather than pulled in as an encoder dependency: the repository
 * stays Java 8 + Spring Boot 2.7 with no extra library, and the field list is the
 * point — a log line only helps trace a ride if it carries the correlation id,
 * the event it belongs to and the outcome.</p>
 *
 * <p>Nothing enumerates headers, bodies or the environment, so credentials cannot
 * leak through this layout by accident. Every value is escaped, so a message
 * containing quotes or newlines still produces parseable JSON.</p>
 */
public class JsonLogLayout extends LayoutBase<ILoggingEvent> {

    /** Thread-safe, unlike SimpleDateFormat, and always UTC. */
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private String serviceName = "dispatch-service";

    public void setServiceName(String serviceName) {
        if (serviceName != null && !serviceName.isEmpty()) {
            this.serviceName = serviceName;
        }
    }

    @Override
    public String doLayout(ILoggingEvent event) {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        field(sb, "timestamp", timestamp(event.getTimeStamp()), false);
        field(sb, "level", event.getLevel().toString(), true);
        field(sb, "service", serviceName, true);
        field(sb, "logger", event.getLoggerName(), true);
        field(sb, "thread", event.getThreadName(), true);
        field(sb, "correlationId", MDC.get("correlationId"), true);
        field(sb, "causationId", MDC.get("causationId"), true);
        field(sb, "eventId", MDC.get("eventId"), true);
        field(sb, "eventType", MDC.get("eventType"), true);
        field(sb, "aggregateId", MDC.get("aggregateId"), true);
        field(sb, "operation", MDC.get("operation"), true);
        field(sb, "outcome", MDC.get("outcome"), true);
        field(sb, "message", event.getFormattedMessage(), true);

        IThrowableProxy thrown = event.getThrowableProxy();
        if (thrown != null) {
            field(sb, "exception", thrown.getClassName() + ": " + thrown.getMessage(), true);
        }
        sb.append('}');
        sb.append('\n');
        return sb.toString();
    }

    private static String timestamp(long millis) {
        return TIMESTAMP.format(Instant.ofEpochMilli(millis));
    }

    private static void field(StringBuilder sb, String name, String value, boolean comma) {
        if (comma) {
            sb.append(',');
        }
        sb.append('"').append(name).append('"').append(':');
        if (value == null) {
            sb.append("null");
            return;
        }
        sb.append('"').append(escape(value)).append('"');
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 16);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }
}
