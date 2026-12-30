package com.lambda.investing.trading_engine_connector.xchange;

import com.lambda.investing.trading_engine_connector.RateLimiter;
import org.junit.Assert;
import org.junit.Test;

public class KrakenRateLimitTest {

    @Test
    public void blockingIsTheDefaultMode() {
        Assert.assertEquals(RateLimiter.Mode.BLOCKING,
                new KrakenTradingEngineConfiguration("k", "s").getRateLimitMode());
        Assert.assertEquals(RateLimiter.Mode.BLOCKING,
                new KrakenFuturesTradingEngineConfiguration("k", "s").getRateLimitMode());
    }

    @Test
    public void spotCancelIsCheaperForOlderOrders() {
        Assert.assertEquals(8, KrakenXChangeTradingEngine.cancelCost(0), 0);
        Assert.assertEquals(4, KrakenXChangeTradingEngine.cancelCost(20_000), 0);
        Assert.assertEquals(0, KrakenXChangeTradingEngine.cancelCost(300_000), 0);
    }
}
