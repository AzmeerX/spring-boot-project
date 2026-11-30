package com.raahi.payment.service;

import java.util.UUID;

/**
 * What a controller needs to answer a request: an HTTP status, the exact body
 * (stored and replayed verbatim for idempotent operations), the affected
 * payment, and whether this response is a replay.
 */
public final class OperationResult {

    private final int status;
    private final String body;
    private final UUID paymentId;
    private final boolean replayed;

    public OperationResult(int status, String body, UUID paymentId, boolean replayed) {
        this.status = status;
        this.body = body;
        this.paymentId = paymentId;
        this.replayed = replayed;
    }

    public static OperationResult fresh(int status, String body, UUID paymentId) {
        return new OperationResult(status, body, paymentId, false);
    }

    public static OperationResult replay(StoredResponse stored) {
        return new OperationResult(stored.getStatus(), stored.getBody(), null, true);
    }

    public int getStatus() {
        return status;
    }

    public String getBody() {
        return body;
    }

    public UUID getPaymentId() {
        return paymentId;
    }

    public boolean isReplayed() {
        return replayed;
    }
}
