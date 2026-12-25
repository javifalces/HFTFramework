package com.lambda.investing.trading_engine_connector.kraken;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.lambda.investing.model.candle.Candle;
import com.lambda.investing.model.candle.CandleType;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Public Kraken Futures charts API (no authentication).
 *
 * @see <a href="https://docs.kraken.com/api/docs/futures-api/charts/candles">Kraken Futures candles</a>
 */
public class KrakenFuturesCandleRestClient {

    private static final String ENDPOINT = "https://futures.kraken.com/api/charts/v1/trade/";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_PAGES = 200;//2000 candles per page

    private static final int[] RESOLUTION_SECONDS = {60, 300, 900, 1800, 3600, 14400, 43200, 86400, 604800};
    private static final String[] RESOLUTIONS = {"1m", "5m", "15m", "30m", "1h", "4h", "12h", "1d", "1w"};

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    /**
     * @param symbol eg. PF_XBTUSD
     * @return candles whose open time ({@link Candle#getTimestamp()}) is within [startMillis, endMillis]
     */
    public List<Candle> getCandles(String symbol, String instrumentPk, CandleType candleType, int secondsCandles,
                                   long startMillis, long endMillis) throws IOException, InterruptedException {
        int index = resolutionIndex(secondsCandles);
        long periodSeconds = RESOLUTION_SECONDS[index];
        long from = startMillis / 1000L;
        long to = endMillis / 1000L;
        List<Candle> candles = new ArrayList<>();
        for (int page = 0; page < MAX_PAGES && from <= to; page++) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(ENDPOINT + symbol + "/" + RESOLUTIONS[index] + "?from=" + from + "&to=" + to))
                    .timeout(TIMEOUT).GET().build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IOException("Kraken Futures candles request failed with HTTP " + response.statusCode() + ": "
                        + response.body());
            }
            JSONObject body = JSON.parseObject(response.body());
            List<Candle> pageCandles = toCandles(body, candleType, instrumentPk, periodSeconds);
            if (pageCandles.isEmpty()) {
                break;
            }
            for (Candle candle : pageCandles) {
                if (candle.getTimestamp() >= startMillis && candle.getTimestamp() <= endMillis) {
                    candles.add(candle);
                }
            }
            if (!body.getBooleanValue("more_candles")) {
                break;
            }
            long lastOpen = pageCandles.get(pageCandles.size() - 1).getOpenTimestamp() / 1000L;
            if (lastOpen < from) {
                break;
            }
            from = lastOpen + 1;
        }
        return candles;
    }

    static int resolutionIndex(int secondsCandles) {
        int closest = 0;
        for (int i = 1; i < RESOLUTION_SECONDS.length; i++) {
            if (Math.abs(secondsCandles - RESOLUTION_SECONDS[i]) < Math.abs(
                    secondsCandles - RESOLUTION_SECONDS[closest])) {
                closest = i;
            }
        }
        return closest;
    }

    //Kraken's "time" is the bar open time, same timestamps as KrakenCandleConverter
    static List<Candle> toCandles(JSONObject body, CandleType candleType, String instrumentPk, long periodSeconds) {
        List<Candle> candles = new ArrayList<>();
        JSONArray rows = body.getJSONArray("candles");
        for (int i = 0; rows != null && i < rows.size(); i++) {
            JSONObject row = rows.getJSONObject(i);
            long open = row.getLongValue("time");
            double volume = row.getDoubleValue("volume");
            candles.add(new Candle(candleType, instrumentPk, row.getDoubleValue("open"), row.getDoubleValue("high"),
                    row.getDoubleValue("low"), row.getDoubleValue("close"), volume, volume, volume, volume, open, open,
                    open + periodSeconds * 1000L));
        }
        return candles;
    }
}
