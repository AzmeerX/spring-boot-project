package com.raahi.trip.integration;

import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.UUID;

/**
 * Signs internal requests exactly the way the services verify them.
 *
 * <p>This mirrors the production canonicalisation rather than approximating it:
 * {@code METHOD \n path?query \n timestamp \n nonce \n sha256hex(body)}. The E2E
 * classes talk to deployed containers over plain HTTP and have no Spring context
 * to borrow a signer from, so the rules are restated here — and the tests that
 * assert 401 for a tampered body and 403 for a replayed nonce are what keep this
 * copy honest.</p>
 */
final class InternalSigning {

    static final String HEADER_TIMESTAMP = "X-Raahi-Timestamp";
    static final String HEADER_NONCE = "X-Raahi-Nonce";
    static final String HEADER_SIGNATURE = "X-Raahi-Signature";

    /** Overridden by M4_E2E_INTERNAL_SECRET in the e2e compose profile. */
    private static final String DEFAULT_SECRET = "raahi-local-internal-signing-secret-dev";

    private InternalSigning() {
    }

    static String secret() {
        String value = System.getenv("M4_E2E_INTERNAL_SECRET");
        return value == null || value.isEmpty() ? DEFAULT_SECRET : value;
    }

    static TestRestTemplate signedRestTemplate() {
        TestRestTemplate template = new TestRestTemplate();
        // setInterceptors rebuilds the request factory; adding to the list returned
        // by getInterceptors() would be ignored.
        java.util.List<ClientHttpRequestInterceptor> chain = new java.util.ArrayList<>();
        chain.add(new SigningInterceptor(secret()));
        template.getRestTemplate().setInterceptors(chain);
        return template;
    }

    static String sign(String secret, String method, String pathAndQuery, long timestamp,
                       String nonce, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String canonical = method + '\n' + pathAndQuery + '\n' + timestamp + '\n' + nonce
                    + '\n' + sha256Hex(body);
            return toHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to sign test request", e);
        }
    }

    static String sha256Hex(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return toHex(digest.digest(body == null ? new byte[0] : body));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static final class SigningInterceptor implements ClientHttpRequestInterceptor {

        private final String secret;

        SigningInterceptor(String secret) {
            this.secret = secret;
        }

        @Override
        public ClientHttpResponse intercept(HttpRequest request, byte[] body,
                                            ClientHttpRequestExecution execution)
                throws IOException {
            long timestamp = Instant.now().getEpochSecond();
            String nonce = UUID.randomUUID().toString();
            String pathAndQuery = request.getURI().getRawPath()
                    + (request.getURI().getRawQuery() == null
                    ? "" : "?" + request.getURI().getRawQuery());
            request.getHeaders().set(HEADER_TIMESTAMP, Long.toString(timestamp));
            request.getHeaders().set(HEADER_NONCE, nonce);
            request.getHeaders().set(HEADER_SIGNATURE, sign(secret, request.getMethod().name(),
                    pathAndQuery, timestamp, nonce, body));
            return execution.execute(request, body);
        }
    }
}
