package com.raahi.dispatch.api.error;

import com.raahi.dispatch.domain.exception.AssignmentConflictException;
import com.raahi.dispatch.domain.exception.AssignmentNotFoundException;
import com.raahi.dispatch.domain.exception.ConcurrentUpdateException;
import com.raahi.dispatch.domain.exception.DriverAlreadyExistsException;
import com.raahi.dispatch.domain.exception.DriverNotFoundException;
import com.raahi.dispatch.domain.exception.InvalidAssignmentStateException;
import com.raahi.dispatch.domain.exception.InvalidDriverStateException;
import com.raahi.dispatch.domain.exception.InvalidRequestException;
import com.raahi.dispatch.domain.exception.NoDriverAvailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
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
 * One error contract for the whole service.
 *
 * <p>Status policy: 400 for a request that cannot be understood or honoured as
 * sent, 404 for unknown ids, 409 for anything that conflicts with the current
 * state of the world (including "no driver could be reserved"), 415/405 for
 * protocol mistakes, 500 only for genuine faults.</p>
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
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request validation failed", request, violations);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiError> handleConstraintViolation(ConstraintViolationException ex,
                                                              HttpServletRequest request) {
        List<ApiError.FieldViolation> violations = new ArrayList<>();
        for (ConstraintViolation<?> violation : ex.getConstraintViolations()) {
            violations.add(new ApiError.FieldViolation(
                    violation.getPropertyPath().toString(), violation.getMessage()));
        }
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request validation failed", request, violations);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> handleUnreadable(HttpMessageNotReadableException ex,
                                                     HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "INVALID_PAYLOAD",
                "Request body is missing or malformed", request, null);
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    public ResponseEntity<ApiError> handleParameter(Exception ex, HttpServletRequest request) {
        String message = ex instanceof MissingServletRequestParameterException
                ? "Required parameter '" + ((MissingServletRequestParameterException) ex).getParameterName() + "' is missing"
                : "Parameter '" + ((MethodArgumentTypeMismatchException) ex).getName() + "' has an invalid value";
        return build(HttpStatus.BAD_REQUEST, "INVALID_PARAMETER", message, request, null);
    }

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

    @ExceptionHandler(DriverNotFoundException.class)
    public ResponseEntity<ApiError> handleDriverNotFound(DriverNotFoundException ex,
                                                         HttpServletRequest request) {
        return build(HttpStatus.NOT_FOUND, "DRIVER_NOT_FOUND", ex.getMessage(), request, null);
    }

    @ExceptionHandler(AssignmentNotFoundException.class)
    public ResponseEntity<ApiError> handleAssignmentNotFound(AssignmentNotFoundException ex,
                                                             HttpServletRequest request) {
        return build(HttpStatus.NOT_FOUND, "ASSIGNMENT_NOT_FOUND", ex.getMessage(), request, null);
    }

    @ExceptionHandler(DriverAlreadyExistsException.class)
    public ResponseEntity<ApiError> handleDriverExists(DriverAlreadyExistsException ex,
                                                       HttpServletRequest request) {
        return build(HttpStatus.CONFLICT, "DRIVER_ALREADY_EXISTS", ex.getMessage(), request, null);
    }

    @ExceptionHandler(InvalidDriverStateException.class)
    public ResponseEntity<ApiError> handleDriverState(InvalidDriverStateException ex,
                                                      HttpServletRequest request) {
        return build(HttpStatus.CONFLICT, "INVALID_DRIVER_STATE", ex.getMessage(), request, null);
    }

    @ExceptionHandler(InvalidAssignmentStateException.class)
    public ResponseEntity<ApiError> handleAssignmentState(InvalidAssignmentStateException ex,
                                                          HttpServletRequest request) {
        return build(HttpStatus.CONFLICT, "INVALID_ASSIGNMENT_STATE", ex.getMessage(), request, null);
    }

    @ExceptionHandler(AssignmentConflictException.class)
    public ResponseEntity<ApiError> handleAssignmentConflict(AssignmentConflictException ex,
                                                             HttpServletRequest request) {
        return build(HttpStatus.CONFLICT, "ASSIGNMENT_CONFLICT", ex.getMessage(), request, null);
    }

    @ExceptionHandler(NoDriverAvailableException.class)
    public ResponseEntity<ApiError> handleNoDriver(NoDriverAvailableException ex,
                                                   HttpServletRequest request) {
        return build(HttpStatus.CONFLICT, "NO_DRIVER_AVAILABLE", ex.getMessage(), request, null);
    }

    @ExceptionHandler(ConcurrentUpdateException.class)
    public ResponseEntity<ApiError> handleConcurrentUpdate(ConcurrentUpdateException ex,
                                                           HttpServletRequest request) {
        return build(HttpStatus.CONFLICT, "CONCURRENT_UPDATE", ex.getMessage(), request, null);
    }

    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<ApiError> handleInvalidRequest(InvalidRequestException ex,
                                                         HttpServletRequest request) {
        return build(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", ex.getMessage(), request, null);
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
        ApiError body = new ApiError(Instant.now(clock), status.value(), status.getReasonPhrase(),
                code, message, request.getRequestURI(), violations);
        return ResponseEntity.status(status).body(body);
    }
}
