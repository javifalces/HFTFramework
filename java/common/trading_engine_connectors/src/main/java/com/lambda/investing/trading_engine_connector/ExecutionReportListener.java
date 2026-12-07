package com.lambda.investing.trading_engine_connector;

import com.lambda.investing.model.trading.ExecutionReport;
import com.lambda.investing.model.trading.RequestForQuoteListener;

public interface ExecutionReportListener extends RequestForQuoteListener {

	boolean onExecutionReportUpdate(ExecutionReport executionReport);

	boolean onInfoUpdate(String header, Object message);

}
