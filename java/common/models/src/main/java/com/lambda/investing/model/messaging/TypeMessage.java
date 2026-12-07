package com.lambda.investing.model.messaging;

public enum TypeMessage {
	//from TopicUtils , topic splitted by . eurusd_darwinex.depth
	depth, trade, execution_report, command, order_request, request_for_quote, request_for_quote_report,
	request_for_quote_response, info, factor
}
