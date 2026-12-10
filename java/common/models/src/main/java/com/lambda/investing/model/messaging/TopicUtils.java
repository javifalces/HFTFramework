package com.lambda.investing.model.messaging;

import com.lambda.investing.model.asset.Instrument;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class TopicUtils {
	protected static Logger logger = LogManager.getLogger(TopicUtils.class);


	public static TypeMessage getTypeMessage(String topicReceived){
		String[] topicSplits = topicReceived.split("\\.");
		String typeOfMessage = topicSplits[(topicSplits.length)-1];

		if (typeOfMessage.equalsIgnoreCase(TypeMessage.depth.name())){
			return TypeMessage.depth;
		}

		if (typeOfMessage.equalsIgnoreCase(TypeMessage.trade.name())){
			return TypeMessage.trade;
		}

		if (typeOfMessage.equalsIgnoreCase(TypeMessage.execution_report.name())){
			return TypeMessage.execution_report;
		}

		if (typeOfMessage.equalsIgnoreCase(TypeMessage.order_request.name())) {
			return TypeMessage.order_request;
		}
		if (typeOfMessage.equalsIgnoreCase(TypeMessage.request_for_quote.name())) {
			return TypeMessage.request_for_quote;
		}
		if (typeOfMessage.equalsIgnoreCase(TypeMessage.request_for_quote_report.name())) {
			return TypeMessage.request_for_quote_report;
		}
		if (typeOfMessage.equalsIgnoreCase(TypeMessage.request_for_quote_response.name())) {
			return TypeMessage.request_for_quote_response;
		}

		if (typeOfMessage.equalsIgnoreCase(TypeMessage.command.name())) {
			return TypeMessage.command;
		}

		if (typeOfMessage.equalsIgnoreCase(TypeMessage.factor.name())) {
			return TypeMessage.factor;
		}

		if (typeOfMessage.equalsIgnoreCase(TypeMessage.info.name())) {
			return TypeMessage.info;
		}


		logger.error("topic {} can't found type! return null", topicReceived);
		return null;

	}

	public static String getTopic(Instrument instrument,TypeMessage typeMessage){
		return instrument.getPrimaryKey()+"."+typeMessage.name();
	}

	public static String getTopic(String instrumentPk, TypeMessage typeMessage) {
		return instrumentPk + "." + typeMessage.name();
	}




}
