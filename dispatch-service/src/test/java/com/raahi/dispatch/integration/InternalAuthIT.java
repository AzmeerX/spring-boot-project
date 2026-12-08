package com.raahi.dispatch.integration;

import com.raahi.dispatch.auth.InternalRequestSigner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The internal API must reject callers that do not hold the signing secret, and
 * must reject replays of requests that do.
 *
 * <p>These tests deliberately use a plain {@link RestTemplate} rather than the
 * signed one the rest of the suite uses: the point is to send exactly the
 * requests an attacker would send.</p>
 */
class InternalAuthIT extends AbstractDispatchIT {

    @LocalServerPort
    private int port;

    /** 64 hex characters that are not a valid signature. */
    private static final String ZERO_SIGNATURE =
            "0000000000000000000000000000000000000000000000000000000000000000";

    private final RestTemplate raw = new RestTemplate();
    private final InternalRequestSigner signer = new InternalRequestSigner(TEST_INTERNAL_SECRET);

    InternalAuthIT() {
        // A 401 on a streamed POST body cannot be read by the JDK client
        // (HttpRetryException), and those are exactly the responses under test, so
        // the body is buffered instead of streamed.
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setOutputStreaming(false);
        raw.setRequestFactory(factory);

        // 401/403/404 are the answers under test: they must come back as responses,
        // not as exceptions.
        raw.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) {
                return false;
            }
        });
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private ResponseEntity<String> call(HttpMethod method, String path, String body,
                                        String timestamp, String nonce, String signature) {
        HttpHeaders headers = new HttpHeaders();
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        if (timestamp != null) {
            headers.set(InternalRequestSigner.HEADER_TIMESTAMP, timestamp);
        }
        if (nonce != null) {
            headers.set(InternalRequestSigner.HEADER_NONCE, nonce);
        }
        if (signature != null) {
            headers.set(InternalRequestSigner.HEADER_SIGNATURE, signature);
        }
        return raw.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> signed(HttpMethod method, String path, String body,
                                          String nonce) {
        long timestamp = Instant.now().getEpochSecond();
        String signature = signer.sign(method.name(), path, timestamp, nonce,
                body == null ? new byte[0] : body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return call(method, path, body, Long.toString(timestamp), nonce, signature);
    }

    @Test
    @DisplayName("an unsigned internal request is rejected with 401")
    void unsignedRequestIsRejected() {
        ResponseEntity<String> response = call(HttpMethod.GET,
                "/internal/v1/dispatch/assignments/" + UUID.randomUUID(), null, null, null, null);

        assertThat(response.getStatusCodeValue()).isEqualTo(401);
        assertThat(response.getBody()).contains("MISSING_INTERNAL_SIGNATURE");
    }

    @Test
    @DisplayName("a wrong signature is rejected with 401")
    void invalidSignatureIsRejected() {
        String path = "/internal/v1/dispatch/assignments/" + UUID.randomUUID();
        ResponseEntity<String> response = call(HttpMethod.GET, path, null,
                Long.toString(Instant.now().getEpochSecond()), UUID.randomUUID().toString(),
                ZERO_SIGNATURE);

        assertThat(response.getStatusCodeValue()).isEqualTo(401);
        assertThat(response.getBody()).contains("INVALID_INTERNAL_SIGNATURE");
    }

    @Test
    @DisplayName("a signature that does not cover the body is rejected")
    void tamperedBodyIsRejected() {
        UUID tripId = UUID.randomUUID();
        String signedBody = json(assignmentBody(tripId, 25.08, 55.14, 5.0));
        // Same signature, different body: the content hash is part of the signed
        // string, so this must not authenticate.
        String tamperedBody = signedBody.replace(tripId.toString(), UUID.randomUUID().toString());
        long timestamp = Instant.now().getEpochSecond();
        String nonce = UUID.randomUUID().toString();
        String signature = signer.sign("POST", "/internal/v1/dispatch/assignments", timestamp,
                nonce, signedBody.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        ResponseEntity<String> response = call(HttpMethod.POST,
                "/internal/v1/dispatch/assignments", tamperedBody,
                Long.toString(timestamp), nonce, signature);

        assertThat(response.getStatusCodeValue()).isEqualTo(401);
        assertThat(response.getBody()).contains("INVALID_INTERNAL_SIGNATURE");
    }

    @Test
    @DisplayName("a stale timestamp is rejected with 403 — it is a replay, not a bad key")
    void staleTimestampIsRejected() {
        String path = "/internal/v1/dispatch/assignments/" + UUID.randomUUID();
        long stale = Instant.now().getEpochSecond() - 3600;
        String nonce = UUID.randomUUID().toString();
        String signature = signer.sign("GET", path, stale, nonce, new byte[0]);

        ResponseEntity<String> response = call(HttpMethod.GET, path, null,
                Long.toString(stale), nonce, signature);

        assertThat(response.getStatusCodeValue()).isEqualTo(403);
        assertThat(response.getBody()).contains("STALE_INTERNAL_REQUEST");
    }

    @Test
    @DisplayName("replaying a correctly signed request is rejected with 403")
    void replayedRequestIsRejected() {
        String path = "/internal/v1/dispatch/assignments/" + UUID.randomUUID();
        String nonce = UUID.randomUUID().toString();

        ResponseEntity<String> first = signed(HttpMethod.GET, path, null, nonce);
        ResponseEntity<String> second = signed(HttpMethod.GET, path, null, nonce);

        assertThat(first.getStatusCodeValue()).as("a valid signed request reaches the handler")
                .isEqualTo(404);
        assertThat(second.getStatusCodeValue()).isEqualTo(403);
        assertThat(second.getBody()).contains("REPLAYED_INTERNAL_REQUEST");
    }

    @Test
    @DisplayName("a correctly signed request is accepted")
    void signedRequestIsAccepted() {
        UUID driverId = registerAvailableDriver("auth-ok", 25.30, 55.40);
        String path = "/internal/v1/dispatch/assignments/" + UUID.randomUUID();

        ResponseEntity<String> response = signed(HttpMethod.GET, path, null,
                UUID.randomUUID().toString());

        assertThat(response.getStatusCodeValue()).as("404 means it got past the filter")
                .isEqualTo(404);
        assertThat(response.getBody()).doesNotContain("INTERNAL_SIGNATURE");
        assertThat(driverId).isNotNull();
    }

    @Test
    @DisplayName("the public API stays open — auth protects internal calls, not riders")
    void publicApiNeedsNoSignature() {
        ResponseEntity<String> response = call(HttpMethod.GET,
                "/api/v1/drivers/" + UUID.randomUUID(), null, null, null, null);

        assertThat(response.getStatusCodeValue()).isNotIn(401, 403);
    }
}
