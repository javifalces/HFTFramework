package com.lambda.investing.fix;

import org.agrona.DirectBuffer;

public interface FixApplicationListener {

    void onLogon(FixBrokerConnector connector);

    void onDisconnect(FixBrokerConnector connector);

    void onMessage(FixBrokerConnector connector, long messageType, DirectBuffer buffer, int offset, int length,
                   long timestamp);
}
