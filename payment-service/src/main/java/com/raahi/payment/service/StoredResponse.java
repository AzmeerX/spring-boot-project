package com.raahi.payment.service;

/** A response that was already produced for an idempotency key. */
public final class StoredResponse {

    private final int status;
    private final String body;

    public StoredResponse(int status, String body) {
        this.status = status;
        this.body = body;
    }

    public int getStatus() {
        return status;
    }

    public String getBody() {
        return body;
    }
}
