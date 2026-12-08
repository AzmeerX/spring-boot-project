package com.raahi.dispatch.messaging;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * HMAC-SHA256 over the canonical event bytes.
 *
 * <p>The secret comes from {@code RAAHI_EVENT_HMAC_SECRET} and must be at least
 * 32 characters; a short secret is rejected at startup rather than quietly
 * weakening every message. Comparison uses
 * {@link MessageDigest#isEqual(byte[], byte[])} so a wrong signature cannot be
 * discovered byte by byte.</p>
 */
public final class HmacSigner {

    private static final int MIN_SECRET_LENGTH = 32;
    private static final String ALGORITHM = "HmacSHA256";

    private final byte[] secret;

    public HmacSigner(String secret) {
        if (secret == null || secret.length() < MIN_SECRET_LENGTH) {
            throw new IllegalArgumentException(
                    "RAAHI_EVENT_HMAC_SECRET must be at least " + MIN_SECRET_LENGTH + " characters");
        }
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    public String sign(String canonicalBytes) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret, ALGORITHM));
            return hex(mac.doFinal(canonicalBytes.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | java.security.InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 is always available", e);
        }
    }

    public boolean verify(String canonicalBytes, String expectedHex) {
        if (expectedHex == null) {
            return false;
        }
        byte[] expected = expectedHex.toLowerCase().getBytes(StandardCharsets.UTF_8);
        byte[] actual = sign(canonicalBytes).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expected, actual);
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            text.append(Character.forDigit((b >> 4) & 0xf, 16));
            text.append(Character.forDigit(b & 0xf, 16));
        }
        return text.toString();
    }
}
