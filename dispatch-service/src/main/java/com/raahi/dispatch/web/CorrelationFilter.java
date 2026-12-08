package com.raahi.dispatch.web;

import com.raahi.dispatch.logging.CorrelationContext;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Puts a correlation id on every request and makes sure it leaves again.
 *
 * <p>Runs before authentication so a rejected request is still traceable. The id
 * arrives in {@code X-Correlation-ID} when a caller already has one, otherwise a
 * UUID is generated. It is echoed on the response so a client can quote it, and
 * placed in the MDC so every log line for the request carries it.</p>
 *
 * <p>Validation is a strict allow-list: 8–64 characters of
 * {@code [A-Za-z0-9._-]}. An inbound value that fails it is <em>replaced</em>
 * rather than rejected — a bad correlation header must not break a ride, but it
 * also must not be trusted into a log file (log injection) or a metric label.
 * That policy is deliberate and documented in {@code docs/M4_4C_OBSERVABILITY.md}.</p>
 *
 * <p>{@code X-Causation-ID} is validated the same way but is optional: absence
 * means "this request is the cause", and that must stay distinguishable from "a
 * random id was generated".</p>
 *
 * <p>The MDC is cleared in a {@code finally} block: worker threads are pooled, and
 * a leaked id would attribute one rider's request to the next one's logs.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Correlation-ID";
    public static final String CAUSATION_HEADER = "X-Causation-ID";

    private static final Pattern ALLOWED = Pattern.compile("^[A-Za-z0-9._-]{8,64}$");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String correlationId = sanitise(request.getHeader(HEADER));
        String causationId = optional(request.getHeader(CAUSATION_HEADER));

        // A pooled thread may still carry keys from a previous task if something
        // ran outside this filter (an embedded call); start from a known state.
        CorrelationContext.clearAll();
        CorrelationContext.put(CorrelationContext.CORRELATION, correlationId);
        CorrelationContext.put(CorrelationContext.CAUSATION, causationId);
        CorrelationContext.setOperation("http:" + request.getMethod());
        response.setHeader(HEADER, correlationId);
        try {
            chain.doFilter(request, response);
        } finally {
            CorrelationContext.clearAll();
        }
    }

    /** @return the inbound id when it is safe, otherwise a fresh one */
    static String sanitise(String candidate) {
        if (candidate != null && ALLOWED.matcher(candidate).matches()) {
            return candidate;
        }
        return UUID.randomUUID().toString();
    }

    /** @return the inbound value when it is safe, otherwise {@code null} */
    static String optional(String candidate) {
        return candidate != null && ALLOWED.matcher(candidate).matches() ? candidate : null;
    }
}
