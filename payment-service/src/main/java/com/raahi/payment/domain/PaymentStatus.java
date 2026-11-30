package com.raahi.payment.domain;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * The payment lifecycle, with the legal transitions in one place.
 *
 * <p>Two invariants are structural rather than procedural here:</p>
 * <ul>
 *   <li>There is no transition into {@code CAPTURED} from anywhere except
 *       {@code AUTHORIZED}, and no self-loop on {@code CAPTURED} — a payment
 *       cannot be captured twice.</li>
 *   <li>{@code VOIDED}, {@code REFUNDED} and {@code FAILED} are terminal, so a
 *       voided authorization can never be captured and a fully refunded payment
 *       can never be refunded again.</li>
 * </ul>
 */
public enum PaymentStatus {

    /** Payment recorded, no authorization attempted yet. */
    CREATED,

    /** Funds reserved at the provider (or simulated as such). */
    AUTHORIZED,

    /** Funds captured; the capture journal exists. */
    CAPTURED,

    /** Some, but not all, of the captured amount has been refunded. */
    PARTIALLY_REFUNDED,

    /** The full captured amount has been refunded. */
    REFUNDED,

    /** The authorization was released before capture. */
    VOIDED,

    /** Authorization or capture declined by the provider. Terminal. */
    FAILED;

    /**
     * @return the statuses this one may move to; empty for a terminal state
     */
    public Set<PaymentStatus> allowedNext() {
        switch (this) {
            case CREATED:
                return Collections.unmodifiableSet(EnumSet.of(AUTHORIZED, FAILED));
            case AUTHORIZED:
                return Collections.unmodifiableSet(EnumSet.of(CAPTURED, VOIDED, FAILED));
            case CAPTURED:
                return Collections.unmodifiableSet(EnumSet.of(PARTIALLY_REFUNDED, REFUNDED));
            case PARTIALLY_REFUNDED:
                return Collections.unmodifiableSet(EnumSet.of(PARTIALLY_REFUNDED, REFUNDED));
            default:
                return Collections.emptySet();
        }
    }

    public boolean canTransitionTo(PaymentStatus target) {
        return target != null && allowedNext().contains(target);
    }

    public boolean isTerminal() {
        return allowedNext().isEmpty();
    }
}
