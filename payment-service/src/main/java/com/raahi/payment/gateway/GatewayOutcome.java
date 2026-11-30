package com.raahi.payment.gateway;

/** The only four things a provider can tell us about an operation. */
public enum GatewayOutcome {

    /** The operation succeeded. */
    APPROVED,

    /** The provider refused (insufficient funds, blocked card, ...). */
    DECLINED,

    /** The provider accepted the request and then failed to complete it. */
    FAILED,

    /**
     * No definite answer (timeout, connection dropped). The caller must not
     * change local financial state; retrying with the same reference is safe
     * because the provider is the idempotency boundary for its own operation.
     */
    UNKNOWN
}
