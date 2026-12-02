package com.raahi.dispatch.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Signs and verifies a service-to-service HTTP request.
 *
 * <p>The signed string is</p>
 * <pre>
 * METHOD \n path?query \n timestamp \n nonce \n sha256hex(body)
 * </pre>
 * <p>so every part of the request that can change its meaning — the verb, the
 * target, when it was made, a one-time value, and the exact body bytes — is
 * covered. A signature stolen from one endpoint cannot be replayed against
 * another, and a body swapped in flight invalidates it.</p>
 *
 * <p>Comparison is {@link MessageDigest#isEqual(byte[], byte[])}, so a wrong
 * signature cannot be discovered byte by byte by timing.</p>
 */
public final class InternalRequestSigner {

    public static final String HEADER_TIMESTAMP = "X-Raahi-Timestamp";
    public static final String HEADER_NONCE = "X-Raahi-Nonce";
    public static final String HEADER_SIGNATURE = "X-Raahi-Signature";

    private static final String ALGORITHM = "HmacSHA256";
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final byte[] secret;

    public InternalRequestSigner(String secret) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    /** @param pathAndQuery request URI plus {@code ?query} when present */
    public String sign(String method, String pathAndQuery, long timestampSeconds,
                       String nonce, byte[] body) {
        return hex(hmac(canonical(method, pathAndQuery, timestampSeconds, nonce, body)));
    }

    /** Constant-time check of a caller-supplied signature. */
    public boolean verify(String method, String pathAndQuery, long timestampSeconds,
                          String nonce, byte[] body, String providedSignature) {
        if (providedSignature == null || providedSignature.isEmpty()) {
            return false;
        }
        byte[] expected = hmac(canonical(method, pathAndQuery, timestampSeconds, nonce, body));
        byte[] provided;
        try {
            provided = fromHex(providedSignature);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(expected, provided);
    }

    public static String canonical(String method, String pathAndQuery, long timestampSeconds,
                                   String nonce, byte[] body) {
        return method + '\n' + pathAndQuery + '\n' + timestampSeconds + '\n' + nonce
                + '\n' + sha256Hex(body);
    }

    public static String sha256Hex(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return hex(digest.digest(body == null ? new byte[0] : body));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }

    private byte[] hmac(String canonical) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret, ALGORITHM));
            return mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to compute request signature", e);
        }
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX[v >>> 4];
            out[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(out);
    }

    private static byte[] fromHex(String value) {
        if (value.length() % 2 != 0) {
            throw new IllegalArgumentException("odd-length hex");
        }
        byte[] out = new byte[value.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int high = Character.digit(value.charAt(i * 2), 16);
            int low = Character.digit(value.charAt(i * 2 + 1), 16);
            if (high < 0 || low < 0) {
                throw new IllegalArgumentException("not hex");
            }
            out[i] = (byte) ((high << 4) | low);
        }
        return out;
    }
}
