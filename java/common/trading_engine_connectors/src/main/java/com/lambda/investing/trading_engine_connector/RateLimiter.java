package com.lambda.investing.trading_engine_connector;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Client side version of an exchange's rate counter, usable by any trading engine: every request adds its cost, the
 * counter of its key decays at a constant rate and an order that would push it over the maximum is handled according to
 * the {@link Mode}.
 * <p>
 * shortcut: it only knows the requests of this process, others using the same account still count at the exchange.
 */
public class RateLimiter {

    public enum Mode {
        /**
         * The order waits and is sent when there is room
         */
        BLOCKING,
        /**
         * The order is rejected without being sent, with a reason recognised as a rate limit rejection
         */
        REJECTION
    }

    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private static final Logger logger = LogManager.getLogger(RateLimiter.class);

    private final double maxCounter;
    private final double decayPerSecond;
    private final LongSupplier nanoClock;
    private final Sleeper sleeper;
    private final Mode mode;
    private final Map<String, Counter> counters = new HashMap<>();

    private static class Counter {
        private double value;
        private long updatedNanos;
    }

    public RateLimiter(double maxCounter, double decayPerSecond, Mode mode) {
        this(maxCounter, decayPerSecond, System::nanoTime, Thread::sleep, mode);
    }

    RateLimiter(double maxCounter, double decayPerSecond, LongSupplier nanoClock, Sleeper sleeper) {
        this(maxCounter, decayPerSecond, nanoClock, sleeper, Mode.BLOCKING);
    }

    RateLimiter(double maxCounter, double decayPerSecond, LongSupplier nanoClock, Sleeper sleeper, Mode mode) {
        this.mode = mode;
        this.maxCounter = maxCounter;
        this.decayPerSecond = decayPerSecond;
        this.nanoClock = nanoClock;
        this.sleeper = sleeper;
    }

    /**
     * Applies the {@link Mode} to an order request.
     *
     * @return null if the order can be sent, otherwise the reason to reject it
     */
    public String acquireOrder(String key, double cost, Object order) {
        if (mode == Mode.BLOCKING) {
            return acquire(key, cost, order) ? null : "interrupted waiting for the rate limit";
        }
        long waitMs = tryAcquire(key, cost);
        if (waitMs == 0) {
            return null;
        }
        logger.warn("RateLimiter rejected (not sent to the exchange) for {}, free space in {} ms: {}", key, waitMs,
                order);
        return "RateLimiter rejection: rate limit reached for " + key;
    }

    /**
     * Blocks until the cost fits in the counter of this key, whatever the mode.
     *
     * @return false if interrupted while waiting: the request must not be sent
     */
    public boolean acquire(String key, double cost, Object request) {
        boolean waited = false;
        long waitMs;
        while ((waitMs = tryAcquire(key, cost)) > 0) {
            if (!waited) {
                waited = true;
                logger.warn("rate limit reached for {}: waiting {} ms to send {}", key, waitMs, request);
            }
            try {
                sleeper.sleep(waitMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        if (waited) {
            logger.info("rate limit has free space for {}: sending {}", key, request);
        }
        return true;
    }

    /**
     * @return 0 if the cost was added to the counter, otherwise how long until it fits
     */
    private synchronized long tryAcquire(String key, double cost) {
        long now = nanoClock.getAsLong();
        Counter counter = counters.computeIfAbsent(key, k -> new Counter());
        counter.value = Math.max(0, counter.value - (now - counter.updatedNanos) / 1e9 * decayPerSecond);
        counter.updatedNanos = now;
        double excess = counter.value + cost - maxCounter;
        if (excess <= 1e-9) {
            counter.value += cost;
            return 0;
        }
        return Math.max(1, (long) Math.ceil(excess / decayPerSecond * 1000));
    }
}