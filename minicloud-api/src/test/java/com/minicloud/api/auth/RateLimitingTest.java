package com.minicloud.api.auth;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimitingTest {

    private final AtomicLong clock = new AtomicLong();

    @Test
    void aBurstUpToCapacityPassesThenRequestsAreRefused() {
        TokenBucket bucket = new TokenBucket(60, clock::get);
        for (int i = 0; i < 60; i++) {
            assertTrue(bucket.tryConsume(), "request " + i);
        }
        assertFalse(bucket.tryConsume());
        assertEquals(1, bucket.secondsUntilNextToken(), "60 per minute refills one token per second");
    }

    @Test
    void tokensRefillContinuouslyButNeverBeyondCapacity() {
        TokenBucket bucket = new TokenBucket(60, clock::get);
        for (int i = 0; i < 60; i++) {
            bucket.tryConsume();
        }
        clock.addAndGet(5_000_000_000L); // 5 seconds -> 5 tokens
        assertEquals(5, bucket.remaining());

        clock.addAndGet(3_600_000_000_000L); // an hour later
        assertEquals(60, bucket.remaining(), "capped at capacity");
    }

    @Test
    void noWindowEdgeLetsTwiceTheLimitThrough() {
        TokenBucket bucket = new TokenBucket(10, clock::get);
        int allowed = 0;
        // 40 requests spread over 30 seconds: at most 10 initial + 5 refilled.
        for (int i = 0; i < 40; i++) {
            if (bucket.tryConsume()) {
                allowed++;
            }
            clock.addAndGet(750_000_000L);
        }
        assertTrue(allowed <= 15, "allowed " + allowed);
    }

    @Test
    void forwardedForIsIgnoredFromUntrustedPeers() {
        RateLimitFilter filter = new RateLimitFilter(120, 15, "");
        assertEquals("203.0.113.9", filter.clientIp("203.0.113.9", "1.2.3.4"),
                "a client cannot pick its own address by sending the header");
    }

    @Test
    void forwardedForIsUsedBehindATrustedProxy() {
        RateLimitFilter filter = new RateLimitFilter(120, 15, "10.0.0.2, 10.0.0.3");
        // client 198.51.100.7 -> proxy 10.0.0.3 -> proxy 10.0.0.2 -> MiniCloud; a spoofed first entry is skipped
        assertEquals("198.51.100.7", filter.clientIp("10.0.0.2", "6.6.6.6, 198.51.100.7, 10.0.0.3"));
        assertEquals("10.0.0.2", filter.clientIp("10.0.0.2", "10.0.0.3"), "only proxies in the chain");
    }
}
