package com.raahi.dispatch.auth;

import java.time.Clock;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Remembers nonces for a bounded window so a captured signed request cannot be
 * replayed.
 *
 * <p>The window is in-memory and therefore per instance. That is a deliberate,
 * documented trade-off: with two dispatch instances behind a load balancer a
 * replay aimed at the other instance would pass, which is why the timestamp skew
 * check is kept tight as the second line of defence. Moving this to a shared
 * store is the upgrade path when the service is replicated.</p>
 *
 * <p>The map is bounded so a flood of nonces cannot grow it without limit; the
 * oldest entries are dropped first, and every entry also expires by time.</p>
 */
public class ReplayCache {

    private final int maxEntries;
    private final Clock clock;
    private final Map<String, Instant> seen = new LinkedHashMap<String, Instant>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Instant> eldest) {
            return size() > maxEntries;
        }
    };

    public ReplayCache(int maxEntries, Clock clock) {
        this.maxEntries = maxEntries;
        this.clock = clock;
    }

    /**
     * @return true when this nonce was not seen before (and is now recorded)
     */
    public synchronized boolean claim(String nonce, long ttlSeconds) {
        Instant now = Instant.now(clock);
        evictExpired(now);
        Instant existing = seen.get(nonce);
        if (existing != null && existing.isAfter(now)) {
            return false;
        }
        seen.put(nonce, now.plusSeconds(ttlSeconds));
        return true;
    }

    private void evictExpired(Instant now) {
        Iterator<Map.Entry<String, Instant>> it = seen.entrySet().iterator();
        while (it.hasNext()) {
            if (!it.next().getValue().isAfter(now)) {
                it.remove();
            }
        }
    }

    synchronized int size() {
        return seen.size();
    }
}
