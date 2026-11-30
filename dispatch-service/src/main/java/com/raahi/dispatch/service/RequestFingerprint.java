package com.raahi.dispatch.service;

import com.raahi.dispatch.domain.GeoPoint;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/**
 * Canonical fingerprint of an assignment request.
 *
 * <p>Same as the Trip Service's: a trip id identifies a ride, but a retry must
 * also describe the same ride. Coordinates are normalised so {@code 24.860700}
 * and {@code 24.8607} hash identically; the radius is included because a wider
 * search is a different question.</p>
 */
public final class RequestFingerprint {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private RequestFingerprint() {
    }

    public static String of(UUID tripId, GeoPoint pickup, BigDecimal radiusKm) {
        String canonical = tripId + "|"
                + normalize(pickup.getLatitude()) + '|' + normalize(pickup.getLongitude()) + '|'
                + normalize(radiusKm);
        return sha256Hex(canonical);
    }

    private static String normalize(BigDecimal value) {
        if (value.signum() == 0) {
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
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
