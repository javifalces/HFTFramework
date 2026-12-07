package com.lambda.investing.market_data_connector;

import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.Trade;
import com.lambda.investing.model.messaging.Command;
import com.lambda.investing.model.trading.ExecutionReport;
import com.lambda.investing.model.trading.RequestForQuote;
import com.lambda.investing.model.trading.RequestForQuoteReport;

public interface MarketDataListener {

    boolean onDepthUpdate(Depth depth);

    boolean onTradeUpdate(Trade trade);

    boolean onCommandUpdate(Command command);

    boolean onInfoUpdate(String header, Object message);

    default boolean onRequestForQuote(RequestForQuote requestForQuote) {
        return true;
    }

    default boolean onRequestForQuoteReport(RequestForQuoteReport requestForQuoteReport) {
        return true;
    }

}
