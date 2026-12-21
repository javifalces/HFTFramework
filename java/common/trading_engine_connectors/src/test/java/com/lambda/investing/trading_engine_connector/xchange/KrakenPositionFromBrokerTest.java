package com.lambda.investing.trading_engine_connector.xchange;

import com.lambda.investing.Configuration;
import com.lambda.investing.connector.ConnectorConfiguration;
import com.lambda.investing.connector.ConnectorPublisherProviderFactory;
import com.lambda.investing.connector.ordinary.OrdinaryConnectorConfiguration;
import com.lambda.investing.model.asset.Instrument;
import org.junit.Assume;
import org.junit.Ignore;
import org.junit.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.lambda.investing.connector.ConnectorPublisherProviderFactory.DEFAULT_PRIORITY;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * Live test: needs KRAKEN_APIKEY / KRAKEN_SECRETKEY env vars; EXPECTED_BTC_POSITION (default 0.00329) is the
 * BTC balance of that account.
 */
public class KrakenPositionFromBrokerTest {

    @Ignore("Needs valid Kraken API credentials to run")
    @Test
    public void getPositionFromBrokerReturnsBtcBalance() {
        String apiKey = System.getenv("KRAKEN_APIKEY");
        String secretKey = System.getenv("KRAKEN_SECRETKEY");
        Assume.assumeTrue("KRAKEN_APIKEY/KRAKEN_SECRETKEY not set", apiKey != null && secretKey != null);
        double expected = Double.parseDouble(System.getenv().getOrDefault("EXPECTED_BTC_POSITION", "0.00329"));

        Instrument instrument = new Instrument();
        instrument.setSymbol("btceur");
        instrument.setMarket("kraken");
        instrument.setPriceTick(0.1);
        instrument.setQuantityTick(0.00000001);
        instrument.addMap();
        Set<Instrument> instruments = new HashSet<>();
        instruments.add(instrument);

        ConnectorConfiguration configuration = new OrdinaryConnectorConfiguration();
        com.lambda.investing.connector.AbstractConnectorPublisherProvider connector = ConnectorPublisherProviderFactory
                .createConnectorPublisherProvider(Configuration.BACKTEST_CONNECTOR_PUBLISHER_PROVIDER, "test", 0,
                        DEFAULT_PRIORITY);
        XChangeTradingEngine engine = new XChangeTradingEngine(configuration, connector, configuration, connector,
                new KrakenTradingEngineConfiguration(apiKey, secretKey), instruments);

        Map<String, Double> positions = engine.getPositionFromBroker();
        assertNotNull("getPositionFromBroker failed", positions);
        System.out.println("positions=" + positions);
        assertEquals(expected, positions.get(instrument.getPrimaryKey()), 1e-5);

        java.util.List<Object> infos = new java.util.concurrent.CopyOnWriteArrayList<>();
        connector.register(configuration, (cfg, ts, type, content) -> {
            if (type == com.lambda.investing.model.messaging.TypeMessage.info) {
                infos.add(content);
            }
        });
        engine.requestInfo("junitAlgo." + com.lambda.investing.model.portfolio.Portfolio.REQUESTED_POSITION_INFO);
        System.out.println("infos=" + infos);
        assertEquals(1, infos.size());
        org.junit.Assert.assertTrue(infos.get(0).toString().startsWith("position|"));
    }
}
