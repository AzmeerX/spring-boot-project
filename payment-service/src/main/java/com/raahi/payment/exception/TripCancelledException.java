package com.raahi.payment.exception;

import java.util.UUID;

/**
 * The trip was cancelled, so no payment may be created or authorized for it.
 *
 * <p>409 rather than 400: the request is well formed, it conflicts with the
 * trip's recorded state. The guard row is the authority, not a client header.</p>
 */
public class TripCancelledException extends PaymentException {

    public TripCancelledException(UUID tripId, String outcome) {
        super("TRIP_CANCELLED", 409,
                "Trip " + tripId + " was cancelled (" + outcome + "); no payment or authorization"
                        + " may proceed");
    }
}
