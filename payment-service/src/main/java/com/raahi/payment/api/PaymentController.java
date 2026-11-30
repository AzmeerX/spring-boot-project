package com.raahi.payment.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.raahi.payment.api.dto.AuthorizePaymentRequest;
import com.raahi.payment.api.dto.CreatePaymentRequest;
import com.raahi.payment.api.dto.LedgerResponse;
import com.raahi.payment.api.dto.PaymentResponse;
import com.raahi.payment.api.dto.RefundRequest;
import com.raahi.payment.exception.InvalidRequestException;
import com.raahi.payment.exception.MissingIdempotencyKeyException;
import com.raahi.payment.service.OperationResult;
import com.raahi.payment.service.PaymentService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.validation.Valid;
import java.net.URI;
import java.util.UUID;

/**
 * HTTP adapter only: map request to one service call, map the result back.
 * No business rule lives here.
 *
 * <p>Mutating endpoints require {@code Idempotency-Key}. A replay is marked with
 * {@code Idempotency-Replayed: true} and carries the original status and body,
 * byte for byte.</p>
 */
@RestController
@RequestMapping(path = "/api/v1/payments", produces = MediaType.APPLICATION_JSON_VALUE)
public class PaymentController {

    private final PaymentService payments;
    private final ObjectMapper objectMapper;

    public PaymentController(PaymentService payments, ObjectMapper objectMapper) {
        this.payments = payments;
        this.objectMapper = objectMapper;
    }

    @PostMapping
    public ResponseEntity<String> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         @Valid @RequestBody CreatePaymentRequest request) {
        OperationResult result = payments.create(request, requireKey(key));
        return respond(result, true);
    }

    @PostMapping("/{paymentId}/authorize")
    public ResponseEntity<String> authorize(@PathVariable UUID paymentId,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                            @Valid @RequestBody AuthorizePaymentRequest request) {
        return respond(payments.authorize(paymentId, request.getPaymentMethodToken(), requireKey(key)), false);
    }

    @PostMapping("/{paymentId}/capture")
    public ResponseEntity<String> capture(@PathVariable UUID paymentId,
                                          @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return respond(payments.capture(paymentId, requireKey(key)), false);
    }

    @PostMapping("/{paymentId}/void")
    public ResponseEntity<String> voidAuthorization(@PathVariable UUID paymentId,
                                                    @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return respond(payments.voidAuthorization(paymentId, requireKey(key)), false);
    }

    @PostMapping("/{paymentId}/refund")
    public ResponseEntity<String> refund(@PathVariable UUID paymentId,
                                         @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         @Valid @RequestBody RefundRequest request) {
        return respond(payments.refund(paymentId, request.getAmount(), request.getReason(), requireKey(key)), false);
    }

    @GetMapping("/{paymentId}")
    public PaymentResponse get(@PathVariable UUID paymentId) {
        return payments.get(paymentId);
    }

    @GetMapping("/{paymentId}/ledger")
    public LedgerResponse ledger(@PathVariable UUID paymentId) {
        return payments.ledgerView(paymentId);
    }

    // ------------------------------------------------------------------ helpers

    private String requireKey(String key) {
        if (key == null || key.trim().isEmpty()) {
            throw new MissingIdempotencyKeyException();
        }
        if (key.length() > 255) {
            throw new InvalidRequestException("Idempotency-Key must be at most 255 characters");
        }
        return key;
    }

    private ResponseEntity<String> respond(OperationResult result, boolean withLocation) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.getStatus())
                .contentType(MediaType.APPLICATION_JSON);
        if (result.isReplayed()) {
            builder.header("Idempotency-Replayed", "true");
        }
        if (withLocation) {
            UUID id = result.getPaymentId() != null ? result.getPaymentId() : idFromBody(result.getBody());
            if (id != null) {
                builder.location(URI.create("/api/v1/payments/" + id));
            }
        }
        return builder.body(result.getBody());
    }

    private UUID idFromBody(String body) {
        try {
            String id = objectMapper.readTree(body).path("id").asText(null);
            return id == null ? null : UUID.fromString(id);
        } catch (Exception e) {
            return null;
        }
    }
}
