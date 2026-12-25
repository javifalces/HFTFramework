package com.lambda.investing.market_data_connector.xchange;

import com.lambda.investing.market_data_connector.MarketDataConfiguration;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class KrakenFuturesMarketDataConfiguration implements MarketDataConfiguration {

    private String apiKey;
    private String secretKey;

    public KrakenFuturesMarketDataConfiguration(String apiKey, String secretKey) {
        this.apiKey = apiKey;
        this.secretKey = secretKey;
    }
}
