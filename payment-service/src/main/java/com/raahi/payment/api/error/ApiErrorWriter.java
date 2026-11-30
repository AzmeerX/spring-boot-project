package com.raahi.payment.api.error;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;

/**
 * Builds error bodies for outcomes that are <em>committed</em> (a declined
 * authorization, a failed refund) and therefore have to be stored verbatim for
 * idempotent replay. Those bodies carry no request path: the stored response is
 * the operation's outcome, not a rendering of the replaying request.
 *
 * <p>Exceptions throw their way to {@link GlobalExceptionHandler}, which adds
 * the path of the request that failed.</p>
 */
@Component
public class ApiErrorWriter {

    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ApiErrorWriter(ObjectMapper objectMapper, Clock clock) {
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public String json(HttpStatus status, String code, String message) {
        ApiError error = new ApiError(Instant.now(clock), status.value(), status.getReasonPhrase(),
                code, message, null, null);
        try {
            return objectMapper.writeValueAsString(error);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("ApiError must be serialisable", e);
        }
    }
}
