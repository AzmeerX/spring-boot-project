package com.raahi.trip.api.error;

import com.raahi.trip.domain.exception.IdempotencyKeyConflictException;
import com.raahi.trip.domain.exception.InvalidTripRequestException;
import com.raahi.trip.domain.exception.InvalidTripStateException;
import com.raahi.trip.domain.exception.TripNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import javax.servlet.http.HttpServletRequest;
import javax.validation.ConstraintViolation;
import javax.validation.ConstraintViolationException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Translates every exception the API can raise into one error contract.
 *
 * <p>Status code policy:</p>
 * <ul>
 *   <li>400 — malformed payload, failed bean validation, invalid parameter type,
 *       semantically invalid request</li>
 *   <li>404 — unknown trip id</li>
 *   <li>409 — the request is valid but conflicts with the trip's current state</li>
 *   <li>500 — anything unexpected (logged, details not leaked)</li>
 * </ul>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final Clock clock;

    public GlobalExceptionHandler(Clock clock) {
        this.clock = clock;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> handleValidation(MethodArgumentNotValidException ex,
                                                     HttpServletRequest request) {
        List<ApiError.FieldViolation> violations = new ArrayList<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            violations.add(new ApiError.FieldViolation(fieldError.getField(), fieldError.getDefaultMessage()));
        }
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                "Request validation failed", request, violations);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiError> handleConstraintViolation(ConstraintViolationException ex,
                                                              HttpServletRequest request) {
        List<ApiError.FieldViolation> violations = new ArrayList<>();
        for (ConstraintViolation<?> violation : ex.getConstraintViolations()) {
            violations.add(new ApiError.FieldViolation(
                    violation.getPropertyPath().toString(), violation.getMessage()));
        }
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                "Request validation failed", request, violations);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleUnreadable(HttpMessageNotReadableException ex,
                                                     HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD",
                "Request body is missing or malformed", request, null);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> handleTypeMismatch(MethodArgumentTypeMismatchException ex,
                                                       HttpServletRequest request) {
        String message = "Parameter '" + ex.getName() + "' has an invalid value";
        return build(HttpStatus.BAD_REQUEST, "INVALID_PARAMETER", message, request, null);
    }

    /**
     * A client sent a body this endpoint cannot read (e.g. a POST with
     * form-encoded content to a JSON endpoint). 415 is the honest answer; letting
     * it fall through to the catch-all would report a server fault.
     */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiError> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex,
                                                               HttpServletRequest request) {
        return build(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                "Content type '" + ex.getContentType() + "' is not supported; send application/json",
                request, null);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiError> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex,
                                                             HttpServletRequest request) {
        return build(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", ex.getMessage(), request, null);
    }

    @ExceptionHandler(TripNotFoundException.class)
    public ResponseEntity<ApiError> handleNotFound(TripNotFoundException ex,
                                                   HttpServletRequest request) {
        return build(HttpStatus.NOT_FOUND, "TRIP_NOT_FOUND", ex.getMessage(), request, null);
    }

    @ExceptionHandler(InvalidTripRequestException.class)
    public ResponseEntity<ApiError> handleInvalidRequest(InvalidTripRequestException ex,
                                                         HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "INVALID_TRIP_REQUEST", ex.getMessage(), request, null);
    }

    /**
     * The exception message already names the current status, the rejected
     * target status and the statuses that would have been accepted, so the
     * client can act on the 409 without a second round trip.
     */
    @ExceptionHandler(InvalidTripStateException.class)
    public ResponseEntity<ApiError> handleInvalidState(InvalidTripStateException ex,
                                                       HttpServletRequest request) {
        return build(HttpStatus.CONFLICT, "INVALID_TRIP_STATE", ex.getMessage(), request, null);
    }

    /**
     * Two requests changed the same trip at once; the loser's JPA {@code @Version}
     * check failed at commit. The client's data is stale, not invalid: it must
     * reload the trip and decide again. Reporting 500 would suggest a server bug
     * and invite blind retries that would fail the same way.
     *
     * <p>{@link OptimisticLockingFailureException} is handled rather than only
     * its {@code Object...} subclass: Spring translates a version mismatch to
     * different subclasses depending on whether it was detected at flush or at
     * commit, and all of them mean the same thing to a client.</p>
     */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ApiError> handleOptimisticLock(OptimisticLockingFailureException ex,
                                                         HttpServletRequest request) {
        log.debug("Optimistic locking conflict on {} {}: {}",
                request.getMethod(), request.getRequestURI(), ex.getMessage());
        return build(HttpStatus.CONFLICT, "CONCURRENT_MODIFICATION",
                "The trip was modified by another request; reload it and retry", request, null);
    }

    /**
     * The idempotency key is already bound to a different request payload.
     * Replaying the earlier trip would answer a question the client did not ask.
     */
    @ExceptionHandler(IdempotencyKeyConflictException.class)
    public ResponseEntity<ApiError> handleIdempotencyConflict(IdempotencyKeyConflictException ex,
                                                              HttpServletRequest request) {
        return build(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_CONFLICT", ex.getMessage(), request, null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleUnexpected(Exception ex, HttpServletRequest request) {
        log.error("Unhandled exception while processing {} {}", request.getMethod(), request.getRequestURI(), ex);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                "An unexpected error occurred", request, null);
    }

    private ResponseEntity<ApiError> build(HttpStatus status,
                                           String code,
                                           String message,
                                           HttpServletRequest request,
                                           List<ApiError.FieldViolation> violations) {
        ApiError body = new ApiError(
                Instant.now(clock),
                status.value(),
                status.getReasonPhrase(),
                code,
                message,
                request.getRequestURI(),
                violations);
        return ResponseEntity.status(status).body(body);
    }
}
