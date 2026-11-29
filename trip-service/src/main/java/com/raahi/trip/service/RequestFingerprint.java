package com.raahi.trip.service;

import com.raahi.trip.domain.GeoPoint;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/**
 * Canonical fingerprint of a create-trip request.
 *
 * <p>An idempotency key identifies a request <em>and its payload</em>. Reusing a
 * key with different coordinates is a client bug, and replaying the old trip
 * would silently answer a question the client never asked — so the fingerprint
 * is compared and a mismatch is rejected.</p>
 *
 * <p>Coordinates are normalised ({@code 25.080000} and {@code 25.08} must hash
 * identically) because a JSON body can legitimately express the same number with
 * different scale. The digest is SHA-256 hex, 64 characters, matching the
 * column.</p>
 */
public final class RequestFingerprint {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private RequestFingerprint() {
    }

    public static String of(UUID riderId, GeoPoint pickup, GeoPoint dropoff) {
        String canonical = riderId + "|"
                + normalize(pickup.getLatitude()) + '|' + normalize(pickup.getLongitude()) + '|'
                + normalize(dropoff.getLatitude()) + '|' + normalize(dropoff.getLongitude());
        return sha256Hex(canonical);
    }

    private static String normalize(BigDecimal value) {
        if (value.signum() == 0) {
            // stripTrailingZeros() on zero keeps a negative scale (0E-6), which
            // would make "0.000000" and "0" hash differently.
            return "0";
        }
        return value.stripTrailingZeros().toPlainString();
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int b = digest[i] & 0xff;
                out[i * 2] = HEX[b >>> 4];
                out[i * 2 + 1] = HEX[b & 0x0f];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandatory in every JRE; this cannot happen.
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
