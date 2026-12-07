package com.lambda.investing.trading_engine_connector;

import com.lambda.investing.model.trading.ExecutionReport;
import com.lambda.investing.model.trading.RequestForQuote;
import com.lambda.investing.model.trading.RequestForQuoteReport;

public interface ExecutionReportListener {

	boolean onExecutionReportUpdate(ExecutionReport executionReport);

	boolean onInfoUpdate(String header, Object message);

	default boolean onRequestForQuoteFromTradingEngine(RequestForQuote requestForQuote) {
		return true;
	}

	default boolean onRequestForQuoteReportFromTradingEngine(RequestForQuoteReport requestForQuoteReport) {
		return true;
	}

}
