package com.lambda.investing.fix.adapter;

public class FixOrderParameters extends FixInstrumentFields {
    public static final char NOT_SET = 0;

    public String clOrdId;
    public String origClOrdId;
    public String orderId;
    public String account;
    public String text;
    public char side = NOT_SET;
    public char ordType = NOT_SET;
    public char timeInForce = NOT_SET;
    public char handlInst = '1';
    public double price = Double.NaN;
    public double stopPx = Double.NaN;
    public double quantity = Double.NaN;
    public long transactTimeMs;

    public void reset() {
        resetInstrument();
        clOrdId = null;
        origClOrdId = null;
        orderId = null;
        account = null;
        text = null;
        side = NOT_SET;
        ordType = NOT_SET;
        timeInForce = NOT_SET;
        handlInst = '1';
        price = Double.NaN;
        stopPx = Double.NaN;
        quantity = Double.NaN;
        transactTimeMs = 0;
    }

    public boolean hasPrice() {
        return Double.isFinite(price);
    }

    public boolean hasStopPx() {
        return Double.isFinite(stopPx);
    }

    public boolean hasQuantity() {
        return Double.isFinite(quantity);
    }

    public boolean hasAccount() {
        return isSet(account);
    }

    public boolean hasOrderId() {
        return isSet(orderId);
    }

    public boolean hasText() {
        return isSet(text);
    }

    public boolean hasTimeInForce() {
        return timeInForce != NOT_SET;
    }
}
