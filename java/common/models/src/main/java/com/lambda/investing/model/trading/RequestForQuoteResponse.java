package com.lambda.investing.model.trading;

import lombok.Getter;
import lombok.Setter;

import java.io.Serializable;

@Getter
@Setter
public class RequestForQuoteResponse implements Serializable {
    public enum Status {
        Accept,
        Reject
    }

    private String rfqId;
    private String instrument;
    private String algorithmInfo;
    private Status status;
    private boolean autoReply;
    private double price;
    private String message;
    private long timestamp;

    public RequestForQuoteResponse() {
    }

    public RequestForQuoteResponse(String rfqId, String algorithmInfo, Status status, boolean autoReply,
                                   double price, String message, long timestamp) {
        this.rfqId = rfqId;
        this.algorithmInfo = algorithmInfo;
        this.status = status;
        this.autoReply = autoReply;
        this.price = price;
        this.message = message;
        this.timestamp = timestamp;
    }

    public RequestForQuoteResponse(String rfqId, String instrument, String algorithmInfo, Status status,
                                   boolean autoReply, double price, String message, long timestamp) {
        this.rfqId = rfqId;
        this.instrument = instrument;
        this.algorithmInfo = algorithmInfo;
        this.status = status;
        this.autoReply = autoReply;
        this.price = price;
        this.message = message;
        this.timestamp = timestamp;
    }
}
