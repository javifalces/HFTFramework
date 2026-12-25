package com.lambda.investing.trading_engine_connector.kraken;

import com.alibaba.fastjson2.JSON;
import com.lambda.investing.model.candle.Candle;
import com.lambda.investing.model.candle.CandleType;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class KrakenFuturesCandleRestClientTest {

    @Test
    public void mapsOpenAndCloseTimestamps() {
        Candle candle = KrakenFuturesCandleRestClient.toCandles(JSON.parseObject(
                "{\"candles\":[{\"time\":60000,\"open\":\"1\",\"high\":\"3\",\"low\":\"0.5\",\"close\":\"2\","
                        + "\"volume\":\"10\"}]}"), CandleType.time_1_min, "pf_xbtusd_kraken", 60).get(0);
        assertEquals(60000L, candle.getTimestamp());
        assertEquals(120000L, candle.getCloseTimestamp());
        assertEquals(2.0, candle.getClose(), 0);
    }

    @Test
    public void picksClosestResolution() {
        assertEquals(0, KrakenFuturesCandleRestClient.resolutionIndex(1));
        assertEquals(4, KrakenFuturesCandleRestClient.resolutionIndex(3600));
    }
}
