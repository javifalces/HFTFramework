package com.lambda.investing.trading_engine_connector.xchange;

import com.lambda.investing.trading_engine_connector.TradingEngineConfiguration;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class KrakenFuturesTradingEngineConfiguration implements TradingEngineConfiguration {

    private String apiKey;
    private String secretKey;

    public KrakenFuturesTradingEngineConfiguration(String apiKey, String secretKey) {
        this.apiKey = apiKey;
        this.secretKey = secretKey;
    }
}
