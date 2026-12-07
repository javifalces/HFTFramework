package com.lambda.investing.fix.adapter;

public class FixInstrumentFields {
    public String symbol;
    public String securityId;
    public String securityIdSource;
    public String securityExchange;

    public void resetInstrument() {
        symbol = null;
        securityId = null;
        securityIdSource = null;
        securityExchange = null;
    }

    public boolean hasSecurityId() {
        return isSet(securityId) && isSet(securityIdSource);
    }

    public boolean hasSecurityExchange() {
        return isSet(securityExchange);
    }

    protected static boolean isSet(String value) {
        return value != null && !value.isEmpty();
    }
}
