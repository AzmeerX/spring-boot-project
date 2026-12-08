package com.raahi.dispatch.integration;

import com.raahi.dispatch.auth.InternalRequestSigner;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

/**
 * Signs every request the integration tests send, the way a real caller must.
 *
 * <p>Tests that called {@code /internal/**} used to work unauthenticated; now they
 * have to prove they hold the secret, which is exactly the property the
 * production filter enforces. Signing centrally here means no individual test
 * can accidentally rely on an unauthenticated path.</p>
 */
final class InternalSigningInterceptor implements ClientHttpRequestInterceptor {

    private final InternalRequestSigner signer;

    InternalSigningInterceptor(String secret) {
        this.signer = new InternalRequestSigner(secret);
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body,
                                        ClientHttpRequestExecution execution) throws IOException {
        long timestamp = Instant.now().getEpochSecond();
        String nonce = UUID.randomUUID().toString();
        String pathAndQuery = request.getURI().getRawPath()
                + (request.getURI().getRawQuery() == null ? "" : "?" + request.getURI().getRawQuery());
        String signature = signer.sign(request.getMethod().name(), pathAndQuery,
                timestamp, nonce, body);

        request.getHeaders().set(InternalRequestSigner.HEADER_TIMESTAMP, Long.toString(timestamp));
        request.getHeaders().set(InternalRequestSigner.HEADER_NONCE, nonce);
        request.getHeaders().set(InternalRequestSigner.HEADER_SIGNATURE, signature);
        return execution.execute(request, body);
    }
}
