package com.lambda.investing.fix.adapter;

public class FixMarketDataRequestParameters extends FixInstrumentFields {
    public static final char SNAPSHOT = '0';
    public static final char SNAPSHOT_PLUS_UPDATES = '1';
    public static final char UNSUBSCRIBE = '2';
    public static final char ENTRY_BID = '0';
    public static final char ENTRY_OFFER = '1';
    public static final char ENTRY_TRADE = '2';

    public String mdReqId;
    public char subscriptionRequestType = SNAPSHOT_PLUS_UPDATES;
    public int marketDepth;
    public boolean incremental = true;
    public boolean includeTrades = true;

    public int entryTypesCount() {
        return includeTrades ? 3 : 2;
    }

    public char entryType(int index) {
        switch (index) {
            case 0:
                return ENTRY_BID;
            case 1:
                return ENTRY_OFFER;
            default:
                return ENTRY_TRADE;
        }
    }
}
