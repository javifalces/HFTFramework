package com.lambda.investing.model.trading;

import lombok.Getter;
import lombok.Setter;

import java.io.Serializable;

@Getter
@Setter
public class RequestForQuoteReport implements Serializable {
    private String rfqId;
    private String instrument;
    private RequestForQuoteOutcome outcome;
    private long timestamp;

    public RequestForQuoteReport() {
    }

    public RequestForQuoteReport(String rfqId, RequestForQuoteOutcome outcome, long timestamp) {
        this.rfqId = rfqId;
        this.outcome = outcome;
        this.timestamp = timestamp;
    }

    public RequestForQuoteReport(String rfqId, String instrument, RequestForQuoteOutcome outcome, long timestamp) {
        this.rfqId = rfqId;
        this.instrument = instrument;
        this.outcome = outcome;
        this.timestamp = timestamp;
    }
}
