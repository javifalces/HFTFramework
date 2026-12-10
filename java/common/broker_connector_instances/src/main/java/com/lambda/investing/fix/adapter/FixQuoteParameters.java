package com.lambda.investing.fix.adapter;

public class FixQuoteParameters extends FixInstrumentFields {
    public static final int CANCEL_ALL_QUOTES = 5;

    public String quoteReqId;
    public String quoteId;
    public double bidPx = Double.NaN;
    public double offerPx = Double.NaN;
    public double bidSize = Double.NaN;
    public double offerSize = Double.NaN;

    public void reset() {
        resetInstrument();
        quoteReqId = null;
        quoteId = null;
        bidPx = Double.NaN;
        offerPx = Double.NaN;
        bidSize = Double.NaN;
        offerSize = Double.NaN;
    }
}
