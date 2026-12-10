package com.lambda.investing.model.trading;

import lombok.Getter;
import lombok.Setter;

import java.io.Serializable;

@Getter
@Setter
public class RequestForQuoteInstrument implements Serializable {
    private String instrument;
    private String clientId;
    private String tier;
    private int numberOfDealers;

    public RequestForQuoteInstrument() {
    }

    public RequestForQuoteInstrument(String instrument, String clientId, String tier, int numberOfDealers) {
        this.instrument = instrument;
        this.clientId = clientId;
        this.tier = tier;
        this.numberOfDealers = numberOfDealers;
    }
}
