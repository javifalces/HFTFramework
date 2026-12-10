package com.lambda.investing.market_data_connector;

import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.Trade;
import com.lambda.investing.model.trading.RequestForQuote;
import com.lambda.investing.model.trading.RequestForQuoteReport;

public interface MarketDataConnectorPublisher {

	void start();
	void stop();

	void notifyDepth(String topic,Depth depth);
	void notifyTrade(String topic,Trade trade);
	void notifyRequestForQuote(String topic, RequestForQuote requestForQuote);
	void notifyRequestForQuoteReport(String topic, RequestForQuoteReport requestForQuoteReport);

}
