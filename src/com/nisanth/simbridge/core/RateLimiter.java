package com.nisanth.simbridge.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Pure-Java per-key brute-force rate limiter with configurable failure threshold and lockout duration.
 */
public final class RateLimiter {

    private static final class Entry {
        int failures;
        long lockedUntilMs;
        long lastFailureMs;
    }

    private final int maxAttempts;
    private final long lockoutMs;
    private final LongSupplier clock;
    private static final int MAX_KEYS = 256;
    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

    public RateLimiter(int maxAttempts, long lockoutMs) {
        this(maxAttempts, lockoutMs, System::currentTimeMillis);
    }

    public RateLimiter(int maxAttempts, long lockoutMs, LongSupplier clock) {
        this.maxAttempts = Math.max(1, maxAttempts);
        this.lockoutMs = Math.max(0L, lockoutMs);
        this.clock = (clock == null) ? System::currentTimeMillis : clock;
    }

    public synchronized boolean isLockedOut(String key) {
        long now = clock.getAsLong();
        Entry entry = getActiveEntry(normalizeKey(key), now);
        return entry != null && entry.lockedUntilMs > 0L && now < entry.lockedUntilMs;
    }

    public synchronized long retryAfterSeconds(String key) {
        long now = clock.getAsLong();
        Entry entry = getActiveEntry(normalizeKey(key), now);
        if (entry == null || entry.lockedUntilMs <= 0L || now >= entry.lockedUntilMs) {
            return 0L;
        }
        long remainingMs = entry.lockedUntilMs - now;
        return (remainingMs + 999L) / 1000L;
    }

    public synchronized int recordFailure(String key) {
        long now = clock.getAsLong();
        String normKey = normalizeKey(key);
        Entry entry = getActiveEntry(normKey, now);
        if (entry == null) {
            if (entries.size() >= MAX_KEYS) {
                entries.entrySet().removeIf(pair -> expired(pair.getValue(), now));
                if (entries.size() >= MAX_KEYS) {
                    var oldest = entries.keySet().iterator();
                    oldest.next();
                    oldest.remove();
                }
            }
            entry = new Entry();
            entries.put(normKey, entry);
        } else if (entry.lockedUntilMs > 0L && now < entry.lockedUntilMs) {
            return entry.failures;
        }

        entry.failures += 1;
        entry.lastFailureMs = now;
        if (entry.failures >= maxAttempts) {
            entry.lockedUntilMs = now + lockoutMs;
        }
        return entry.failures;
    }

    public synchronized void reset(String key) {
        entries.remove(normalizeKey(key));
    }

    private Entry getActiveEntry(String normKey, long now) {
        Entry entry = entries.get(normKey);
        if (entry != null && expired(entry, now)) {
            entries.remove(normKey);
            return null;
        }
        return entry;
    }

    private boolean expired(Entry entry, long now) {
        return entry.lockedUntilMs > 0L ? now >= entry.lockedUntilMs : now - entry.lastFailureMs >= lockoutMs;
    }

    private static String normalizeKey(String key) {
        return (key == null) ? "" : key;
    }
}
