package com.raahi.payment.domain;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.EnumType;
import javax.persistence.Enumerated;
import javax.persistence.Id;
import javax.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * One row per idempotent request: the key, the payload fingerprint and the exact
 * response that was produced.
 *
 * <p>Storing the response (status + body) rather than only a reference is what
 * makes a replay byte-identical without recomputing anything — and therefore
 * without repeating a financial operation.</p>
 */
@Entity
@Table(name = "payment_operations")
public class PaymentOperation {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "idempotency_key", nullable = false, unique = true, length = 255)
    private String operationKey;

    @Enumerated(EnumType.STRING)
    @Column(name = "operation", nullable = false, length = 32)
    private OperationType operation;

    @Column(name = "payment_id")
    private UUID paymentId;

    @Column(name = "request_fingerprint", nullable = false, length = 64)
    private String requestFingerprint;

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false, length = 16)
    private OperationState state;

    @Column(name = "response_status")
    private Integer responseStatus;

    @Column(name = "response_body")
    private String responseBody;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    /** JPA only. */
    protected PaymentOperation() {
    }

    public String getOperationKey() {
        return operationKey;
    }

    public OperationType getOperation() {
        return operation;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public OperationState getState() {
        return state;
    }

    public Integer getResponseStatus() {
        return responseStatus;
    }

    public String getResponseBody() {
        return responseBody;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }
}
