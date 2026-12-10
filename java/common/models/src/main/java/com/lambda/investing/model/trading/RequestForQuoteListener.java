package com.lambda.investing.model.trading;

public interface RequestForQuoteListener {

    default boolean onRequestForQuote(RequestForQuote requestForQuote) {
        return true;
    }

    default boolean onRequestForQuoteResponse(RequestForQuoteReport requestForQuoteReport) {
        return true;
    }
}
