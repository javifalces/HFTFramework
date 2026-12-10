package com.lambda.investing.fix.adapter;

import com.lambda.investing.fix.FixConnectionConfiguration;
import uk.co.real_logic.artio.builder.AbstractLogonEncoder;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.dictionary.FixDictionary;

public interface FixMessageAdapter {
    Class<? extends FixDictionary> fixDictionary();

    void configureLogon(AbstractLogonEncoder logon, FixConnectionConfiguration configuration);

    Encoder newOrderSingle(FixOrderParameters order);

    Encoder orderCancelRequest(FixOrderParameters order);

    Encoder orderCancelReplaceRequest(FixOrderParameters order);

    Encoder marketDataRequest(FixMarketDataRequestParameters request);

    Encoder quote(FixQuoteParameters quote);

    Encoder quoteCancel(FixQuoteParameters quote);
}
