package com.nisanth.simbridge.core;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Pure-Java per-key brute-force rate limiter with configurable failure threshold and lockout duration.
 */
public final class RateLimiter {

    private static final class Entry {
        int failures;
        long lockedUntilMs;
    }

    private final int maxAttempts;
    private final long lockoutMs;
    private final LongSupplier clock;
    private final Map<String, Entry> entries = new HashMap<String, Entry>();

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
            entry = new Entry();
            entries.put(normKey, entry);
        } else if (entry.lockedUntilMs > 0L && now < entry.lockedUntilMs) {
            return entry.failures;
        }

        entry.failures += 1;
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
        if (entry != null && entry.lockedUntilMs > 0L && now >= entry.lockedUntilMs) {
            entries.remove(normKey);
            return null;
        }
        return entry;
    }

    private static String normalizeKey(String key) {
        return (key == null) ? "" : key;
    }
}
