package com.raahi.dispatch.web;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import javax.servlet.FilterChain;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The correlation filter is the only place a request's identity enters the
 * system, so these tests pin down the three behaviours the contract promises:
 * generate when absent, preserve when valid, replace when unsafe.
 */
class CorrelationFilterTest {

    private final CorrelationFilter filter = new CorrelationFilter();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    @DisplayName("generates a UUID when the header is absent, echoes it, and exposes it to the request")
    void generatesWhenAbsent() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/trips");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> seen = new AtomicReference<>();

        FilterChain chain = (req, res) -> seen.set(MDC.get("correlationId"));
        filter.doFilter(request, response, chain);

        assertThat(seen.get()).isNotNull();
        assertThat(UUID.fromString(seen.get())).isNotNull();
        assertThat(response.getHeader("X-Correlation-ID")).isEqualTo(seen.get());
        // The pooled thread must not keep the value after the request.
        assertThat(MDC.get("correlationId")).isNull();
    }

    @Test
    @DisplayName("preserves a valid inbound id exactly")
    void preservesValidId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/trips");
        request.addHeader("X-Correlation-ID", "ride-check-9f2a");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> seen = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> seen.set(MDC.get("correlationId")));

        assertThat(seen.get()).isEqualTo("ride-check-9f2a");
        assertThat(response.getHeader("X-Correlation-ID")).isEqualTo("ride-check-9f2a");
    }

    @Test
    @DisplayName("replaces an unsafe id rather than trusting it into logs")
    void replacesInvalidId() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/trips");
        // Space, semicolon and newline injection are all outside the allow-list.
        request.addHeader("X-Correlation-ID", "bad id;\nforged=1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> seen = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> seen.set(MDC.get("correlationId")));

        assertThat(seen.get()).isNotEqualTo("bad id;\nforged=1");
        assertThat(UUID.fromString(seen.get())).isNotNull();
    }

    @Test
    @DisplayName("carries an optional causation id, and leaves it absent when not supplied")
    void causationIsOptional() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/trips");
        request.addHeader("X-Correlation-ID", "corr-0001");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> causation = new AtomicReference<>("unset");

        filter.doFilter(request, response, (req, res) -> causation.set(MDC.get("causationId")));
        assertThat(causation.get()).isNull();

        request = new MockHttpServletRequest("POST", "/api/v1/trips");
        request.addHeader("X-Correlation-ID", "corr-0001");
        request.addHeader("X-Causation-ID", "event-42");
        response = new MockHttpServletResponse();
        AtomicReference<String> withCause = new AtomicReference<>();
        filter.doFilter(request, response, (req, res) -> withCause.set(MDC.get("causationId")));

        assertThat(withCause.get()).isEqualTo("event-42");
    }

    @Test
    @DisplayName("clears the MDC even when the chain throws")
    void clearsOnFailure() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/trips");
        request.addHeader("X-Correlation-ID", "corr-failure-1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> filter.doFilter(request, response, (req, res) -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(MDC.get("correlationId")).isNull();
    }
}
