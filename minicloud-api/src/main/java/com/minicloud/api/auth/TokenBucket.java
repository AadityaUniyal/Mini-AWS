package com.minicloud.api.auth;

import java.util.function.LongSupplier;

/**
 * A token bucket: holds up to {@code capacity} tokens, refills continuously at
 * {@code capacity} tokens per minute, and each request takes one. Short bursts up to the
 * capacity pass; a steady stream is held to the per-minute rate. Unlike a fixed one-minute
 * counter there is no window edge where twice the limit gets through.
 *
 * <p>Thread-safe; the critical section is a few arithmetic operations.
 */
public final class TokenBucket {

    private static final long NANOS_PER_MINUTE = 60_000_000_000L;

    private final long capacity;
    private final LongSupplier nanoClock;
    private double tokens;
    private long lastRefillNanos;

    public TokenBucket(long capacityPerMinute, LongSupplier nanoClock) {
        if (capacityPerMinute <= 0) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.capacity = capacityPerMinute;
        this.nanoClock = nanoClock;
        this.tokens = capacityPerMinute;
        this.lastRefillNanos = nanoClock.getAsLong();
    }

    /** Takes one token if there is one. */
    public synchronized boolean tryConsume() {
        refill();
        if (tokens >= 1) {
            tokens -= 1;
            return true;
        }
        return false;
    }

    /** Whole tokens left, for the X-RateLimit-Remaining header. */
    public synchronized long remaining() {
        refill();
        return (long) tokens;
    }

    /** Seconds until the next token, for the Retry-After header (at least 1). */
    public synchronized long secondsUntilNextToken() {
        refill();
        if (tokens >= 1) {
            return 0;
        }
        double nanosPerToken = (double) NANOS_PER_MINUTE / capacity;
        return Math.max(1, (long) Math.ceil((1 - tokens) * nanosPerToken / 1_000_000_000d));
    }

    private void refill() {
        long now = nanoClock.getAsLong();
        long elapsed = now - lastRefillNanos;
        if (elapsed > 0) {
            tokens = Math.min(capacity, tokens + (double) elapsed * capacity / NANOS_PER_MINUTE);
            lastRefillNanos = now;
        }
    }
}
