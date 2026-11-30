package com.raahi.payment.gateway;

/**
 * Outcome of one provider call.
 *
 * <p>Immutable and provider-agnostic: the domain never sees a provider SDK type,
 * so a real adapter can be dropped in behind {@link PaymentGateway} later.</p>
 */
public final class GatewayResult {

    private final GatewayOutcome outcome;
    private final String providerReference;
    private final String providerTransactionId;
    private final String failureCode;

    private GatewayResult(GatewayOutcome outcome,
                          String providerReference,
                          String providerTransactionId,
                          String failureCode) {
        this.outcome = outcome;
        this.providerReference = providerReference;
        this.providerTransactionId = providerTransactionId;
        this.failureCode = failureCode;
    }

    public static GatewayResult approved(String ref, String transactionId) {
        return new GatewayResult(GatewayOutcome.APPROVED, ref, transactionId, null);
    }

    public static GatewayResult declined(String ref, String failureCode) {
        return new GatewayResult(GatewayOutcome.DECLINED, ref, null, failureCode);
    }

    public static GatewayResult failed(String ref, String failureCode) {
        return new GatewayResult(GatewayOutcome.FAILED, ref, null, failureCode);
    }

    public static GatewayResult unknown(String ref) {
        return new GatewayResult(GatewayOutcome.UNKNOWN, ref, null, "TIMEOUT");
    }

    public GatewayOutcome getOutcome() {
        return outcome;
    }

    public String getProviderReference() {
        return providerReference;
    }

    public String getProviderTransactionId() {
        return providerTransactionId;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public boolean isApproved() {
        return outcome == GatewayOutcome.APPROVED;
    }
}
