package com.raahi.dispatch.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

import javax.annotation.PostConstruct;

/**
 * Credentials for service-to-service calls.
 *
 * <p>Deliberately a shared secret, not an identity platform: these are three
 * processes in one deployment, and the property that matters is that an
 * unauthenticated caller cannot move a driver or complete a ride. A real system
 * would issue per-service credentials; the signing scheme here is already
 * per-request and replay-protected, so that upgrade is a key change, not a
 * redesign.</p>
 */
// Registered once, by @EnableConfigurationProperties on the application class:
// annotated @Component as well would define the bean twice.
@ConfigurationProperties(prefix = "raahi.internal-auth")
public class InternalAuthProperties {

    /** When false the filter is disabled entirely (only for local experiments). */
    private boolean enabled = true;

    /** Shared signing secret. Never logged, never defaulted in production. */
    private String secret = "";

    /** How far a signed request's timestamp may drift from our clock. */
    private long maxSkewSeconds = 300;

    /** How long a nonce is remembered so the same request cannot be replayed. */
    private long nonceTtlSeconds = 600;

    private int minSecretLength = 32;

    /**
     * A service that is meant to authenticate must not start able to accept
     * anybody. Failing here is the difference between "misconfigured" and
     * "wide open".
     */
    @PostConstruct
    void validate() {
        if (!enabled) {
            return;
        }
        if (secret == null || secret.length() < minSecretLength) {
            throw new IllegalStateException(
                    "raahi.internal-auth.secret must be at least " + minSecretLength
                            + " characters when internal authentication is enabled"
                            + " (set RAAHI_INTERNAL_AUTH_SECRET)");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getSecret() {
        return secret;
    }

    public void setSecret(String secret) {
        this.secret = secret;
    }

    public long getMaxSkewSeconds() {
        return maxSkewSeconds;
    }

    public void setMaxSkewSeconds(long maxSkewSeconds) {
        this.maxSkewSeconds = maxSkewSeconds;
    }

    public long getNonceTtlSeconds() {
        return nonceTtlSeconds;
    }

    public void setNonceTtlSeconds(long nonceTtlSeconds) {
        this.nonceTtlSeconds = nonceTtlSeconds;
    }

    public int getMinSecretLength() {
        return minSecretLength;
    }

    public void setMinSecretLength(int minSecretLength) {
        this.minSecretLength = minSecretLength;
    }
}
