package com.lambda.investing.algorithmic_trading;

import com.lambda.investing.algorithmic_trading.pnl_calculation.PnlSnapshot;
import com.lambda.investing.algorithmic_trading.pnl_calculation.PortfolioSnapshot;
import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.Trade;
import com.lambda.investing.model.trading.ExecutionReport;
import com.lambda.investing.model.trading.OrderRequest;
import com.lambda.investing.model.trading.RequestForQuote;
import com.lambda.investing.model.trading.RequestForQuoteReport;
import com.lambda.investing.model.trading.RequestForQuoteResponse;

import java.util.Map;

public interface AlgorithmObserver {

	void onUpdateDepth(String algorithmInfo, Depth depth);

	void onUpdatePortfolioSnapshot(String algorithmInfo, PortfolioSnapshot portfolioSnapshot);

	void onUpdateTrade(String algorithmInfo, Trade trade);

	void onUpdateParams(String algorithmInfo, Map<String, Object> newParams);

	void onUpdateMessage(String algorithmInfo, String name, String body);

	default void onUpdateRequestForQuote(String algorithmInfo, RequestForQuote requestForQuote) {
	}

	default void onUpdateRequestForQuoteResponse(String algorithmInfo, RequestForQuoteResponse response) {
	}

	default void onUpdateRequestForQuoteReport(String algorithmInfo, RequestForQuoteReport report) {
	}

	void onOrderRequest(String algorithmInfo, OrderRequest orderRequest);

	void onExecutionReportUpdate(String algorithmInfo, ExecutionReport executionReport);

	void onCustomColumns(long timestamp, String algorithmInfo, String instrumentPk, String key, Double value);
}
