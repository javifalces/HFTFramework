package com.lambda.investing.trading_engine_connector;

import org.junit.Assert;
import org.junit.Test;

public class RateLimiterTest {

    private long nanos;
    private long sleptMs;

    private final RateLimiter limiter = new RateLimiter(20, 10, () -> nanos, millis -> {
        sleptMs += millis;
        nanos += millis * 1_000_000;
    });

    @Test
    public void waitsOnlyWhenTheCounterIsFull() {
        limiter.acquire("a", 10, "1");
        limiter.acquire("a", 10, "2");
        Assert.assertEquals(0, sleptMs);

        Assert.assertTrue(limiter.acquire("a", 10, "3"));
        Assert.assertEquals(1_000, sleptMs);
    }

    @Test
    public void rejectionModeRejectsWithoutWaiting() {
        RateLimiter rejecting = new RateLimiter(10, 10, () -> nanos, millis -> {
            throw new AssertionError("must not wait");
        }, RateLimiter.Mode.REJECTION);
        Assert.assertNull(rejecting.acquireOrder("a", 10, "1"));

        String reason = rejecting.acquireOrder("a", 10, "2");
        Assert.assertTrue(reason.contains("RateLimiter") && reason.contains("rate limit"));

        nanos += 1_000_000_000L;
        Assert.assertNull(rejecting.acquireOrder("a", 10, "3"));
    }

    @Test
    public void blockingIsTheDefaultMode() {
        limiter.acquire("a", 20, "1");
        Assert.assertNull(limiter.acquireOrder("a", 10, "2"));
        Assert.assertEquals(1_000, sleptMs);
    }

    @Test
    public void countersAreIndependentPerKey() {
        limiter.acquire("a", 20, "1");
        limiter.acquire("b", 20, "2");
        Assert.assertEquals(0, sleptMs);
    }

    @Test
    public void interruptedWaitDoesNotAllowSending() {
        RateLimiter interrupted = new RateLimiter(10, 1, () -> 0L, millis -> {
            throw new InterruptedException();
        });
        interrupted.acquire("a", 10, "1");

        Assert.assertFalse(interrupted.acquire("a", 10, "2"));
        Assert.assertTrue(Thread.interrupted());
    }
}