package com.lambda.investing.market_data_connector.fix;

import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.Trade;

public interface FixMarketDataListener {
    void onDepthUpdate(String topic, Depth depth);

    void onTradeUpdate(String topic, Trade trade);
}
