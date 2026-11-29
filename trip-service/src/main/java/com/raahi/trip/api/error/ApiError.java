package com.raahi.trip.api.error;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Single error shape for every failure the API produces, so clients need one
 * parser. {@code code} is the stable, machine-readable discriminator;
 * {@code message} is human-readable and may change.
 */
public class ApiError {

    private final Instant timestamp;
    private final int status;
    private final String error;
    private final String code;
    private final String message;
    private final String path;
    private final List<FieldViolation> fieldErrors;

    public ApiError(Instant timestamp,
                    int status,
                    String error,
                    String code,
                    String message,
                    String path,
                    List<FieldViolation> fieldErrors) {
        this.timestamp = timestamp;
        this.status = status;
        this.error = error;
        this.code = code;
        this.message = message;
        this.path = path;
        this.fieldErrors = fieldErrors == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(fieldErrors));
    }

    public Instant getTimestamp() {
        return timestamp;
    }

    public int getStatus() {
        return status;
    }

    public String getError() {
        return error;
    }

    public String getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    public String getPath() {
        return path;
    }

    public List<FieldViolation> getFieldErrors() {
        return fieldErrors;
    }

    /** A single bean-validation failure. */
    public static class FieldViolation {

        private final String field;
        private final String message;

        public FieldViolation(String field, String message) {
            this.field = field;
            this.message = message;
        }

        public String getField() {
            return field;
        }

        public String getMessage() {
            return message;
        }
    }
}
