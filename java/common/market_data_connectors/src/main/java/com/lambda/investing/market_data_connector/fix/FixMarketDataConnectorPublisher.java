package com.lambda.investing.market_data_connector.fix;

import com.lambda.investing.Statistics;
import com.lambda.investing.connector.ConnectorConfiguration;
import com.lambda.investing.connector.ConnectorPublisher;
import com.lambda.investing.fix.FixBrokerConnector;
import com.lambda.investing.fix.FixConnectionConfiguration;
import com.lambda.investing.market_data_connector.AbstractMarketDataConnectorPublisher;
import com.lambda.investing.model.asset.Instrument;

import java.util.List;

public class FixMarketDataConnectorPublisher extends AbstractMarketDataConnectorPublisher
        implements FixMarketDataListener {
    private final FixBrokerConnector fixBrokerConnector;
    private final FixConnectionConfiguration fixConnectionConfiguration;
    private final List<Instrument> instrumentList;
    private FixMarketDataConnector marketDataConnector;

    public FixMarketDataConnectorPublisher(ConnectorConfiguration connectorConfiguration,
                                           ConnectorPublisher connectorPublisher,
                                           FixBrokerConnector fixBrokerConnector,
                                           FixConnectionConfiguration fixConnectionConfiguration,
                                           List<Instrument> instrumentList) {
        super(connectorConfiguration, connectorPublisher);
        this.fixBrokerConnector = fixBrokerConnector;
        this.fixConnectionConfiguration = fixConnectionConfiguration;
        this.instrumentList = instrumentList;
        this.statistics = new Statistics("FixMarketDataConnectorPublisher", 60_000);
    }

    @Override
    public synchronized void init() {
        if (marketDataConnector == null) {
            marketDataConnector = new FixMarketDataConnector(fixBrokerConnector, fixConnectionConfiguration,
                    instrumentList, this);
        }
        marketDataConnector.start();
    }

    @Override
    public synchronized void start() {
        super.start();
        init();
    }

    @Override
    public synchronized void stop() {
        super.stop();
        if (marketDataConnector != null) {
            marketDataConnector.stop();
        }
    }

    @Override
    public void onDepthUpdate(String topic, com.lambda.investing.model.market_data.Depth depth) {
        notifyDepth(topic, depth);
    }

    @Override
    public void onTradeUpdate(String topic, com.lambda.investing.model.market_data.Trade trade) {
        notifyTrade(topic, trade);
    }
}
