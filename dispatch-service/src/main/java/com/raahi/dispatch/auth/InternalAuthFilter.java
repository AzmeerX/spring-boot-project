package com.raahi.dispatch.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;

/**
 * Rejects unauthenticated service-to-service requests.
 *
 * <p>Only {@code /internal/**} and {@code /ops/**} are guarded; the public API
 * keeps its own contract. Every rejection is logged with the reason and the
 * path — never the headers, because the signature and the secret are the two
 * things that must not end up in a log file.</p>
 *
 * <p>Status codes distinguish "you are not who you claim" (401) from "this
 * request is no longer valid" (403): an expired timestamp or a reused nonce is
 * a replay, not a bad key.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class InternalAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(InternalAuthFilter.class);

    private final InternalAuthProperties properties;
    private final InternalRequestSigner signer;
    private final ReplayCache replayCache;
    private final Clock clock;

    public InternalAuthFilter(InternalAuthProperties properties, Clock clock) {
        this.properties = properties;
        this.signer = new InternalRequestSigner(properties.getSecret());
        this.replayCache = new ReplayCache(10_000, clock);
        this.clock = clock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.isEnabled()) {
            return true;
        }
        String path = request.getRequestURI();
        return !(path.startsWith("/internal/") || path.startsWith("/ops/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String timestampHeader = request.getHeader(InternalRequestSigner.HEADER_TIMESTAMP);
        String nonce = request.getHeader(InternalRequestSigner.HEADER_NONCE);
        String signature = request.getHeader(InternalRequestSigner.HEADER_SIGNATURE);

        if (isBlank(timestampHeader) || isBlank(nonce) || isBlank(signature)) {
            reject(response, request, HttpStatus.UNAUTHORIZED, "MISSING_INTERNAL_SIGNATURE",
                    "Internal endpoints require " + InternalRequestSigner.HEADER_TIMESTAMP + ", "
                            + InternalRequestSigner.HEADER_NONCE + " and "
                            + InternalRequestSigner.HEADER_SIGNATURE);
            return;
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException e) {
            reject(response, request, HttpStatus.UNAUTHORIZED, "MALFORMED_INTERNAL_SIGNATURE",
                    "Timestamp header is not an epoch-seconds value");
            return;
        }

        long now = Instant.now(clock()).getEpochSecond();
        if (Math.abs(now - timestamp) > properties.getMaxSkewSeconds()) {
            reject(response, request, HttpStatus.FORBIDDEN, "STALE_INTERNAL_REQUEST",
                    "Signed request timestamp is outside the allowed window");
            return;
        }

        // Body bytes must be the ones that were signed. Reading them here consumes
        // the stream, so the request is wrapped and handed downstream intact.
        ContentCachingRequestWrapper wrapped = new ContentCachingRequestWrapper(request);
        byte[] body = readBody(wrapped);

        String pathAndQuery = request.getRequestURI()
                + (request.getQueryString() == null ? "" : "?" + request.getQueryString());

        if (!signer.verify(request.getMethod(), pathAndQuery, timestamp, nonce, body, signature)) {
            reject(response, request, HttpStatus.UNAUTHORIZED, "INVALID_INTERNAL_SIGNATURE",
                    "Signature does not match this request");
            return;
        }

        // Checked after the signature so an attacker cannot burn nonces they do not
        // possess and lock a legitimate caller out.
        if (!replayCache.claim(nonce, properties.getNonceTtlSeconds())) {
            reject(response, request, HttpStatus.FORBIDDEN, "REPLAYED_INTERNAL_REQUEST",
                    "This nonce has already been used");
            return;
        }

        chain.doFilter(new CachedBodyRequest(wrapped, body), response);
    }

    private void reject(HttpServletResponse response, HttpServletRequest request,
                        HttpStatus status, String code, String message) throws IOException {
        log.warn("internal_request_rejected path={} method={} status={} code={}",
                request.getRequestURI(), request.getMethod(), status.value(), code);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"timestamp\":\"" + Instant.now(clock()) + "\",\"status\":"
                + status.value() + ",\"error\":\"" + status.getReasonPhrase() + "\",\"code\":\""
                + code + "\",\"message\":\"" + message + "\",\"path\":\""
                + request.getRequestURI() + "\",\"fieldErrors\":[]}");
    }

    private static byte[] readBody(ContentCachingRequestWrapper request) throws IOException {
        byte[] buffer = new byte[4096];
        int read;
        while ((read = request.getInputStream().read(buffer)) != -1) {
            // Reading is what fills the wrapper's cache; the bytes themselves are
            // taken from getContentAsByteArray below.
        }
        return request.getContentAsByteArray();
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private Clock clock() {
        return clock;
    }

    /** Replays the bytes already read by the filter. */
    private static final class CachedBodyRequest extends javax.servlet.http.HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public javax.servlet.ServletInputStream getInputStream() {
            final java.io.ByteArrayInputStream stream =
                    new java.io.ByteArrayInputStream(body);
            return new javax.servlet.ServletInputStream() {
                @Override
                public int read() {
                    return stream.read();
                }

                @Override
                public boolean isFinished() {
                    return stream.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(javax.servlet.ReadListener listener) {
                    throw new UnsupportedOperationException("async reads are not supported");
                }
            };
        }

        @Override
        public java.io.BufferedReader getReader() {
            return new java.io.BufferedReader(new java.io.InputStreamReader(
                    new java.io.ByteArrayInputStream(body), StandardCharsets.UTF_8));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
