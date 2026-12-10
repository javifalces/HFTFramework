package com.lambda.investing.market_data_connector;

import com.lambda.investing.LatencyStatistics;
import com.lambda.investing.Statistics;
import com.lambda.investing.connector.ConnectorConfiguration;
import com.lambda.investing.connector.ConnectorPublisher;
import com.lambda.investing.connector.disruptor.DisruptorConnectorPublisherProvider;
import com.lambda.investing.connector.ordinary.OrdinaryConnectorPublisherProvider;
import com.lambda.investing.connector.zero_mq.ZeroMqPublisher;
import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.Trade;
import com.lambda.investing.model.messaging.Command;
import com.lambda.investing.model.messaging.TypeMessage;
import com.lambda.investing.model.trading.RequestForQuote;
import com.lambda.investing.model.trading.RequestForQuoteReport;
import lombok.Setter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;


public abstract class AbstractMarketDataConnectorPublisher implements MarketDataConnectorPublisher {

    protected boolean enable = true;
    protected ConnectorConfiguration connectorConfiguration;
    protected ConnectorPublisher connectorPublisher;
    protected Statistics statistics;
    protected Logger logger = LogManager.getLogger(AbstractMarketDataConnectorPublisher.class);
    private boolean isZeroMq = false;

    private boolean isDisruptor = false;
    @Setter
    private boolean deleteFromPool = true;

    protected String outputPath;
    private List<MarketDataConnectorPublisherListener> listenerList;


    public void setOutputPath(String outputPath) {
        this.outputPath = outputPath;
    }

    public void setStatistics(Statistics statistics) {
        this.statistics = statistics;
    }

    protected static CountDownLatch latchPauseTradingEngine;
    protected static final Object lockLatchPauseTradingEngine = new Object();
    protected static CountDownLatch latchPauseRlGym;
    protected static final Object lockLatchPauseRlGym = new Object();
    private static volatile boolean PAUSE_TRADING_ENGINE = false;
    private static volatile boolean PAUSE_RL_GYM = false;

    public static volatile boolean FORCE_STOP_BACKTEST = false;

    public static int SPEED = Integer.MIN_VALUE;
    protected static boolean BACKTEST_IS_READY = false;

    public AbstractMarketDataConnectorPublisher(ConnectorConfiguration connectorConfiguration, ConnectorPublisher connectorPublisher) {
        //		this.statistics = new Statistics(headerStatistics,sleepStatistics);
        this.connectorConfiguration = connectorConfiguration;
        this.connectorPublisher = connectorPublisher;
        if (connectorPublisher instanceof ZeroMqPublisher) {
            isZeroMq = true;
        }
        configureDeferredPoolDelete(connectorPublisher);
        listenerList = new ArrayList<>();
    }

    /**
     * {@link DisruptorConnectorPublisherProvider} and {@link OrdinaryConnectorPublisherProvider} may deliver
     * Depth/Trade to listeners asynchronously (worker thread / thread-pool submit) after {@link #notifyDepth}
     * /{@link #notifyTrade} already returned from {@code connectorPublisher.publish(...)}. Returning the pooled
     * object to {@code Depth.DEPTH_POOL}/{@code Trade} pool right after publish() would race with that async
     * read and corrupt it (fields reset mid-read). For those providers, deletion is deferred to the actual
     * consumer once it has safely copied the data out (see {@code DisruptorConnectorPublisherProvider.onEvent}
     * and {@code OrdinaryMarketDataProvider.onUpdate}).
     */
    private void configureDeferredPoolDelete(ConnectorPublisher connectorPublisher) {
        if (connectorPublisher instanceof DisruptorConnectorPublisherProvider) {
            isDisruptor = true;
            deleteFromPool = false;
        }
        if (connectorPublisher instanceof OrdinaryConnectorPublisherProvider) {
            deleteFromPool = false;
        }
    }

    public static boolean isBacktestReady() {
        return BACKTEST_IS_READY;
    }

    public static boolean isPause() {
        return PAUSE_TRADING_ENGINE || PAUSE_RL_GYM;
    }

    /**
     * Pause method to stop backtest when a new order is being processed nad is set to true wuen the ER is notified
     *
     * @param pause
     */
    public static void setPauseTradingEngine(boolean pause) {
        synchronized (lockLatchPauseTradingEngine) {
            if (pause != PAUSE_TRADING_ENGINE) {
                PAUSE_TRADING_ENGINE = pause;
                latchPauseTradingEngine = setPauseLatch(latchPauseTradingEngine, pause);
            }
        }
    }

    /**
     * Pause method to stop backtest when state is send to python until the new step is received
     * @param pause
     */
    public static void setPauseRLGym(boolean pause) {
        synchronized (lockLatchPauseRlGym) {
            if (pause != PAUSE_RL_GYM) {
                PAUSE_RL_GYM = pause;
                latchPauseRlGym = setPauseLatch(latchPauseRlGym, pause);
            }
        }
    }

    private static CountDownLatch setPauseLatch(CountDownLatch latchPauseInput, boolean pause) {
        if (pause) {
            if (latchPauseInput == null || latchPauseInput.getCount() == 0) {
                latchPauseInput = new CountDownLatch(1);
            }
        } else {
            if (latchPauseInput != null) {
                latchPauseInput.countDown();
            }
        }
        return latchPauseInput;
    }

    /**
     * @return false if timeout
     */

    protected static boolean waitIfPause(long timeoutMs) {

        if (PAUSE_TRADING_ENGINE && latchPauseTradingEngine != null && latchPauseTradingEngine.getCount() > 0) {
            try {
                boolean output = true;
                if (timeoutMs > 0) {
                    output = latchPauseTradingEngine.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                } else {
                    latchPauseTradingEngine.await();
                }
                return output;
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }

        if (PAUSE_RL_GYM && latchPauseRlGym != null && latchPauseRlGym.getCount() > 0) {
            try {
                boolean output = true;
                if (timeoutMs > 0) {
                    output = latchPauseRlGym.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                } else {
                    latchPauseRlGym.await();
                }
                return output;
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
        }

        return true;
    }

    protected static void resetPause() {
        setPauseTradingEngine(false);
        setPauseRLGym(false);
    }

    public AbstractMarketDataConnectorPublisher(String name, ConnectorConfiguration connectorConfiguration,
                                                ConnectorPublisher connectorPublisher) {
        //		this.statistics = new Statistics(name, sleepStatistics);
        this.connectorConfiguration = connectorConfiguration;
        this.connectorPublisher = connectorPublisher;
        if (connectorPublisher instanceof ZeroMqPublisher) {
            isZeroMq = true;
        }
        configureDeferredPoolDelete(connectorPublisher);
        listenerList = new ArrayList<>();
    }

    public void register(MarketDataConnectorPublisherListener listener) {
        listenerList.add(listener);
    }

    public void notifyEndOfFile() {
        for (MarketDataConnectorPublisherListener listener : listenerList) {
            listener.notifyEndOfFile();
        }
    }

    public abstract void init();

    public ConnectorConfiguration getConnectorConfiguration() {
        return connectorConfiguration;
    }

    @Override
    public void start() {
        enable = true;
    }

    @Override
    public void stop() {
        enable = false;
    }


    @Override
    public void notifyDepth(String topic, Depth depth) {
//        String depthJson = depth.toString();
        topic = topic + "." + TypeMessage.depth.name();
        if (depth.getTimestampBrokerConnector() == 0) {
            depth.setTimestampBrokerConnector(System.currentTimeMillis());
        }

        //		logger.debug("notify DEPTH {}",depth.toString());
        connectorPublisher.publish(connectorConfiguration, TypeMessage.depth, topic, depth);
        if (statistics != null) {
            statistics.addStatistics(topic);
        }

        if (deleteFromPool) {
            depth.delete();//return to the pool
        }
        // when isDisruptor, delete() is called by DisruptorConnectorPublisherProvider.onEvent after processing
    }

    @Override
    public void notifyTrade(String topic, Trade trade) {
//        String tradeJson = trade.toString();
        topic = topic + "." + TypeMessage.trade.name();
        trade.setTimestampBrokerConnector(System.currentTimeMillis());
        //		logger.debug("notify TRADE {}",trade.toString());
        connectorPublisher.publish(connectorConfiguration, TypeMessage.trade, topic, trade);
        if (statistics != null) {
            statistics.addStatistics(topic);
        }

        if (deleteFromPool) {
            trade.delete();//return to the pool
        }
        // when isDisruptor, delete() is called by DisruptorConnectorPublisherProvider.onEvent after processing
    }

    @Override
    public void notifyRequestForQuote(String topic, RequestForQuote requestForQuote) {
        if (requestForQuote.getTimestamp() == 0) {
            requestForQuote.setTimestamp(System.currentTimeMillis());
        }
        topic = topic + "." + TypeMessage.request_for_quote.name();
        connectorPublisher.publish(connectorConfiguration, TypeMessage.request_for_quote, topic, requestForQuote);
        if (statistics != null) {
            statistics.addStatistics(topic);
        }
    }

    @Override
    public void notifyRequestForQuoteReport(String topic, RequestForQuoteReport requestForQuoteReport) {
        if (requestForQuoteReport.getTimestamp() == 0) {
            requestForQuoteReport.setTimestamp(System.currentTimeMillis());
        }
        topic = topic + "." + TypeMessage.request_for_quote_report.name();
        connectorPublisher.publish(connectorConfiguration, TypeMessage.request_for_quote_report, topic,
                requestForQuoteReport);
        if (statistics != null) {
            statistics.addStatistics(topic);
        }
    }

    public synchronized void notifyCommand(String topic, Command command) {
        String commandJson = command.ToString();

        if (isZeroMq) {
            ZeroMqPublisher zeroMqPublisher = (ZeroMqPublisher) connectorPublisher;
            int beforeCounter = zeroMqPublisher.getOKReceived();
            while (zeroMqPublisher.getOKReceived() == beforeCounter) {
                connectorPublisher.publish(connectorConfiguration, TypeMessage.command, topic, commandJson);
                if (statistics != null)
                    statistics.addStatistics(topic);
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }

            }

        } else {
            connectorPublisher.publish(connectorConfiguration, TypeMessage.command, topic, commandJson);
            if (statistics != null)
                statistics.addStatistics(topic);
        }

        if (statistics != null)
            statistics.addStatistics(topic);

    }
}
