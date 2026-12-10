package com.lambda.investing.model.trading;

import lombok.Getter;
import lombok.Setter;

import java.io.Serializable;

@Getter
@Setter
public class RequestForQuote implements Serializable {
    private String rfqId;
    private RequestForQuoteInstrument requestForQuoteInstrument;
    private Verb verb;
    private double quantity;
    private long timestamp;

    public RequestForQuote() {
    }

    public RequestForQuote(String rfqId, RequestForQuoteInstrument requestForQuoteInstrument, Verb verb,
                           double quantity, long timestamp) {
        this.rfqId = rfqId;
        this.requestForQuoteInstrument = requestForQuoteInstrument;
        this.verb = verb;
        this.quantity = quantity;
        this.timestamp = timestamp;
    }
}
