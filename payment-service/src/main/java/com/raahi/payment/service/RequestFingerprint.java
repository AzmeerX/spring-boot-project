package com.raahi.payment.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/**
 * Canonical, stable fingerprint of a request payload.
 *
 * <p>Used for two things: detecting "same idempotency key, different body" (409
 * rather than a bogus replay) and deriving deterministic provider references,
 * so a retry reaches the provider as the same operation.</p>
 */
public final class RequestFingerprint {

    private RequestFingerprint() {
    }

    public static String of(String... parts) {
        StringBuilder canonical = new StringBuilder();
        for (String part : parts) {
            canonical.append(part == null ? "\u0000" : part).append('\u001f');
        }
        return sha256(canonical.toString());
    }

    /**
     * Provider reference for a refund: derived from the idempotency key, so the
     * same client key always maps to the same provider refund even if the
     * process died between the reservation and the call.
     */
    public static String refundReference(String idempotencyKey) {
        return "refund-" + sha256(idempotencyKey).substring(0, 40);
    }

    public static String operationReference(UUID paymentId, String operation) {
        return "pay-" + paymentId + "-" + operation.toLowerCase();
    }

    static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16));
                hex.append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available on a JRE", e);
        }
    }
}
