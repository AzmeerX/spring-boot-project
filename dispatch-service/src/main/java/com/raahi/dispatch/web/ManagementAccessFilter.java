package com.raahi.dispatch.web;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Keeps the administrative actuator surface from being readable by anyone who
 * can reach the application port.
 *
 * <p>{@code /actuator/health} and {@code /actuator/info} stay open: container
 * health checks and the smoke test need them without a credential. Everything
 * else — the Prometheus scrape, the meter catalogue — requires a bearer token
 * configured through {@code RAAHI_MANAGEMENT_TOKEN}. Prometheus sends it from
 * {@code docker/prometheus/prometheus.yml}; a human can send the same header
 * with curl.</p>
 *
 * <p>The comparison is constant-time so the token cannot be discovered byte by
 * byte through response timing. When no token is configured the guard is
 * disabled, which is only appropriate for a unit test that starts the context
 * without environment configuration.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ManagementAccessFilter extends OncePerRequestFilter {

    private static final String PREFIX = "/actuator/";
    private static final String BEARER = "Bearer ";
    public static final String TOKEN_HEADER = "X-Raahi-Management-Token";

    private final byte[] expectedToken;

    public ManagementAccessFilter(
            @org.springframework.beans.factory.annotation.Value("${raahi.management.token:}") String token) {
        this.expectedToken = token == null ? new byte[0] : token.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith(PREFIX) || isOpen(path) || expectedToken.length == 0) {
            chain.doFilter(request, response);
            return;
        }
        String authorization = request.getHeader("Authorization");
        String supplied = authorization != null && authorization.startsWith(BEARER)
                ? authorization.substring(BEARER.length())
                : request.getHeader(TOKEN_HEADER);
        if (matches(supplied)) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.getWriter().write("{\"code\":\"MANAGEMENT_UNAUTHORIZED\",\"status\":401,"
                + "\"message\":\"A management token is required for this endpoint\"}");
    }

    private static boolean isOpen(String path) {
        return path.equals("/actuator/health") || path.startsWith("/actuator/health/")
                || path.equals("/actuator/info");
    }

    private boolean matches(String supplied) {
        if (supplied == null) {
            return false;
        }
        return MessageDigest.isEqual(expectedToken, supplied.getBytes(StandardCharsets.UTF_8));
    }
}
