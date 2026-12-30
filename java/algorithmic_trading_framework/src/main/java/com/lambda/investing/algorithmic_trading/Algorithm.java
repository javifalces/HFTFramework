package com.lambda.investing.algorithmic_trading;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.TypeReference;
import com.formdev.flatlaf.FlatDarculaLaf;
import com.formdev.flatlaf.FlatIntelliJLaf;
import com.formdev.flatlaf.FlatLaf;
import com.lambda.investing.Configuration;
import com.lambda.investing.LatencyStatistics;
import com.lambda.investing.PrometheusMetricsExporter;
import com.lambda.investing.algorithmic_trading.candle_manager.CandleFromTickUpdater;
import com.lambda.investing.algorithmic_trading.candle_manager.CandleListener;
import com.lambda.investing.algorithmic_trading.data.CandleData;
import com.lambda.investing.algorithmic_trading.gui.algorithm.AlgorithmGui;
import com.lambda.investing.algorithmic_trading.gui.main.MainMenuGUI;
import com.lambda.investing.algorithmic_trading.hedging.HedgeManager;
import com.lambda.investing.algorithmic_trading.hedging.NoHedgeManager;
import com.lambda.investing.algorithmic_trading.observer.LiveTradeReport;
import com.lambda.investing.algorithmic_trading.observer.PrometheusAlgorithmObserver;
import com.lambda.investing.algorithmic_trading.observer.push.PushService;
import com.lambda.investing.algorithmic_trading.pnl_calculation.PnlSnapshot;
import com.lambda.investing.algorithmic_trading.pnl_calculation.PortfolioManager;
import com.lambda.investing.algorithmic_trading.quoting.QuoteManager;
import com.lambda.investing.algorithmic_trading.reinforcement_learning.SingleInstrumentRLAlgorithm;
import com.lambda.investing.algorithmic_trading.time_service.BacktestTimeService;
import com.lambda.investing.algorithmic_trading.time_service.TimeServiceIfc;
import com.lambda.investing.algorithmic_trading.utils.AlgorithmUtils;
import com.lambda.investing.connector.ThreadUtils;
import com.lambda.investing.market_data_connector.MarketDataListener;
import com.lambda.investing.Statistics;
import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.candle.Candle;
import com.lambda.investing.model.candle.CandleType;
import com.lambda.investing.model.candle.CandlesInfoRequest;
import com.lambda.investing.model.exception.LambdaTradingException;
import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.Trade;
import com.lambda.investing.model.messaging.Command;
import com.lambda.investing.model.portfolio.Portfolio;
import com.lambda.investing.model.trading.*;
import com.lambda.investing.trading_engine_connector.*;
import lombok.Getter;
import lombok.Setter;
import org.apache.curator.shaded.com.google.common.collect.EvictingQueue;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jfree.chart.ChartFactory;
import org.jfree.chart.ChartTheme;


import javax.swing.*;
import java.io.File;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.lambda.investing.Configuration.*;
import static com.lambda.investing.model.Util.fromJsonString;
import static com.lambda.investing.model.Util.fromObject;
import static com.lambda.investing.model.Util.toJsonString;
import static com.lambda.investing.model.candle.Candle.REQUESTED_CANDLES_INFO;
import static com.lambda.investing.model.portfolio.Portfolio.*;
import static org.jfree.chart.ChartFactory.getChartTheme;

public abstract class Algorithm extends AlgorithmParameters implements MarketDataListener, ExecutionReportListener, CandleListener {


    protected static long TIMEOUT_WAIT_DONE_SECONDS = 15;
    // Must exceed the largest burst of orders in flight (e.g. a portfolio rebalance sends one order per instrument):
    // when evicted, the fill ERs of still-open orders are ignored by containsExecutionReport.
    protected static int DEFAULT_QUEUE_CF_TRADE = 2000;
    protected static int DEFAULT_QUEUE_HISTORICAL_ORDER_REQUEST = 2000;
    protected static int DEFAULT_QUEUE_HISTORICAL_TRADES = 5;

    protected Queue<String> cfTradesProcessed;

    protected Queue<ExecutionReport> erTradesProcessed;

    protected Map<String, OrderRequest> historicalOrdersRequestSent;


    public static int LOG_LEVEL = LogLevels.ALL_ITERATION_LOG.ordinal();//0 is s
    private static String REJECTION_NOT_FOUND = "not found for";
    private static Long STATISTICS_PRINT_SECONDS = 60L;
    private List<AlgorithmObserver> algorithmObservers;
    protected static String BASE_PATH_OUTPUT = Configuration.OUTPUT_PATH;
    protected static Integer FIRST_HOUR_DEFAULT = -1;
    protected static Integer LAST_HOUR_DEFAULT = 25;

    private static final String SEND_STATS = "->";
    private static final String RECEIVE_STATS = "<-";

    protected String[] instrumentPks = null;
    protected Integer firstHourOperatingIncluded = FIRST_HOUR_DEFAULT;//starting
    protected Integer lastHourOperatingIncluded = LAST_HOUR_DEFAULT;//stopping

    private AtomicInteger depthReceived = new AtomicInteger(0);
    private AtomicInteger tradeReceived = new AtomicInteger(0);

    private int requestPositionScheduleSeconds;
    private volatile ScheduledExecutorService positionRequestScheduler;

    /**
     * Max time {@link #requestUpdatePosition(boolean)} will block waiting for the broker's answer to
     * the {@code REQUESTED_POSITION_INFO} request before giving up and letting the caller proceed with
     * the last-known position. Without a bound, a broker that never answers would hang the calling
     * thread (e.g. {@code onWeightsUpdate}) forever. Configurable via the
     * {@code positionRequestTimeoutSeconds} parameter.
     */
    private static final int REQUESTED_POSITION_TIMEOUT_SECONDS_DEFAULT = 10;
    private int requestPositionTimeoutSeconds = REQUESTED_POSITION_TIMEOUT_SECONDS_DEFAULT;

    /**
     * Minimum interval between {@code onUpdatePortfolioSnapshot} broadcasts (to {@link AlgorithmObserver}s,
     * e.g. {@code WebAlgorithmObserver}) that are triggered from the depth-update hot path (see
     * {@link #onDepthUpdate(Depth)}). Without this throttle, portfolio/PnL (realizedPnl/unrealizedPnl/totalPnl)
     * shown on e.g. the dashboard's instrument cards would only refresh on trades/registration/backtest-end
     * (the other {@code notifyObserversOnUpdatePortfolioSnapshot} call sites), staying stale mark-to-market
     * between fills even though the underlying {@link PortfolioManager#updateDepth(Depth)} mark-to-market
     * recompute (and thus {@code unrealizedPnl}) happens on every single depth tick. Configurable via the
     * {@code portfolioSnapshotBroadcastIntervalMs} parameter so callers that don't want this extra broadcast
     * fan-out on a very hot live feed can raise it (or effectively disable it with a very large value).
     */
    private long portfolioSnapshotBroadcastIntervalMs = 1000L;
    private volatile long lastPortfolioSnapshotBroadcastTs = 0L;

    protected Logger logger = LogManager.getLogger(Algorithm.class);
    protected boolean manualStop = false;

    @Getter
    @Setter
    protected boolean verbose = true;

    protected AlgorithmConnectorConfiguration algorithmConnectorConfiguration; //must be private because send orders must pass from here except for Portfolio

    @Getter
    protected String algorithmInfo;

    protected final Object lockLatchPosition = new Object();
    protected CountDownLatch lastPositionUpdateCountDown = new CountDownLatch(1);
    private volatile Map<String, Double> lastReceivedPositions;
    private boolean initialPositionLogged = false;
    private volatile boolean brokerPositionLogged = false;

    private static final long REQUESTED_CANDLES_TIMEOUT_SECONDS = 30;
    private final Object lockLatchCandles = new Object();
    private CountDownLatch lastCandlesUpdateCountDown;
    private Map<String, List<Candle>> lastCandlesReceived;

    public String getAlgorithmInfo() {
        return algorithmInfo;
    }

    protected Map<String, InstrumentAlgorithmManager> instrumentToManager;

    protected long seed = 0;


    protected HedgeManager hedgeManager = new NoHedgeManager();

    protected ExecutionReportManager executionReportManager;

    protected boolean sendTradePushMessage = true;

    public QuoteManager getQuoteManager(String instrumentPk) {

        QuoteManager quoteManager = instrumentQuoteManagerMap.get(instrumentPk);
        if (quoteManager == null) {
            quoteManager = new QuoteManager(this, Instrument.getInstrument(instrumentPk));
            instrumentQuoteManagerMap.put(instrumentPk, quoteManager);
        }
        return instrumentQuoteManagerMap.get(instrumentPk);
    }

    public boolean isRlAlgorithm() {
        return this instanceof SingleInstrumentRLAlgorithm;
    }


    private Map<String, Object> defaultParameters;
    protected Map<String, Object> parameters;

    protected Statistics statistics;
    protected LatencyStatistics latencyStatistics;
    protected SlippageStatistics slippageStatistics;

    public void setWaitDone(boolean waitDone) {
        this.waitDone = waitDone;
    }

    public PnlSnapshot getLastPnlSnapshot(String instrumentPk) {
        return portfolioManager.getLastPnlSnapshot(instrumentPk);
    }

    public void addCurrentCustomColumn(String instrumentPk, String key, Double value) {
        portfolioManager.addCurrentCustomColumn(instrumentPk, key, value);
        algorithmNotifier.notifyObserversCustomColumns(getCurrentTimestamp(), instrumentPk, key, value);
    }

    /**
     * Sends a custom notification message to all registered {@link AlgorithmObserver}s, including
     * push-notification observers such as
     * {@link com.lambda.investing.algorithmic_trading.observer.push.PushService}. Unlike
     * {@link com.lambda.investing.algorithmic_trading.observer.push.PushService#onExecutionReportUpdate}
     * (which keeps sending its default trade notification), this lets the algorithm itself decide
     * what to notify and when, instead of the observer deciding on its own.
     *
     * @param name short name/title of the message
     * @param body message body/content
     */
    public void sendPushNotificationMessage(String name, String body) {
        algorithmNotifier.notifyObserversOnUpdateMessage(name, body);
    }

    @Getter
    protected PortfolioManager portfolioManager;
    protected AlgorithmNotifier algorithmNotifier;

    /**
     * Replaces this algorithm's private notifier disruptor with a shared one supplied by
     * {@link MultiAlgorithm} when {@code useCommonNotifierDisruptor} is enabled.
     * Must be called after construction but before {@link #start()}.
     */
    public void useSharedNotifierDisruptor(com.lambda.investing.connector.disruptor.DisruptorConnectorHelper sharedHelper) {
        if (this.algorithmNotifier != null) {
            this.algorithmNotifier.stop();
        }
        this.algorithmNotifier = new AlgorithmNotifier(this, sharedHelper);
    }

    @Getter
    protected boolean isBacktest = false;

    protected boolean uiStarted = false;
    protected ChartTheme theme;

    protected boolean uiEnabled = false;
    protected MainMenuGUI algorithmicTradingGUI;
    protected boolean saveBacktestOutputTrades = true;

    protected boolean printSummaryBacktest = true;
    @Getter
    protected boolean isPaper = false;

    protected TimeServiceIfc timeService;
    protected AlgorithmState algorithmState = AlgorithmState.NOT_INITIALIZED;
    protected String summaryResultsAppend = null;
    private CandleData candleData;

    public boolean isReady() {
        return getAlgorithmState().equals(AlgorithmState.STARTED);
    }

    public AlgorithmState getAlgorithmState() {
        return algorithmState;
    }

    public Map<String, Object> getParameters() {
        return parameters;
    }

    protected String getSyntheticInstrumentPath() {
        String syntheticInstrumentPath = getParameterString(parameters, "syntheticInstrumentFile");
        if (syntheticInstrumentPath != null && syntheticInstrumentPath.isEmpty()) {
            syntheticInstrumentPath = null;
        }
        if (syntheticInstrumentPath != null && !isBacktest && !syntheticInstrumentPath.contains(":")) {
            syntheticInstrumentPath = Configuration.INPUT_PATH + "\\" + syntheticInstrumentPath;
        }

        return syntheticInstrumentPath;
    }

    public Map<String, ExecutionReport> clientOrderIdLastCompletelyFillReceived;
    private static int HISTORICAL_TRADES_SAVE = 50;
    private boolean plotStopHistorical = false;
    protected boolean exitOnStop = true;

    protected boolean waitDone = false;
    private int lastCurrentDay = 0;

    protected boolean algoQuotesEnabled = true;
    //	private List<String> pendingToRemoveClientOrderId;
    private Map<String, QuoteManager> instrumentQuoteManagerMap = new ConcurrentHashMap<>();

    private Map<String, OrderRequest> clientOrderIdToCancelWhenActive = new ConcurrentHashMap<>();
    private CandleFromTickUpdater candleFromTickUpdater;
    public static final Object EXECUTION_REPORT_LOCK = new Object();
    protected Set<Instrument> instruments = new HashSet<>();
    /**
     * Orders still in flight are tracked here because {@link #historicalOrdersRequestSent} is bounded and, with
     * many modifies, evicts orders that are still alive; their fill ER would then be ignored as "not mine".
     */
    private final java.util.Set<String> liveClientOrderIds = java.util.concurrent.ConcurrentHashMap.newKeySet();


    public AlgorithmGui getAlgorithmGui(ChartTheme theme) {
        return null;
    }

    public Algorithm(AlgorithmConnectorConfiguration algorithmConnectorConfiguration, String algorithmInfo,
                     Map<String, Object> parameters) {
        constructorForAbstract(algorithmConnectorConfiguration, algorithmInfo, parameters);
    }

    //for backtesting
    public Algorithm(String algorithmInfo, Map<String, Object> parameters) {
        constructorForAbstract(null, algorithmInfo, parameters);
    }


    public void setHedgeManager(HedgeManager hedgeManager) {
        this.hedgeManager = hedgeManager;
    }

    public HedgeManager getHedgeManager() {
        return hedgeManager;
    }


    public void setSaveBacktestOutputTrades(boolean saveBacktestOutputTrades) {
        this.saveBacktestOutputTrades = saveBacktestOutputTrades;
    }

    public void setPrintSummaryBacktest(boolean printSummaryBacktest) {
        this.printSummaryBacktest = printSummaryBacktest;
    }

    public CandleFromTickUpdater getCandleFromTickUpdater() {
        return candleFromTickUpdater;
    }


    public void configureIsPaper() {
        if (this.algorithmConnectorConfiguration
                .getTradingEngineConnector() instanceof AbstractTradingEngineConnector) {
            AbstractTradingEngineConnector abstractBrokerTradingEngine = (AbstractTradingEngineConnector) this.algorithmConnectorConfiguration
                    .getTradingEngineConnector();
            isPaper = abstractBrokerTradingEngine.getPaperTradingEngine() != null;
        }
    }

    public void constructorForAbstract(AlgorithmConnectorConfiguration algorithmConnectorConfiguration,
                                       String algorithmInfo, Map<String, Object> parameters) {

        candleData = new CandleData();
        executionReportManager = new ExecutionReportManager();
        candleFromTickUpdater = new CandleFromTickUpdater();
        candleFromTickUpdater.register(this);


        algorithmObservers = new ArrayList<>();
        cfTradesProcessed = EvictingQueue.create(DEFAULT_QUEUE_CF_TRADE);
        erTradesProcessed = EvictingQueue.create(DEFAULT_QUEUE_HISTORICAL_TRADES);
        // written by sender threads (registerSentOrderRequest / sendOrderRequest) and read by the ER thread
        historicalOrdersRequestSent = java.util.Collections.synchronizedMap(
                new AlgorithmUtils.MaxSizeHashMap<String, OrderRequest>(DEFAULT_QUEUE_HISTORICAL_ORDER_REQUEST));
        logger.info("CONFIGURATION:\n{}", Configuration.print());

        if (algorithmConnectorConfiguration != null) {
            isBacktest = false;
            this.algorithmConnectorConfiguration = algorithmConnectorConfiguration;
        } else {
            if (isVerbose()) {
                logger.info("BACKTEST detected in {} -> Backtest TimeService", algorithmInfo);
            }
            isBacktest = true;
        }
        timeService = new BacktestTimeService("UTC");

        if (!isBacktest) {
            this.statistics = new Statistics(algorithmInfo, STATISTICS_PRINT_SECONDS * 1000);
            this.latencyStatistics = new LatencyStatistics(algorithmInfo, STATISTICS_PRINT_SECONDS * 1000);
            this.slippageStatistics = new SlippageStatistics(algorithmInfo, STATISTICS_PRINT_SECONDS * 1000);
            setTradingConnectorStatistics();
        }
        this.algorithmInfo = algorithmInfo;
        this.parameters = parameters;
        this.defaultParameters = new ConcurrentHashMap<>(parameters);
        instrumentQuoteManagerMap = new ConcurrentHashMap<>();

        this.instrumentToManager = new ConcurrentHashMap<>();

        this.portfolioManager = new PortfolioManager(this);

        clientOrderIdLastCompletelyFillReceived = Collections
                .synchronizedMap(new LinkedHashMap<String, ExecutionReport>(HISTORICAL_TRADES_SAVE) {

                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, ExecutionReport> entry) {
                        return size() > HISTORICAL_TRADES_SAVE;
                    }
                });


        if (!this.getClass().getSimpleName().equals(MultiAlgorithm.class.getSimpleName())) {
            algorithmNotifier = new AlgorithmNotifier(this, Configuration.THREADS_NOTIFY_ALGORITHM_OBSERVERS);
        }



        if (!isBacktest) {
            register(new LiveTradeReport());// always register live csv observer
            register(new com.lambda.investing.algorithmic_trading.observer.PortfolioReport());// live and paper
            PushService.createPushServices(this);

            boolean prometheusEnabled = PrometheusMetricsExporter.getInstance().isEnabled();
            if (prometheusEnabled) {
                PrometheusAlgorithmObserver prometheusAlgorithmObserver = new PrometheusAlgorithmObserver();
                register(prometheusAlgorithmObserver);
            }
        }

    }

    private void setTradingConnectorStatistics() {
        boolean marketDataProviderIsAbstract = this.algorithmConnectorConfiguration
                .getMarketDataProvider() instanceof com.lambda.investing.market_data_connector.AbstractMarketDataProvider;
        if (marketDataProviderIsAbstract) {
            com.lambda.investing.market_data_connector.AbstractMarketDataProvider abstractMarketDataProvider = (com.lambda.investing.market_data_connector.AbstractMarketDataProvider) this.algorithmConnectorConfiguration
                    .getMarketDataProvider();
            abstractMarketDataProvider.setStatisticsReceived(this.statistics);
            abstractMarketDataProvider.setLatencyStatistics(this.latencyStatistics);
        }

        boolean tradeengineProviderIsAbstract = this.algorithmConnectorConfiguration
                .getTradingEngineConnector() instanceof com.lambda.investing.trading_engine_connector.AbstractTradingEngineConnector;
        if (tradeengineProviderIsAbstract) {
            com.lambda.investing.trading_engine_connector.AbstractTradingEngineConnector abstractTradingEngineConnector = (com.lambda.investing.trading_engine_connector.AbstractTradingEngineConnector) this.algorithmConnectorConfiguration
                    .getTradingEngineConnector();
            abstractTradingEngineConnector.setStatisticsReceived(this.statistics);
            abstractTradingEngineConnector.setLatencyStatistics(this.latencyStatistics);
        }
    }

    public void setPlotStopHistorical(boolean plotStopHistorical) {
        this.plotStopHistorical = plotStopHistorical;
    }

    public void setExitOnStop(boolean exitOnStop) {
        if (isVerbose()) {
            logger.info("Set {} exitOnStop to {}", algorithmInfo, exitOnStop);
        }
        this.exitOnStop = exitOnStop;
    }

    public InstrumentAlgorithmManager getInstrumentManager(String instrumentPk) {
        InstrumentAlgorithmManager instrumentAlgorithmManager = instrumentToManager.get(instrumentPk);
        if (instrumentAlgorithmManager == null) {
            instrumentAlgorithmManager = new InstrumentAlgorithmManager(Instrument.getInstrument(instrumentPk), isBacktest);
            instrumentToManager.put(instrumentPk, instrumentAlgorithmManager);
        }
        return instrumentToManager.get(instrumentPk);
    }

    public Map<String, ExecutionReport> getActiveOrders(Instrument instrument) {
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrument.getPrimaryKey());
        return instrumentAlgorithmManager.getAllActiveOrders();
    }

    public Map<String, OrderRequest> getRequestOrders(Instrument instrument) {
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrument.getPrimaryKey());
        return instrumentAlgorithmManager.getAllRequestOrders();
    }

    public void setAllRequestOrders(Instrument instrument, Map<String, OrderRequest> requestOrders) {
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrument.getPrimaryKey());
        instrumentAlgorithmManager.setAllRequestOrders(requestOrders);
    }

    /**
     * Registers an {@link OrderRequest} that was sent to the {@link com.lambda.investing.trading_engine_connector.TradingEngineConnector}
     * outside of {@link #sendOrderRequest(OrderRequest)} (e.g. by a per-instrument {@code Executor} in
     * {@code factor_investing.executors}, which talks to the trading engine directly). Without this
     * registration {@link #containsExecutionReport(ExecutionReport)} never recognizes the resulting
     * ExecutionReports as belonging to this algorithm instance, so {@link #onExecutionReportUpdate(ExecutionReport)}
     * silently ignores them and portfolio/pnl tracking (netInvestment, realizedPnl, ...) never updates.
     * <p>
     * Besides the per-instrument {@code requestOrders} bookkeeping (mirroring {@link #sendOrderRequest(OrderRequest)}),
     * this MUST also register in {@link #historicalOrdersRequestSent}: {@link #updateAllActiveOrders(ExecutionReport)}
     * unconditionally removes the clientOrderId from the per-instrument {@code requestOrders} map as soon as the
     * FIRST (e.g. {@code Active}) ExecutionReport for it is processed. Without the permanent
     * {@code historicalOrdersRequestSent} record, {@link #containsInstrumentOrder(String, String)} would then fail
     * for every SUBSEQUENT ExecutionReport of that same order (e.g. {@code PartialFilled}/{@code CompletelyFilled}),
     * so fills would be silently dropped and {@link com.lambda.investing.algorithmic_trading.pnl_calculation.PortfolioManager#addTrade(ExecutionReport)}
     * would never run -&gt; {@code PortfolioSnapshot}/{@code PnlSnapshotOrders} would stay stale forever.
     *
     * @param orderRequest the order request already sent (or about to be sent) to the trading engine
     */
    public void registerSentOrderRequest(OrderRequest orderRequest) {
        Instrument instrument = Instrument.getInstrument(orderRequest.getInstrument());
        Map<String, OrderRequest> requestOrders = getRequestOrders(instrument);
        requestOrders.put(orderRequest.getClientOrderId(), orderRequest);
        setAllRequestOrders(instrument, requestOrders);
        historicalOrdersRequestSent.put(orderRequest.getClientOrderId(), orderRequest);
        liveClientOrderIds.add(orderRequest.getClientOrderId());
    }

    public void register(AlgorithmObserver algorithmObserver) {
        if (algorithmObservers.contains(algorithmObserver)) {
            logger.warn("Observer {} already registered - skipping", algorithmObserver.getClass().getSimpleName());
            return;
        }
        algorithmObservers.add(algorithmObserver);
        logger.info("AlgorithmObservers count: {}", algorithmObservers.size());
        algorithmNotifier.notifyLastParams();
        algorithmNotifier.notifyObserversOnUpdatePortfolioSnapshot(portfolioManager.getPortfolioSnapshot());
    }

    public void deregister(AlgorithmObserver algorithmObserver) {
        algorithmObservers.remove(algorithmObserver);
    }

    public List<AlgorithmObserver> getAlgorithmObservers() {
        return algorithmObservers;
    }

    public void setAlgorithmConnectorConfiguration(AlgorithmConnectorConfiguration algorithmConnectorConfiguration) {
        this.algorithmConnectorConfiguration = algorithmConnectorConfiguration;
    }

    //Parameter settings
    public void setParameters(Map<String, Object> parameters) {
        this.parameters = parameters;

        this.instrumentPks = getParameterArrayString(parameters, "instrumentPks");
        if (instrumentPks == null) {
            String instrumentPk = getParameterString(parameters, "instrument");
            if (instrumentPk != null) {
                this.instrumentPks = new String[]{instrumentPk};
            }
        }

        this.firstHourOperatingIncluded = getParameterIntOrDefault(parameters, "firstHour", "first_hour",
                FIRST_HOUR_DEFAULT);//UTC time 6 -9
        this.lastHourOperatingIncluded = getParameterIntOrDefault(parameters, "lastHour", "last_hour",
                LAST_HOUR_DEFAULT);//UTC  18-21

        if (this.firstHourOperatingIncluded != FIRST_HOUR_DEFAULT
                || this.lastHourOperatingIncluded != LAST_HOUR_DEFAULT) {
            if (isVerbose()) {
                logger.info("Current time {} in utc is {}", new Date(), Instant.now());
                logger.info("start UTC hour at {} and finished on {} ,both included", this.firstHourOperatingIncluded,
                        this.lastHourOperatingIncluded);
            }

        }

        this.seed = getParameterIntOrDefault(parameters, "seed", 0);//load it here for initialization
        if (this.seed != 0) {
            setSeed(this.seed);
        }

        this.requestPositionScheduleSeconds = getParameterIntOrDefault(parameters, "requestPositionScheduleSeconds", 60 * 15);//just in case every 15mins
        this.requestPositionTimeoutSeconds = getParameterIntOrDefault(parameters, "positionRequestTimeoutSeconds",
                REQUESTED_POSITION_TIMEOUT_SECONDS_DEFAULT);
        this.portfolioSnapshotBroadcastIntervalMs = (long) getParameterDoubleOrDefault(parameters,
                "portfolioSnapshotBroadcastIntervalMs", 1000.0);

        uiEnabled = getParameterIntOrDefault(parameters, "ui", 0) == 1;
        if (uiEnabled) {
            System.out.println("UI ENABLED");
            logger.info("UI ENABLED");
        }

        algorithmNotifier.notifyObserversOnUpdateParams(this.parameters);


    }

    public void setUiEnabled(boolean uiEnabled) {
        this.uiEnabled = uiEnabled;
    }

    protected void setSeed(long seed) {
        logger.info("setting seed from algorithm to {}", seed);
        SET_RANDOM_SEED(seed);
    }

    public void setParameter(String name, Object value) {
        this.parameters.put(name, value);
        setFieldByReflection(name, value);
        algorithmNotifier.notifyObserversOnUpdateParams(this.parameters);
    }

    /**
     * Sets a field value using reflection by searching the class hierarchy.Used when UI changes
     *
     * @param fieldName the name of the field to set
     * @param value     the value to set
     * @return true if the field was found and set successfully, false otherwise
     */
    protected boolean setFieldByReflection(String fieldName, Object value) {
        try {
            java.lang.reflect.Field field = findFieldInClassHierarchy(this.getClass(), fieldName);
            if (field != null) {
                field.setAccessible(true);
                Object convertedValue = convertValueToFieldType(value, field.getType());
                field.set(this, convertedValue);
                logger.debug("Successfully set field '{}' to value: {}", fieldName, convertedValue);
                return true;
            } else {
                logger.debug("Field '{}' not found in class hierarchy", fieldName);
                return false;
            }
        } catch (IllegalAccessException e) {
            logger.warn("Could not access field '{}': {}", fieldName, e.getMessage());
            return false;
        } catch (Exception e) {
            logger.warn("Error setting field '{}': {}", fieldName, e.getMessage());
            return false;
        }
    }

    private java.lang.reflect.Field findFieldInClassHierarchy(Class<?> clazz, String fieldName) {
        Class<?> currentClass = clazz;
        while (currentClass != null) {
            try {
                return currentClass.getDeclaredField(fieldName);
            } catch (NoSuchFieldException e) {
                currentClass = currentClass.getSuperclass();
            }
        }
        return null;
    }

    private Object convertValueToFieldType(Object value, Class<?> targetType) {
        if (value == null || targetType.isInstance(value)) {
            return value;
        }

        // Handle primitive types and their wrappers
        if (targetType == int.class || targetType == Integer.class) {
            if (value instanceof Number) {
                return ((Number) value).intValue();
            }
            return Integer.parseInt(value.toString());
        } else if (targetType == long.class || targetType == Long.class) {
            if (value instanceof Number) {
                return ((Number) value).longValue();
            }
            return Long.parseLong(value.toString());
        } else if (targetType == double.class || targetType == Double.class) {
            if (value instanceof Number) {
                return ((Number) value).doubleValue();
            }
            return Double.parseDouble(value.toString());
        } else if (targetType == float.class || targetType == Float.class) {
            if (value instanceof Number) {
                return ((Number) value).floatValue();
            }
            return Float.parseFloat(value.toString());
        } else if (targetType == boolean.class || targetType == Boolean.class) {
            if (value instanceof Boolean) {
                return value;
            }
            if (value instanceof Number) {
                return ((Number) value).intValue() != 0;
            }
            return Boolean.parseBoolean(value.toString());
        } else if (targetType == String.class) {
            return value.toString();
        }

        // If no conversion is needed or possible, return the value as is
        return value;
    }

    public abstract String printAlgo();

    public void init() {
        if (algorithmState.getNumber() < 0) {
            algorithmState = AlgorithmState.INITIALIZING;
            if (isVerbose())
                logger.info("[{}]Initializing algorithm {}", getCurrentTime(), algorithmInfo);

            if (algorithmConnectorConfiguration == null) {
                logger.error("can't initialize {} without AlgorithmConnectorConfiguration set", algorithmInfo);
            }
            this.algorithmConnectorConfiguration.getTradingEngineConnector().register(this.algorithmInfo, this);
            this.algorithmConnectorConfiguration.getMarketDataProvider().register(this);

            //send request synchronously to get my position and wait for it to be received
            requestUpdatePosition(true);//get my position initially

            algorithmState = AlgorithmState.INITIALIZED;
            if (isVerbose())
                logger.info("[{}]initialized  {}", getCurrentTime(), algorithmInfo);

        } else {
            logger.warn("trying to init already initialized {}", algorithmInfo);
        }
    }

    protected void setPortfolio(Portfolio portfolio) {
        if (portfolio == null) {
            logger.warn("initial portfolio is null on {} -> not setting it", this.algorithmInfo);
        } else {
            portfolioManager.setPortfolio(portfolio);
        }
    }

    //PostContruct and destroy resset
    public void start() {
        if (manualStop) {
            return;
        }
        if (algorithmState.equals(AlgorithmState.INITIALIZED) || algorithmState.equals(AlgorithmState.STOPPED)) {
            algorithmState = AlgorithmState.STARTING;
            if (isVerbose()) {
                logger.info("[{}] Start algorithm {}", getCurrentTime(), algorithmInfo);
            }
            algorithmState = AlgorithmState.STARTED;

            //set initial portfolio things from file
            //			Portfolio portfolio = algorithmConnectorConfiguration.getTradingEngineConnector().getPortfolio();
            //			setPortfolio(portfolio);

            //send request
            requestInfo(this.algorithmInfo + "." + REQUESTED_PORTFOLIO_INFO);
            if (!isBacktest) {
                configureIsPaper();//now we have all connector configured
                if (!isPaper) {
                    startPositionRequestScheduler();
                }
            }
            if (uiEnabled && !uiStarted) {
                //start UI
                startUI();
            }
        }
    }

    protected void startUI() {
        setTheme();
        uiStarted = true;
    }

    private void setTheme() {
        //https://www.formdev.com/flatlaf/themes/
        FlatLaf flatLaf = null;
        if (isBacktest) {
            flatLaf = new FlatIntelliJLaf();
        } else {
            flatLaf = new FlatDarculaLaf();
        }

        try {
            UIManager.setLookAndFeel(flatLaf);
        } catch (Exception ex) {
            System.err.println("Failed to initialize LaF");
        }
        theme = getChartTheme();
        ChartFactory.setChartTheme(theme);
    }

    public void manualStop() {
        if (isVerbose()) {
            logger.info("[{}] Manual stop received  {}", getCurrentTime(), algorithmInfo);
        }
        manualStop = true;
        cancelAllInstruments();//force cancelling all orders to avoid to be stuck on waiting for orders fill to
        logger.info(portfolioManager.getPortfolioSnapshot().toString());
        stop();
    }

    public void manualStart() {
        if (isVerbose()) {
            logger.info("[{}] Manual start received  {}", getCurrentTime(), algorithmInfo);
        }
        manualStop = false;
        start();
    }

    public void stop() {
        if (algorithmState.equals(AlgorithmState.STARTED)) {
            algorithmState = AlgorithmState.STOPPING;
            if (isVerbose()) {
                logger.info("[{}] Stop received  {}", getCurrentTime(), algorithmInfo);
            }
            algorithmState = AlgorithmState.STOPPED;

            cancelAllInstruments();//out of market

            if (!isBacktest) {
                stopPositionRequestScheduler();
                //save trades
                saveLiveOutputTrades();
            }

        }


    }

    protected Verb inferVerb(Trade trade, Instrument instrument) {
        try {
            Depth lastDepth = getLastDepth(instrument);
            if (lastDepth == null) {
                return null;
            }
            return trade.inferVerb(lastDepth);
        } catch (Exception e) {
            logger.warn("[{}] Could not infer verb from trade {}: {}", getCurrentTime(), trade, e.getMessage());
            return null;
        }
    }


    private void saveLiveOutputTrades() {
        String todayStr = getCurrentDayStr();
        try {
            String basePath = BASE_PATH_OUTPUT + File.separator + "live_trades_table_" + algorithmInfo + "_"
                    + "_" + todayStr;
            portfolioManager.getTradesTableAndSave(basePath);
            System.out.println("STOP algo ->  saved trades at " + basePath + "_(instrument_pk).csv");
            logger.info("Stop live trading algo {} saving trades at {}_(instrument_pk).csv", algorithmInfo,
                    basePath);
            printSummaryResults();

        } catch (Exception e) {
            logger.error("something goes wrong on {} stop function", e);
            System.err.println(Configuration
                    .formatLog("something goes wrong on {} stop function", e.getMessage()));
        }

    }

    public Depth getLastDepth(Instrument instrument) {
        return getInstrumentManager(instrument.getPrimaryKey()).getLastDepth();
    }

    /**
     * Force update depth by calling onDepthUpdate with the last Depth of all instruments in the InstrumentManager.Check basedDepth or override it
     */
    public void forceUpdateDepth() {
        for (InstrumentAlgorithmManager instrumentAlgorithmManager : instrumentToManager.values()) {
            Depth lastDepth = instrumentAlgorithmManager.getLastDepth();
            if (lastDepth != null) {
                //normally base algo timestamp will discard the update
                //normally base algo double count will discard the update
                onDepthUpdate(lastDepth);
            }
        }
    }


    /**
     * Method that will be called every day and should restart all to start new fresh day
     */
    public void resetAlgorithm() {
        logger.info("[{}]Reset algorithm {}", getCurrentTime(), algorithmInfo);
        //		this.portfolioManager.reset();//will reset trades!

        for (QuoteManager quoteManager : instrumentQuoteManagerMap.values()) {
            quoteManager.reset();
        }

        clientOrderIdLastCompletelyFillReceived.clear();
        clientOrderIdToCancelWhenActive.clear();
        depthReceived = new AtomicInteger(0);
        tradeReceived = new AtomicInteger(0);

        if (algorithmConnectorConfiguration != null) {
            algorithmConnectorConfiguration.getMarketDataProvider().reset();
            algorithmConnectorConfiguration.getTradingEngineConnector().reset();
        }
        timeService.reset();
        algorithmState = AlgorithmState.INITIALIZED;
        lastCurrentDay = 0;
        portfolioManager.reset();

        for (InstrumentAlgorithmManager instrumentAlgorithmManager : instrumentToManager.values()) {
            instrumentAlgorithmManager.reset();
        }
    }


    //trading

    public String generateClientOrderId() {
        return OrderRequest.generateClientOrderId();
    }

    protected void requestInfo(String info) {
        algorithmConnectorConfiguration.getTradingEngineConnector().requestInfo(info);
    }

    private void startPositionRequestScheduler() {
        if (requestPositionScheduleSeconds > 0) {
            if (positionRequestScheduler == null || positionRequestScheduler.isShutdown()) {
                positionRequestScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "PositionRequest-Scheduler");
                    t.setDaemon(true);
                    t.setPriority(Thread.MIN_PRIORITY);
                    return t;
                });
                positionRequestScheduler.scheduleAtFixedRate(() -> {
                    try {
                        requestInfo(this.algorithmInfo + "." + REQUESTED_POSITION_INFO);
                    } catch (Exception e) {
                        logger.error("Error requesting position info", e);
                    }
                }, requestPositionScheduleSeconds, requestPositionScheduleSeconds, TimeUnit.SECONDS);
                logger.info("Position request scheduler started with interval {} seconds", requestPositionScheduleSeconds);
            }
        }
    }

    private void stopPositionRequestScheduler() {
        ScheduledExecutorService scheduler = this.positionRequestScheduler;
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.shutdown();
            try {
                if (!scheduler.awaitTermination(2, TimeUnit.SECONDS)) {
                    scheduler.shutdownNow();
                }
            } catch (InterruptedException ie) {
                scheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    public OrderRequest createActiveCancel(String origClientOrderId) {
        for (InstrumentAlgorithmManager instrumentAlgorithmManager : instrumentToManager.values()) {
            Map<String, ExecutionReport> activeOrders = instrumentAlgorithmManager.getAllActiveOrders();
            if (activeOrders.containsKey(origClientOrderId)) {
                return createCancel(instrumentAlgorithmManager.getInstrument(), origClientOrderId);
            }
        }
        return null;
    }

    public OrderRequest createCancel(Instrument instrument, String origClientOrderId) {
        OrderRequest cancelOrderRequest = new OrderRequest();
        cancelOrderRequest.setOrderRequestAction(OrderRequestAction.Cancel);
        cancelOrderRequest.setOrigClientOrderId(origClientOrderId);
        cancelOrderRequest.setAlgorithmInfo(algorithmInfo);
        cancelOrderRequest.setClientOrderId(generateClientOrderId());
        cancelOrderRequest.setInstrument(instrument.getPrimaryKey());
        cancelOrderRequest.setTimestampCreation(getCurrentTimestamp());
        if (latencyStatistics != null) {
            latencyStatistics.startKeyStatistics("cancel", cancelOrderRequest.getClientOrderId(), cancelOrderRequest.getTimestampCreation());
        }
        return cancelOrderRequest;
    }

    public void cancelAllVerb(Instrument instrument, Verb verb) {
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrument.getPrimaryKey());
        Map<String, ExecutionReport> instrumentActiveOrders = instrumentAlgorithmManager.getAllActiveOrders();

        if (!instrumentActiveOrders.isEmpty() && LOG_LEVEL > LogLevels.DISABLE.ordinal()) {
            logger.info("cancelAll verb {}  {} active orders {}", verb, instrument, instrumentActiveOrders.size());
        }
        for (String clientOrderId : instrumentActiveOrders.keySet()) {
            ExecutionReport executionReport = instrumentActiveOrders.get(clientOrderId);
            if (!executionReport.getVerb().equals(verb)) {
                continue;
            }

            OrderRequest cancelOrderRequest = createCancel(instrument, clientOrderId);
            this.algorithmConnectorConfiguration.getTradingEngineConnector().orderRequest(cancelOrderRequest);
        }

        //save requested orders to cancel after active received
        Map<String, OrderRequest> requestOrders = instrumentAlgorithmManager.getAllRequestOrders();

        try {
            for (String clientOrderId : requestOrders.keySet()) {
                OrderRequest orderRequest = requestOrders.get(clientOrderId);
                if (orderRequest.getVerb().equals(verb)) {
                    clientOrderIdToCancelWhenActive.put(clientOrderId, orderRequest);
                }
            }
        } catch (Exception e) {
            logger.error("error on cancelAllVerb ", e);
            e.printStackTrace();
        }

    }

    private void cancelAllInstruments() {
        for (InstrumentAlgorithmManager instrumentAlgorithmManager : instrumentToManager.values()) {
            Instrument instrument = instrumentAlgorithmManager.getInstrument();
            try {
                getQuoteManager(instrument.getPrimaryKey()).unquote();
            } catch (LambdaTradingException e) {
                logger.error("can't unquote instrument {} on stop algorithm", instrument.getPrimaryKey(), e);
            }
            cancelAll(instrument);

            List<OrderRequest> activeOrders = this.algorithmConnectorConfiguration.getTradingEngineConnector().activeOrders();

            if (activeOrders != null && !activeOrders.isEmpty()) {
                logger.warn("cancelAllInstruments {} active orders {}", instrument, activeOrders.size());
                //log all active orders detected
                for (OrderRequest orderRequest : activeOrders) {
                    logger.warn("cancelAllInstruments {} active order {}", instrument, orderRequest);
                }
                this.algorithmConnectorConfiguration.getTradingEngineConnector().cancelAll(instrument);
            }

        }
    }

    public void cancelAll(Instrument instrument) {
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrument.getPrimaryKey());
        Map<String, ExecutionReport> instrumentActiveOrders = instrumentAlgorithmManager.getAllActiveOrders();

        if (!instrumentActiveOrders.isEmpty() && LOG_LEVEL > LogLevels.DISABLE.ordinal()) {
            logger.info("cancelAll {} active orders {}", instrument, instrumentActiveOrders.size());
        }

        List<String> notActiveClientOrderId = new ArrayList<>();
        for (String clientOrderId : instrumentActiveOrders.keySet()) {
            ExecutionReport executionReport = instrumentActiveOrders.get(clientOrderId);
            if (ExecutionReport.isLiveStatus(executionReport)) {
                OrderRequest cancelOrderRequest = createCancel(instrument, clientOrderId);
                this.algorithmConnectorConfiguration.getTradingEngineConnector().orderRequest(cancelOrderRequest);
            } else {
                logger.info("not sending cancel for clientOrderId {} because executionReport status is {}",
                        clientOrderId, executionReport.getExecutionReportStatus());
                notActiveClientOrderId.add(clientOrderId);
            }
        }
        //remove all keys that are not active to avoid to try to cancel them again on active received
        for (String clientOrderId : notActiveClientOrderId) {
            instrumentActiveOrders.remove(clientOrderId);
        }


        //save requested orders to cancel after active received
        Map<String, OrderRequest> requestOrders = instrumentAlgorithmManager.getAllRequestOrders();
        try {
            for (Map.Entry<String, OrderRequest> entry : requestOrders.entrySet()) {
                String clientOrderId = entry.getKey();
                OrderRequest requestOrder = entry.getValue();
                if (clientOrderId != null && requestOrder != null) {
                    clientOrderIdToCancelWhenActive.put(clientOrderId, requestOrder);
                }

            }
        } catch (Exception e) {
            logger.error("error on cancelAll ", e);
            e.printStackTrace();
        }

    }

    public QuoteRequest createQuoteRequest(Instrument instrument) {
        QuoteRequest quoteRequest = new QuoteRequest();
        quoteRequest.setReferenceTimestamp(getLastDepth(instrument).getTimestamp());
//        quoteRequest.setReferenceTimestamp(getCurrentTime().getTime());
        quoteRequest.setAlgorithmInfo(algorithmInfo);
        quoteRequest.setInstrument(instrument);
        return quoteRequest;
    }

    public boolean inOperationalTime() {
        if (firstHourOperatingIncluded < 0 && lastHourOperatingIncluded < 0) {
            //all day
            return true;
        }
        int hour = getCurrentTimeHour();
        if (hour >= firstHourOperatingIncluded && hour <= lastHourOperatingIncluded) {
            return true;
        }
        return false;
    }

    public boolean isEndOfBacktestDay() {
        int hour = getCurrentTimeHour();
        if (hour >= firstHourOperatingIncluded && hour > lastHourOperatingIncluded) {
            return true;
        }
        return false;


    }

    protected boolean checkOperationalTime() {
        if (inOperationalTime()) {
            if (manualStop) {
                //not enable until start!
                return true;
            }
            if (getAlgorithmState().equals(AlgorithmState.STOPPED)) {
                logger.info(
                        "[{}] inOperationalTime firstHourOperatingIncluded:{} lastHourOperatingIncluded:{} => start ",
                        getCurrentTime(), firstHourOperatingIncluded, lastHourOperatingIncluded);
            }
            start();
            return true;
        } else {
            if (getAlgorithmState().equals(AlgorithmState.STARTED)) {
                logger.info(
                        "[{}] not inOperationalTime firstHourOperatingIncluded:{} lastHourOperatingIncluded:{} => stop ",
                        getCurrentTime(), firstHourOperatingIncluded, lastHourOperatingIncluded);
            }
            stop();


        }

        //check change of day
        if (lastCurrentDay == 0) {
            lastCurrentDay = getCurrentTimeDay();
        } else if (lastCurrentDay != getCurrentTimeDay()) {
            logger.info("{} change of day detected {} - {}", getCurrentTime(), lastCurrentDay, getCurrentTimeDay());
            lastCurrentDay = getCurrentTimeDay();
            onNewDay();
        }

        return false;
    }

    protected void onFinishedBacktest() {
        if (isBacktest) {
            algorithmNotifier.notifyObserversOnUpdatePortfolioSnapshot(portfolioManager.getPortfolioSnapshot());

            if (saveBacktestOutputTrades) {
                saveBacktestTrades();
            }

            if (printSummaryBacktest) {
                printSummaryResults();
            }

            if (plotStopHistorical) {
                plotBacktestResults();
            }

            if (exitOnStop) {
                if (waitDone) {
                    logger.info("waitDone to exit backtest...");
                    System.out.println("waitDone to exit backtest...");
                    waitDoneState();
                }
                System.out.println("Exit on stop in backtest");
                logger.info("Exit on stop in backtest");
                System.exit(0);
            }
        } else {
            logger.warn("onFinishedBacktest called but is not backtest");
            System.out.println("WARNING onFinishedBacktest called but is not backtest");
        }

    }

    protected void waitDoneState() {
        Date startWaiting = new Date();
        while (waitDone) {
            Thread.onSpinWait();
            long elapsed = new Date().getTime() - startWaiting.getTime();
            if (elapsed > TIMEOUT_WAIT_DONE_SECONDS * 1000) {
                logger.error("waitDoneState timeout {} seconds elapsed", TIMEOUT_WAIT_DONE_SECONDS);
                System.out.println("waitDoneState timeout " + TIMEOUT_WAIT_DONE_SECONDS + " seconds elapsed");
                break;
            }
        }

    }

    protected void onNewDay() {
        //reset the algo
        resetAlgorithm();
    }

    private void updateAllActiveOrders(ExecutionReport executionReport) {
        if (getAlgorithmState() == AlgorithmState.STOPPED) {
            // When stopped, skip all internal active-order book-keeping (required to not
            // corrupt state when resetting RL / restarting), BUT we MUST still dispatch
            // any pending cancel-when-active requests.  Orders that were in-flight
            // (sent but not yet acknowledged by the broker) at the moment of stop are
            // registered in clientOrderIdToCancelWhenActive by cancelAll().  If their
            // Active ER arrives after the algo transitions to STOPPED and we skip them
            // here, the cancel is never sent → broker keeps the order live → no
            // Cancelled ER ever arrives → frontend shows stale active orders indefinitely.
            boolean isActiveEr =
                    executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.Active)
                            || executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.PartialFilled);
            if (isActiveEr && clientOrderIdToCancelWhenActive.containsKey(executionReport.getClientOrderId())) {
                String instrumentPk = executionReport.getInstrument();
                InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrumentPk);
                OrderRequest cancelRequest = createCancel(instrumentAlgorithmManager.getInstrument(),
                        executionReport.getClientOrderId());
                try {
                    sendOrderRequest(cancelRequest);
                    clientOrderIdToCancelWhenActive.remove(executionReport.getClientOrderId());
                    logger.info("[{}] Sent delayed cancel for in-flight order {} that became active after stop",
                            getCurrentTime(), executionReport.getClientOrderId());
                } catch (LambdaTradingException e) {
                    logger.error("can't cancel in-flight order {} after stop: {}", executionReport.getClientOrderId(), e.getMessage());
                }
            }
            return;
        }//required to not update when we are resetting RL
        String instrumentPk = executionReport.getInstrument();
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrumentPk);

        Queue<String> tradesInstrument = instrumentAlgorithmManager.getCfTradesReceived();


        Map<String, OrderRequest> instrumentSendOrders = instrumentAlgorithmManager.getAllRequestOrders();

        boolean isActive =
                executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.Active) || executionReport
                        .getExecutionReportStatus().equals(ExecutionReportStatus.PartialFilled);

        boolean orderRequestNew = instrumentSendOrders.containsKey(executionReport.getClientOrderId()) && instrumentSendOrders
                .get(executionReport.getClientOrderId()).getOrderRequestAction().equals(OrderRequestAction.Send);

        boolean isNewRejected = executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.Rejected) && orderRequestNew;
        boolean isInactive =
                executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.Cancelled) || isNewRejected || executionReport
                        .getExecutionReportStatus().equals(ExecutionReportStatus.CompletelyFilled);

        boolean isCancelRejected = executionReport.getExecutionReportStatus()
                .equals(ExecutionReportStatus.CancelRejected);
        //todo search on active to delete in case
        boolean isFilled = executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.PartialFilled)
                || executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.CompletelyFilled);

        //remove from requestOrders
        //		if (!instrumentSendOrders.containsKey(executionReport.getClientOrderId())) {
        //			logger.warn("received ER very fast {}    {}", executionReport.getClientOrderId(),executionReport.getExecutionReportStatus());
        //			pendingToRemoveClientOrderId.add(executionReport.getClientOrderId());
        //		}
        instrumentSendOrders.remove(executionReport.getClientOrderId());
        setAllRequestOrders(instrumentAlgorithmManager.getInstrument(), instrumentSendOrders);

        if (isActive) {
            boolean wasACfTrade = tradesInstrument.contains(executionReport.getClientOrderId());
            if (!wasACfTrade) {

                Map<String, ExecutionReport> instrumentActiveOrders = instrumentAlgorithmManager.getAllActiveOrders();

                instrumentActiveOrders.put(executionReport.getClientOrderId(), executionReport);
                //remove in case of modify!
                if (executionReport.getOrigClientOrderId() != null) {
                    instrumentActiveOrders.remove(executionReport.getOrigClientOrderId());
                }
                //update it
                instrumentAlgorithmManager.setAllActiveOrders(instrumentActiveOrders);
                if (LOG_LEVEL > LogLevels.SOME_ITERATION_LOG.ordinal()) {
                    logger.debug("ER {} received active  {} ", executionReport.getClientOrderId(),
                            executionReport.getVerb());
                }

                if (clientOrderIdToCancelWhenActive.containsKey(executionReport.getClientOrderId())) {
                    if (LOG_LEVEL > LogLevels.SOME_ITERATION_LOG.ordinal()) {
                        logger.debug("ER {} detected to be canceled", executionReport.getClientOrderId());
                    }
                    OrderRequest cancelRequest = createCancel(instrumentAlgorithmManager.getInstrument(),
                            executionReport.getClientOrderId());
                    try {
                        sendOrderRequest(cancelRequest);
                        clientOrderIdToCancelWhenActive.remove(executionReport.getClientOrderId());
                    } catch (LambdaTradingException e) {
                        logger.error("can't cancel waiting order {}", executionReport.getClientOrderId());
                    }
                }

            } else {
                if (LOG_LEVEL > LogLevels.ALL_ITERATION_LOG.ordinal()) {
                    logger.warn("received active {} of previous Cf trade => ignore",
                            executionReport.getClientOrderId());
                }
            }
        }

        if (isInactive) {
            if (executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.CompletelyFilled)) {
                tradesInstrument.offer(executionReport.getClientOrderId());
                instrumentAlgorithmManager.setCfTradesReceived(tradesInstrument);
            }

            Map<String, ExecutionReport> instrumentActiveOrders = instrumentAlgorithmManager.getAllActiveOrders();
            instrumentActiveOrders.remove(executionReport.getClientOrderId());
            //just in case
            if (executionReport.getOrigClientOrderId() != null) {
                instrumentActiveOrders.remove(executionReport.getOrigClientOrderId());
            }
            instrumentAlgorithmManager.setAllActiveOrders(instrumentActiveOrders);
            if (LOG_LEVEL > LogLevels.SOME_ITERATION_LOG.ordinal()) {
                logger.debug("ER {} received inactive ", executionReport.getClientOrderId());
            }

        }

        if (isCancelRejected) {
            Map<String, ExecutionReport> instrumentActiveOrders = instrumentAlgorithmManager.getAllActiveOrders();
            if (executionReport.getRejectReason().contains(REJECTION_NOT_FOUND) && instrumentActiveOrders
                    .containsKey(executionReport.getOrigClientOrderId())) {
                //remove it from active
                instrumentActiveOrders.remove(executionReport.getOrigClientOrderId());
                instrumentActiveOrders.remove(executionReport.getClientOrderId());//just in case
                instrumentAlgorithmManager.setAllActiveOrders(instrumentActiveOrders);
            }
            if (LOG_LEVEL > LogLevels.SOME_ITERATION_LOG.ordinal()) {
                logger.debug("ER {} cancel rejected on {} ", executionReport.getClientOrderId(),
                        executionReport.getOrigClientOrderId());
            }

        }

        if (isFilled) {
            if (LOG_LEVEL > LogLevels.SOME_ITERATION_LOG.ordinal()) {
                logger.debug("ER filled {} {}    {}@{} ", executionReport.getClientOrderId(),
                        executionReport.getExecutionReportStatus(), executionReport.getLastQuantity(),
                        executionReport.getPrice());
            }

            Map<Verb, Long> currentLastTradeTimestamp = instrumentAlgorithmManager.getLastTradeTimestamp();
            currentLastTradeTimestamp.put(executionReport.getVerb(), getCurrentTimestamp());
            instrumentAlgorithmManager.setLastTradeTimestamp(currentLastTradeTimestamp);
        }

    }

    private OrderRequest checkOrderRequest(OrderRequest orderRequest) throws LambdaTradingException {
        String instrumentPk = orderRequest.getInstrument();
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrumentPk);

        //Check order request
        if (orderRequest.getClientOrderId() == null) {
            orderRequest.setClientOrderId(generateClientOrderId());
        }

        if (orderRequest.getAlgorithmInfo() == null) {
            orderRequest.setAlgorithmInfo(algorithmInfo);
        }

        if (orderRequest.getOrderRequestAction() == null) {
            throw new LambdaTradingException("OrderRequest without action");
        }

        if (orderRequest.getOrderRequestAction().equals(OrderRequestAction.Send) || orderRequest.getOrderRequestAction()
                .equals(OrderRequestAction.Modify)) {
            if (orderRequest.getOrderType() == null) {
                throw new LambdaTradingException(
                        String.format("%s OrderRequest %s without ordertype", orderRequest.getClientOrderId(),
                                orderRequest.getOrderRequestAction().name()));
            }

            if (orderRequest.getVerb() == null) {
                throw new LambdaTradingException(
                        String.format("OrderRequest %s without verb", orderRequest.getOrderRequestAction().name()));
            }
            if (orderRequest.getOrderType() != null && !orderRequest.getOrderType().equals(OrderType.Market) && (
                    orderRequest.getPrice() == OrderRequest.NOT_SET_PRICE_VALUE)) {
                throw new LambdaTradingException(
                        String.format("%s OrderRequest %s %s without price!", orderRequest.getClientOrderId(),
                                orderRequest.getOrderRequestAction().name(), orderRequest.getOrderType().toString()));
            }
            if (orderRequest.getQuantity() <= 0) {
                throw new LambdaTradingException(String.format("%s OrderRequest  %s without valid quantity %.3f",
                        orderRequest.getClientOrderId(), orderRequest.getOrderRequestAction().name(),
                        orderRequest.getQuantity()));
            }


        }

        boolean needOrigClientOrdId =
                orderRequest.getOrderRequestAction().equals(OrderRequestAction.Modify) || orderRequest
                        .getOrderRequestAction().equals(OrderRequestAction.Cancel);

        if (needOrigClientOrdId && orderRequest.getOrigClientOrderId() == null) {
            String message = String
                    .format("%s is a %s need a OrigClientOrderId !=null in %s", orderRequest.getClientOrderId(),
                            orderRequest.getOrderRequestAction(), algorithmInfo);
            throw new LambdaTradingException(message);
        }

        if (needOrigClientOrdId && orderRequest.getOrigClientOrderId() != null) {
            String origClientOrderId = orderRequest.getOrigClientOrderId();
            Map<String, ExecutionReport> instrumentActiveOrders = instrumentAlgorithmManager.getAllActiveOrders();
            boolean isConfirmed = instrumentActiveOrders.containsKey(origClientOrderId);
            if (!isConfirmed) {
                String message = String
                        .format("%s is a %s need a OrigClientOrderId[%s] active in %s", orderRequest.getClientOrderId(),
                                orderRequest.getOrderRequestAction(), orderRequest.getOrigClientOrderId(),
                                algorithmInfo);
                throw new LambdaTradingException(message);
            }

        }

        if (latencyStatistics != null) {
            latencyStatistics.addOrderRequestLatencyStatistics(algorithmInfo, getCurrentTimestamp(), orderRequest);
        }

        return orderRequest;
    }

    public void sendQuoteRequest(QuoteRequest quoteRequest) throws LambdaTradingException {
        if (quoteRequest.getQuoteRequestAction().equals(QuoteRequestAction.On) && !getAlgorithmState()
                .equals(AlgorithmState.STARTED)) {
            throw new LambdaTradingException("can't quote with algo not started");
        }
        QuoteManager quoteManager = getQuoteManager(quoteRequest.getInstrument().getPrimaryKey());
        quoteRequest.setBidPrice(quoteRequest.getInstrument().roundPrice(quoteRequest.getBidPrice()));
        quoteRequest.setAskPrice(quoteRequest.getInstrument().roundPrice(quoteRequest.getAskPrice()));
        //TODO DELETE
//        if (LOG_LEVEL > LogLevels.SOME_ITERATION_LOG.ordinal()) {
//            double bestBid = getLastDepth(quoteRequest.getInstrument()).getBestBid();
//            double bestAsk = getLastDepth(quoteRequest.getInstrument()).getBestAsk();
//            logger.info("[{} bid:{} ask:{}] send quote -> {} ", getCurrentTime(), bestBid, bestAsk, quoteRequest.toString());
//        }

        quoteManager.quoteRequest(quoteRequest);
    }

    private void addStatistics(String topic) {
        if (this.statistics != null) {
            this.statistics.addStatistics(topic);
        }
    }


    public static final long RATE_LIMIT_BACKOFF_MS = 2_000;
    private static final java.util.regex.Pattern RATE_LIMIT_REJECTION = java.util.regex.Pattern.compile(
            "\\b429\\b|too many requests|rate ?limit|apiLimitExceeded", java.util.regex.Pattern.CASE_INSENSITIVE);

    public static boolean isRateLimitRejection(String rejectReason) {
        return rejectReason != null && RATE_LIMIT_REJECTION.matcher(rejectReason).find();
    }

    protected void retryExecutionReportRejected(ExecutionReport executionReport, long delayMs) {
        boolean isRejected = executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.Rejected);
        if (isRejected) {
            logger.info("ER rej received {}", executionReport.getRejectReason());
            // retry last action in another thread
            String instrumentPk = executionReport.getInstrument();
            InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrumentPk);
            Map<String, OrderRequest> instrumentSendOrders = instrumentAlgorithmManager.getAllRequestOrders();
            OrderRequest orderRequest = instrumentSendOrders.get(executionReport.getClientOrderId());
            //null pointer!!!!
            if (orderRequest != null) {
                orderRequest.setClientOrderId(generateClientOrderId());

                Runnable methodRun = new Runnable() {

                    @Override
                    public void run() {
                        try {
                            sendOrderRequest(orderRequest);
                        } catch (LambdaTradingException e) {
                            e.printStackTrace();
                            logger.error("error retrying to send {}", orderRequest, e);
                        }
                    }
                };

                long pauseMs = isRateLimitRejection(executionReport.getRejectReason())
                        ? Math.max(delayMs, RATE_LIMIT_BACKOFF_MS)
                        : delayMs;
                ThreadUtils.schedule("retry_rejected", methodRun, pauseMs);
            } else {
                System.err.println(Configuration.formatLog("{} not found to retry!   instrument orders map of size {}",
                        executionReport.getClientOrderId(), instrumentSendOrders.size()));
                logger.warn("{} not found to retry!   instrument orders map of size {}",
                        executionReport.getClientOrderId(), instrumentSendOrders.size());
            }
        }
    }

    public OrderRequest getOrderRequestHistorical(String clientOrderId) {
        return historicalOrdersRequestSent.get(clientOrderId);
    }

    private void checkMinOrderValue(OrderRequest orderRequest, Instrument instrument) throws LambdaTradingException {
        OrderRequestAction action = orderRequest.getOrderRequestAction();
        if (!OrderRequestAction.Send.equals(action) && !OrderRequestAction.Modify.equals(action)) {
            return;
        }
        double price = orderRequest.getPrice();
        if (price == OrderRequest.NOT_SET_PRICE_VALUE) {
            Depth depth = getLastDepth(instrument);
            // market order without a known reference price can't be checked
            if (depth == null) {
                return;
            }
            price = depth.getMidPrice();
        }
        double value = price * orderRequest.getQuantity() * instrument.getQuantityMultiplier();
        if (Double.isNaN(value) || value < instrument.getMinOrderValue()) {
            throw new LambdaTradingException(String.format(
                    "%s OrderRequest %s %s value %.6f %s (price %.8f * qty %.8f) is below minimum order value %.4f",
                    orderRequest.getClientOrderId(), action.name(), instrument.getPrimaryKey(), value,
                    instrument.getCurrency(), price, orderRequest.getQuantity(), instrument.getMinOrderValue()));
        }
    }

    public void sendOrderRequest(OrderRequest orderRequest) throws LambdaTradingException {
        if (!algorithmState.equals(AlgorithmState.STARTED) && !orderRequest.getOrderRequestAction()
                .equals(OrderRequestAction.Cancel)) {
            //cancel can be sent_
            throw new LambdaTradingException(
                    "can't send new/modify order with algo " + this.algorithmInfo + " not started");
        }

        String instrumentPk = orderRequest.getInstrument();
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrumentPk);

        orderRequest = checkOrderRequest(orderRequest);
        orderRequest.setTimestampCreation(getCurrentTimestamp());

        //updating the OrderRequestMap before sending
        Instrument instrumentOrder = instrumentAlgorithmManager.getInstrument();
        checkMinOrderValue(orderRequest, instrumentOrder);
        if (orderRequest.getPrice() != OrderRequest.NOT_SET_PRICE_VALUE) {
            //round price
            orderRequest.setPrice(instrumentOrder.roundPrice(orderRequest.getPrice()));
        }

        Map<String, OrderRequest> instrumentSendOrders = instrumentAlgorithmManager.getAllRequestOrders();
        //		if(pendingToRemoveClientOrderId.contains(orderRequest.getClientOrderId())){
        //			pendingToRemoveClientOrderId.remove(orderRequest.getClientOrderId());
        //		}else {
        instrumentSendOrders.put(orderRequest.getClientOrderId(), orderRequest);
        setAllRequestOrders(instrumentOrder, instrumentSendOrders);
        //		}

        historicalOrdersRequestSent.put(orderRequest.getClientOrderId(), orderRequest);
        liveClientOrderIds.add(orderRequest.getClientOrderId());
        if (latencyStatistics != null) {
            try {
                String keyStatistic = Configuration.formatLog("{} {}", orderRequest.getOrderRequestAction().name(), orderRequest.getOrderType().name());
                latencyStatistics.startKeyStatistics(keyStatistic, orderRequest.getClientOrderId(), orderRequest.getTimestampCreation());
            } catch (Exception e) {
                logger.error("error starting latency statistics", e);
            }
        }
        if (slippageStatistics != null && orderRequest.getOrderType().equals(OrderType.Market)) {
            try {
                String instrument = orderRequest.getInstrument();
                Instrument instrument1 = Instrument.getInstrument(instrument);
                Verb sideToGet = orderRequest.getVerb();
                double marketPrice = getLastDepth(instrument1).getMidPrice();
                if (sideToGet.equals(Verb.Buy)) {
                    marketPrice = getLastDepth(instrument1).getBestAsk();
                }
                if (sideToGet.equals(Verb.Sell)) {
                    marketPrice = getLastDepth(instrument1).getBestBid();
                }
                slippageStatistics.registerPriceSent(sideToGet, instrument1, orderRequest.getClientOrderId(), marketPrice);
            } catch (Exception e) {
                logger.error("error registering slippage", e);
            }
        }

        this.algorithmConnectorConfiguration.getTradingEngineConnector().orderRequest(orderRequest);

        addStatistics("orderRequest." + orderRequest.getOrderRequestAction().name() + "." + orderRequest.getInstrument() + " " + SEND_STATS);
        algorithmNotifier.notifyObserversOnOrderRequest(orderRequest);
    }

    protected long generateRandomSeed() {
        return System.currentTimeMillis() + (RANDOM_GENERATOR).nextLong();
    }

    public void onCandleUpdate(Candle candle) {
        long timestamp = candle.getTimestamp();
        if (timestamp != 0 && isBacktest) {
            timeService.setCurrentTimestamp(timestamp);
        }
        addStatistics(RECEIVE_STATS + " candle." + candle.getCandleType().name() + "." + candle.getInstrumentPk());
    }

    private boolean depthTimestampAlreadyProccess(Depth depth) {
        long timestamp = depth.getTimestamp();
        if (isBacktest && instrumentToManager != null && instrumentToManager.containsKey(depth.getInstrument())) {
            InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(depth.getInstrument());
            Depth lastDepth = instrumentAlgorithmManager.getLastDepth();
            if (lastDepth == null) {
                return false;
            }
            long lastDepthTimestamp = lastDepth.getTimestamp();
            if (timestamp <= lastDepthTimestamp) {
                //avoid self updates from orderbook with same timestamp
                return true;
            }
        }
        return false;
    }

    /**
     * Returns true if {@code instrumentPk} is one of the instruments this algorithm instance
     * actually cares about (its own instrument plus any hedge/universe instruments).
     * When {@link #instruments} is empty (not yet populated / algorithm that doesn't declare
     * its universe) every instrument is accepted, preserving previous behaviour.
     * <p>
     * This check exists because {@link com.lambda.investing.market_data_connector.MarketDataProvider}
     * implementations (e.g. the shared {@code ZeroMqMarketDataConnector} singleton used by
     * {@link MultiAlgorithm}) broadcast every depth/trade to every registered listener regardless
     * of instrument, so without this guard every algorithm instance would process (and count
     * statistics for) market data belonging to OTHER algorithms' instruments.
     */
    protected boolean isMyInstrument(String instrumentPk) {
        if (instruments == null || instruments.isEmpty()) {
            return true;
        }
        for (Instrument owned : instruments) {
            if (owned != null && owned.getPrimaryKey().equals(instrumentPk)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rate-limited (every {@link #portfolioSnapshotBroadcastIntervalMs}) re-broadcast of the current
     * {@link PortfolioManager#getPortfolioSnapshot()} to all registered {@link AlgorithmObserver}s, called from
     * the depth-update hot path right after {@link PortfolioManager#updateDepth(Depth)} so mark-to-market
     * {@code unrealizedPnl}/{@code totalPnl} keep flowing to live consumers (e.g. the web dashboard's
     * instrument cards) as the market moves, not just on the next trade.
     */
    private void maybeBroadcastPortfolioSnapshot() {
        long now = System.currentTimeMillis();
        if (now - lastPortfolioSnapshotBroadcastTs < portfolioSnapshotBroadcastIntervalMs) {
            return;
        }
        lastPortfolioSnapshotBroadcastTs = now;
        algorithmNotifier.notifyObserversOnUpdatePortfolioSnapshot(portfolioManager.getPortfolioSnapshot());
    }

    @Override
    public boolean onDepthUpdate(Depth depth) {
        if (!isMyInstrument(depth.getInstrument())) {
            //not my instrument: shared/broadcast market data provider, ignore silently
            return false;
        }
        long depthTimestamp = depth.getTimestamp();
        try {
            if (depthTimestampAlreadyProccess(depth)) {
                //avoid self updates from orderbook with same depthTimestamp
                return false;
            }

            depth.setTimestampStrategy(System.currentTimeMillis());
            try {
                portfolioManager.updateDepth(depth);//update before remove me
                maybeBroadcastPortfolioSnapshot();
                candleFromTickUpdater.onDepthUpdate(depth);//can be some logic , better to update portfolio first -> taker logic
            } catch (IndexOutOfBoundsException e) {
                //no one of the sides
            }
            if (depthTimestamp != 0 && isBacktest) {
                timeService.setCurrentTimestamp(depthTimestamp);
            }
            if (!isBacktest) {
                timeService.setCurrentTimestamp(new Date().getTime());
            }

            if (latencyStatistics != null) {
                latencyStatistics.addDepthLatencyStatistics(algorithmInfo, getCurrentTimestamp(), depth);
            }

            //check depth
        } catch (Exception e) {
            logger.warn("error capture onDepthUpdate on algorithm {} ", this.algorithmInfo, e);
        }
        depth = removeMe(depth);
        checkDepth(depth);
        //check depth is different than before depth
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(depth.getInstrument());
        Depth lastDepth = instrumentAlgorithmManager.getLastDepth();
        if (lastDepth != null && lastDepth.equalsContent(depth)) {
            //avoid double counting
            return false;
        }

        //update cache
        algorithmNotifier.notifyObserversOnUpdateDepth(depth);//to stateManager - to state

        if (!checkOperationalTime()) {
            return false;
        }


        instrumentAlgorithmManager.setLastDepth(depth);
        addStatistics(RECEIVE_STATS + " depth." + depth.getInstrument());
        depthReceived.incrementAndGet();

        hedgeManager.onDepthUpdate(depth);
        return true;
    }


    private Depth removeMe(Depth depth) {

        String instrumentPk = depth.getInstrument();
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrumentPk);
        Map<String, ExecutionReport> activeOrdersByClordID = instrumentAlgorithmManager.getAllActiveOrders();
        if (activeOrdersByClordID == null || activeOrdersByClordID.size() == 0) {
            return depth;
        }
        try {
            Depth output = (Depth) depth.clone();
            for (ExecutionReport executionReport : activeOrdersByClordID.values()) {
                double price = executionReport.getPrice();
                double quantity = executionReport.getQuantity();
                Verb verb = executionReport.getVerb();
                //if verb is Buy remove that price from the depth in the bid side
                output.removeOrder(price, quantity, verb, getAlgorithmInfo());
            }
            output.cleanNullLevels();
            return output;

        } catch (CloneNotSupportedException e) {
            logger.error("error cloning depth", e);
            return depth;
        }
    }

    private void checkDepth(Depth depth) {
        if (depth.isDepthFilled() && depth.getBestAsk() < depth.getBestBid()) {
            logger.warn("ask {} is lower than bid {}", depth.getBestAsk(), depth.getBestBid());
        }
    }


    @Override
    public boolean onTradeUpdate(Trade trade) {
        if (!isMyInstrument(trade.getInstrument())) {
            //not my instrument: shared/broadcast market data provider, ignore silently
            return false;
        }
        long timestamp = trade.getTimestamp();
        trade.setTimestampStrategy(System.currentTimeMillis());

        candleFromTickUpdater.onTradeUpdate(trade);
        if (timestamp != 0 && isBacktest) {
            timeService.setCurrentTimestamp(timestamp);
        }
        if (!isBacktest) {
            timeService.setCurrentTimestamp(new Date().getTime());
        }
        if (!checkOperationalTime()) {
            return false;
        }

        if (isMyLastTrade(trade)) {
            return false;
        }

        if (latencyStatistics != null) {
            latencyStatistics.addTradeLatencyStatistics(algorithmInfo, getCurrentTimestamp(), trade);
        }

        //update cache
        InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(trade.getInstrument());
        instrumentAlgorithmManager.setLastTrade(trade);


        addStatistics(RECEIVE_STATS + " trade." + trade.getInstrument());
        tradeReceived.incrementAndGet();
        algorithmNotifier.notifyObserversOnUpdateTrade(trade);
        hedgeManager.onTradeUpdate(trade);
        return true;
    }

    @Override
    public boolean onRequestForQuote(RequestForQuote requestForQuote) {
        if (requestForQuote == null) {
            return false;
        }
        RequestForQuoteInstrument requestInstrument = requestForQuote.getRequestForQuoteInstrument();
        if (requestInstrument != null && requestInstrument.getInstrument() != null
                && !isMyInstrument(requestInstrument.getInstrument())) {
            return false;
        }
        if (requestForQuote.getTimestamp() != 0 && isBacktest) {
            timeService.setCurrentTimestamp(requestForQuote.getTimestamp());
        }
        addStatistics(RECEIVE_STATS + " request_for_quote." + requestForQuote.getRfqId());
        algorithmNotifier.notifyObserversOnRequestForQuote(requestForQuote);
        return true;
    }

    @Override
    public boolean onRequestForQuoteResponse(RequestForQuoteReport requestForQuoteReport) {
        if (requestForQuoteReport == null) {
            return false;
        }
        if (requestForQuoteReport.getInstrument() != null
                && !isMyInstrument(requestForQuoteReport.getInstrument())) {
            return false;
        }
        if (requestForQuoteReport.getTimestamp() != 0 && isBacktest) {
            timeService.setCurrentTimestamp(requestForQuoteReport.getTimestamp());
        }
        addStatistics(RECEIVE_STATS + " request_for_quote_report." + requestForQuoteReport.getRfqId());
        algorithmNotifier.notifyObserversOnRequestForQuoteResponse(requestForQuoteReport);
        return true;
    }

    public boolean respondToRequestForQuote(RequestForQuote requestForQuote, RequestForQuoteResponse.Status status,
                                            boolean autoReply, double price, String message) {
        if (requestForQuote == null || requestForQuote.getRfqId() == null
                || requestForQuote.getRfqId().isBlank() || status == null) {
            return false;
        }
        RequestForQuoteInstrument requestInstrument = requestForQuote.getRequestForQuoteInstrument();
        String instrument = requestInstrument == null ? null : requestInstrument.getInstrument();
        RequestForQuoteResponse response = new RequestForQuoteResponse(requestForQuote.getRfqId(), instrument,
                algorithmInfo, status, autoReply, price, message, getCurrentTimestamp());
        boolean sent = algorithmConnectorConfiguration.getTradingEngineConnector().requestForQuoteResponse(response);
        algorithmNotifier.notifyObserversOnRequestForQuoteResponse(response);
        algorithmNotifier.notifyObserversOnUpdateMessage("RFQ " + status,
                requestForQuote.getRfqId() + (message == null || message.isBlank() ? "" : ": " + message));
        return sent;
    }

    private boolean isMyLastTrade(Trade trade) {
        for (ExecutionReport executionReport : erTradesProcessed) {
            //first is the last one
            boolean sameInstrument = executionReport.getInstrument().equals(trade.getInstrument());
            boolean samePrice = executionReport.getPrice() == trade.getPrice();
            boolean sameQuantity = executionReport.getLastQuantity() == trade.getQuantity();
            boolean sameTrade = sameInstrument && samePrice && sameQuantity;
            if (sameTrade) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean onCommandUpdate(Command command) {
        //Command received from backtest
        boolean isNotStop = !command.getMessage().equalsIgnoreCase(Command.ClassMessage.stop.name());
        boolean isStart = command.getMessage().equalsIgnoreCase(Command.ClassMessage.start.name());
        long timestamp = command.getTimestamp();
        if (isVerbose())
            logger.info("[{}] command received {} with timestamp {}[{}]  ", getCurrentTime(), command.getMessage(), new Date(timestamp), timestamp);
        if (timestamp != 0 && isBacktest && isStart) {
            timeService.reset();
            timeService.setCurrentTimestamp(timestamp);
            if (isVerbose())
                logger.info("Start backtest set timestamp to {} -> {}", new Date(timestamp), getCurrentTime());

            for (QuoteManager quoteManager : instrumentQuoteManagerMap.values()) {
                quoteManager.reset();
            }

        }

        if (!isBacktest) {
            timeService.setCurrentTimestamp(new Date().getTime());
        }


        if (command.getMessage().equalsIgnoreCase(Command.ClassMessage.stop.name())) {
            stop();
        }

        if (command.getMessage().equalsIgnoreCase(Command.ClassMessage.finishedBacktest.name())) {
            onFinishedBacktest();
        }

        if (command.getMessage().equalsIgnoreCase(Command.ClassMessage.start.name())) {
            start();
        }

        addStatistics(RECEIVE_STATS + " command." + command.getMessage());

        return true;
    }

    private void plotBacktestResults() {
        try {
            for (InstrumentAlgorithmManager instrumentAlgorithmManager : instrumentToManager.values()) {
                Instrument instrument = instrumentAlgorithmManager.getInstrument();
                portfolioManager.plotHistorical(instrument);
            }
        } catch (Exception e) {
            logger.error("can't plot historical ", e);
        }
    }

    private void saveBacktestTrades() {
        String basePath = BASE_PATH_OUTPUT + File.separator + "trades_table_" + algorithmInfo;
        logger.info("{} saving {} trades in {}_(instrument_pk).csv", getCurrentTime(), portfolioManager.numberOfTrades, basePath);

        portfolioManager.getTradesTableAndSave(basePath);
        logger.info("{} saved in {}_(instrument_pk).csv", getCurrentTime(), basePath);
    }

    protected void printSummaryResults() {
        double totalPnl = 0.0;
        double realizedPnl = 0.0;
        double unrealizedPnl = 0.0;

        double totalFees = 0.0;
        double realizedFees = 0.0;
        double unrealizedFees = 0.0;
        int totalTrades = 0;
        int totalAggTrades = 0;
        Set<Instrument> instruments = getInstruments();

        for (Instrument instrument : instruments) {
            String output = (portfolioManager.summary(instrument));
            if (instruments.size() == 1) {
                if (summaryResultsAppend != null && !summaryResultsAppend.isEmpty()) {
                    output += "\n\t" + summaryResultsAppend;
                }
            }

            System.out.println(Configuration.formatLog("{}", instrument.getPrimaryKey()));
            System.out.println(output);
            logger.info("{}\n{}", instrument.getPrimaryKey(), output);

            PnlSnapshot pnlSnapshot = portfolioManager.getLastPnlSnapshot(instrument.getPrimaryKey());
            if (pnlSnapshot != null) {
                totalPnl += pnlSnapshot.getTotalPnl();
                realizedPnl += pnlSnapshot.getRealizedPnl();
                unrealizedPnl += pnlSnapshot.getUnrealizedPnl();
                totalFees += pnlSnapshot.totalFees;
                realizedFees += pnlSnapshot.realizedFees;
                unrealizedFees += pnlSnapshot.unrealizedFees;
                totalTrades += pnlSnapshot.getNumberOfTrades().get();
                totalAggTrades += pnlSnapshot.getNumberOfAggressorTrades().get();
            } else {
                logger.warn("pnlSnapshot is null for {}", instrument.getPrimaryKey());
                System.out.println("pnlSnapshot is null for " + instrument.getPrimaryKey());
            }
        }
        if (instruments.size() > 1) {
            String header = Configuration.formatLog("\n********\nTOTAL: {} instruments\n********", instruments.size());

            String body = String
                    .format("\ttrades:%d (agg:%d)  totalPnl:%.3f totalFees:%.3f\n\trealizedPnl:%.3f  realizedFees:%.3f \n\tunrealizedPnl:%.3f  unrealizedFees:%.3f ",
                            totalTrades, totalAggTrades, totalPnl,
                            totalFees, realizedPnl, realizedFees,
                            unrealizedPnl, unrealizedFees);

            if (summaryResultsAppend != null && !summaryResultsAppend.isEmpty()) {
                body += "\n\t" + summaryResultsAppend;
            }

            logger.info(header);
            logger.info(body);

            System.out.println(header);
            System.out.println(body);


        }
    }

    public Set<Instrument> getInstruments() {
        return instruments;
    }


    public boolean containsOrder(String clientOrderId) {

        // Check if this algorithm instance sent the order (either the original or a modification)
        return historicalOrdersRequestSent.containsKey(clientOrderId);
    }

    public boolean containsInstrumentOrder(String instrumentPk, String clientOrderId) {

        // Check if this algorithm instance sent the order (either the original or a modification)
        boolean isMyOrder = historicalOrdersRequestSent.containsKey(clientOrderId)
                || (clientOrderId != null && liveClientOrderIds.contains(clientOrderId));
        if (!isMyOrder && instrumentToManager != null) {
            try {
                InstrumentAlgorithmManager instrumentAlgorithmManager = getInstrumentManager(instrumentPk);
                Map<String, OrderRequest> instrumentSendOrders = instrumentAlgorithmManager.getAllRequestOrders();
                isMyOrder = instrumentSendOrders.containsKey(clientOrderId);
            } catch (Exception e) {
                // Instrument manager may not exist, that's ok
            }
        }

        return isMyOrder;
    }


    private void releaseLiveOrderIds(ExecutionReport executionReport) {
        String orig = executionReport.getOrigClientOrderId();
        ExecutionReportStatus status = executionReport.getExecutionReportStatus();
        if (status == ExecutionReportStatus.Rejected || status == ExecutionReportStatus.CancelRejected) {
            // A rejected replace/cancel leaves the original order alive; only the request id dies
            liveClientOrderIds.remove(executionReport.getClientOrderId());
        } else if (ExecutionReport.isRemovedStatus(executionReport)) {
            liveClientOrderIds.remove(executionReport.getClientOrderId());
            if (orig != null) {
                liveClientOrderIds.remove(orig);
            }
        } else if (ExecutionReport.isLiveStatus(executionReport) && orig != null) {
            //the modification replaced the original order
            liveClientOrderIds.remove(orig);
        }
    }

    private boolean containsExecutionReport(ExecutionReport executionReport) {
        String clientOrderId = executionReport.getClientOrderId();
        String origClientOrderId = executionReport.getOrigClientOrderId();
        String instrumentPk = executionReport.getInstrument();

        // Check if this algorithm instance sent the order (either the original or a modification)
        boolean isMyOrder = containsInstrumentOrder(instrumentPk, clientOrderId);

        // Also check if the original order was sent by this algorithm instance
        if (!isMyOrder && origClientOrderId != null) {
            isMyOrder = containsInstrumentOrder(instrumentPk, origClientOrderId);
        }

        return isMyOrder;
    }


    /**
     * Has to be called by the algo extending
     *
     * @param executionReport
     */
    @Override
    public boolean onExecutionReportUpdate(ExecutionReport executionReport) {
        synchronized (EXECUTION_REPORT_LOCK) {
            if (!executionReport.getAlgorithmInfo().equalsIgnoreCase(getAlgorithmInfo())) {
                //is not mine
                return true;
            }

            // In a MultiAlgorithm setup with multiple instances sharing the same algorithmInfo,
            // each instance receives ALL ExecutionReports for that algorithmInfo.
            // We must verify this specific instance actually sent the order to avoid duplicate
            // processing and observer notifications.
            if (!containsExecutionReport(executionReport)) {
                // This ExecutionReport is not for an order sent by this algorithm instance
                logger.warn("Ignoring ExecutionReport {} {} for order {} (orig {}) not sent by this algorithm instance", executionReport.getExecutionReportStatus(), executionReport.getInstrument(), executionReport.getClientOrderId(), executionReport.getOrigClientOrderId());
                return true;
            }

            releaseLiveOrderIds(executionReport);
            executionReport.setTimestampStrategy(System.currentTimeMillis());

            boolean hasPriority = executionReportManager.isNewStatus(executionReport);
            if (!hasPriority) {
                //already processed
                return false;
            }

            // Bookkeeping failures must not skip the observer notification below, otherwise a filled
            // order stays "live" in the web frontend forever.
            try {
            if (latencyStatistics != null) {
                latencyStatistics.addExecutionReportLatencyStatistics(algorithmInfo, getCurrentTimestamp(), executionReport);
            }

            updateAllActiveOrders(executionReport);

            boolean isTrade = ExecutionReport.isTradeStatus(executionReport);
            if (isTrade) {
                boolean isCompletelyFilled = executionReport.getExecutionReportStatus().equals(ExecutionReportStatus.CompletelyFilled);
                if (isCompletelyFilled) {
                    // dedupe BEFORE addTrade: a duplicated CF would otherwise double count position/pnl
                    if (cfTradesProcessed.contains(executionReport.getClientOrderId())) {
                        logger.warn("[{}] duplicated CompletelyFilled {} {} ignored", algorithmInfo,
                                executionReport.getInstrument(), executionReport.getClientOrderId());
                        return false;
                    }
                    cfTradesProcessed.offer(executionReport.getClientOrderId());
                }
                portfolioManager.addTrade(executionReport);//update position

                if (slippageStatistics != null) {
                    slippageStatistics.registerPriceExecuted(executionReport.getClientOrderId(), executionReport.getPrice());
                }

                erTradesProcessed.offer(executionReport);

                addToPersist(executionReport);
                if (isCompletelyFilled) {
                    clientOrderIdLastCompletelyFillReceived.put(executionReport.getClientOrderId(), executionReport);
                }
            }

            if (algoQuotesEnabled) {
                getQuoteManager(executionReport.getInstrument()).onExecutionReportUpdate(executionReport);
                addStatistics(RECEIVE_STATS + " executionReport." + executionReport.getExecutionReportStatus().name() + "." + executionReport.getInstrument());
            }

            } catch (RuntimeException e) {
                logger.error("[{}] error processing ExecutionReport {} {} (observers still notified)", algorithmInfo,
                        executionReport.getClientOrderId(), executionReport.getExecutionReportStatus(), e);
            }

            algorithmNotifier.notifyObserversOnExecutionReportUpdate(executionReport);

            hedgeManager.onExecutionReportUpdate(executionReport);
            sendTradePushMessage(executionReport);
            return true;
        }

    }

    protected void sendTradePushMessage(ExecutionReport executionReport) {
        if (!ExecutionReport.isTradeStatus(executionReport)) {
            return;
        }
        if (!sendTradePushMessage) {
            return;
        }

        String title = Configuration.formatLog("{} {} {}@{}", executionReport.getVerb(), executionReport.getInstrument(), executionReport.getLastQuantity(), executionReport.getPrice());
        String message = Configuration.formatLog("{}", executionReport.getAlgorithmInfo());
        try {
            sendPushNotificationMessage(title, message);
            logger.info("Push trade notification sent: {} {}", title, message);
        } catch (Exception e) {
            logger.error("Error sending push trade notification: {}", e.getMessage());
        }
    }


    protected double getPosition(Instrument instrument) {
        return portfolioManager.getPosition(instrument.getPrimaryKey());
    }

    public OrderRequest createMarketOrderRequest(Instrument instrument, Verb verb, double quantity) {
        ///controled market request
        String newClientOrderId = this.generateClientOrderId();
        OrderRequest output = new OrderRequest();
        output.setAlgorithmInfo(algorithmInfo);
        output.setInstrument(instrument.getPrimaryKey());
        output.setVerb(verb);
        output.setOrderRequestAction(OrderRequestAction.Send);
        output.setClientOrderId(newClientOrderId);
        output.setQuantity(quantity);
        Depth lastDepth = getLastDepth(instrument);
        double worstPrice = verb == Verb.Buy ? lastDepth.getWorstAsk() : lastDepth.getWorstBid();
        double maxVolume = verb == Verb.Buy ? lastDepth.getAskVolume() : lastDepth.getBidVolume();
        if (quantity > maxVolume) {
            logger.error("[{}] Market order requested quantity {} > max volume {} for {} => set worst price {}", getCurrentTime(), quantity, maxVolume, instrument.getPrimaryKey(), worstPrice);
            output.setPrice(worstPrice);
        } else {
            output.setPrice(OrderRequest.NOT_SET_PRICE_VALUE);
        }
        //		if (verb.equals(Verb.Sell)){
        //			output.setPrice(lastDepth.getBestBid()-lastDepth.getSpread());
        //		}
        //		if (verb.equals(Verb.Buy)){
        //			output.setPrice(lastDepth.getBestAsk()+lastDepth.getSpread());
        //		}

        output.setTimestampCreation(getCurrentTimestamp());
        output.setOrderType(OrderType.Market);//limit for quoting
        output.setMarketOrderType(MarketOrderType.FAS);//default FAS

        return output;
    }

    protected OrderRequest createLimitOrderRequest(Instrument instrument, Verb verb, double price, double quantity) {
        String newClientOrderId = generateClientOrderId();
        OrderRequest output = new OrderRequest();
        output.setAlgorithmInfo(algorithmInfo);
        output.setInstrument(instrument.getPrimaryKey());
        output.setVerb(verb);
        output.setOrderRequestAction(OrderRequestAction.Send);
        output.setClientOrderId(newClientOrderId);
        output.setQuantity(quantity);
        output.setPrice(price);

        output.setTimestampCreation(getCurrentTimestamp());

        output.setOrderType(OrderType.Limit);//limit for quoting
        output.setMarketOrderType(MarketOrderType.FAS);//default FAS

        return output;
    }

    protected void addToPersist(ExecutionReport executionReport) {
        algorithmNotifier.notifyObserversOnUpdatePortfolioSnapshot(portfolioManager.getPortfolioSnapshot());
        if (!isBacktest) {
            printRowTrade(executionReport);
            //			System.out.println(
            //					String.format("%s   %.4f@%.4f  ->\n %s", executionReport.getVerb(), executionReport.getQuantity(),
            //							executionReport.getPrice(), executionReport));
            //			plotResultsTrade();
        }
    }

    protected void printRowTrade(ExecutionReport executionReport) {

        for (String instrumentPk : instrumentToManager.keySet()) {
            PnlSnapshot pnlSnapshot = portfolioManager.getLastPnlSnapshot(instrumentPk);
            if (pnlSnapshot == null || pnlSnapshot.numberOfTrades.get() == 0) {
                continue;
            }
            String output = String
                    .format("\r %s  trades:%d (agg:%d) position:%.3f totalPnl:%.3f realizedPnl:%.3f unrealizedPnl:%.3f  ",
                            instrumentPk, pnlSnapshot.numberOfTrades.get(), pnlSnapshot.getNumberOfAggressorTrades().get(), pnlSnapshot.netPosition,
                            pnlSnapshot.totalPnl, pnlSnapshot.realizedPnl, pnlSnapshot.unrealizedPnl);
            if (isBacktest) {
                System.out.print(output);
            } else {
                System.out.println(output);
            }

        }
    }

    private void setTimeLive() {
        if (!isBacktest) {
            long currentTime = System.currentTimeMillis();
            timeService.setCurrentTimestamp(currentTime);
        }
    }
    public Date getCurrentTime() {
        setTimeLive();
        return timeService.getCurrentTime();
    }

    public String getCurrentDayStr() {
        return Configuration.getDateFormat(getCurrentTime());
    }

    public long getCurrentTimestamp() {
        setTimeLive();
        return timeService.getCurrentTimestamp();
    }

    protected int getCurrentTimeHour() {
        setTimeLive();
        return timeService.getCurrentTimeHour();
    }

    protected int getCurrentTimeDay() {
        setTimeLive();
        return timeService.getCurrentTimeDay();
    }

    protected int getCurrentTimeMinute() {
        setTimeLive();
        return timeService.getCurrentTimeMinute();
    }

    public boolean onPosition(Map<String, Double> positions) {
        //managers are created lazily: at init() only getInstruments() knows what we trade
        Set<String> instrumentPks = new HashSet<>(instrumentToManager.keySet());
        Set<Instrument> ownInstruments = getInstruments();
        if (ownInstruments != null) {
            ownInstruments.forEach(ownInstrument -> instrumentPks.add(ownInstrument.getPrimaryKey()));
        }
        for (String instrumentPK : instrumentPks) {
            Instrument instrument = Instrument.getInstrument(instrumentPK);
            if (instrument == null) {
                logger.warn("received position of instrumentPK not found {}", instrumentPK);
                continue;
            }

            double position = positions.getOrDefault(instrumentPK, 0.0);
//            if (!isBacktest && Math.abs(position) > 1e-6) {
//                logger.info("onPosition {} = {}", instrumentPK, position);
//                System.out.println(Configuration.formatLog("onPosition {} = {}", instrumentPK, position));
//            }

            PnlSnapshot pnlSnapshot = portfolioManager.getLastPnlSnapshot(instrumentPK);
            if (pnlSnapshot == null) {
                if (Math.abs(position) > 1e-6) {
                    logger.info("onPosition initial position {} = {}", instrumentPK, position);
                    portfolioManager.setInitialPosition(instrumentPK, position);
                    algorithmNotifier.notifyObserversOnUpdatePortfolioSnapshot(portfolioManager.getPortfolioSnapshot());
                }
            } else if (Math.abs(pnlSnapshot.netPosition - position) > 1e-6) {
                String messagePrint = Configuration.formatLog("onPosition {} = {} but pnlSnapshot.netPosition={} -> update it", instrumentPK, position, pnlSnapshot.netPosition);
                logger.warn(messagePrint);
                System.out.println("WARNING: " + messagePrint);
                pnlSnapshot.setExternalPosition(position);
                algorithmNotifier.notifyObserversOnUpdatePortfolioSnapshot(portfolioManager.getPortfolioSnapshot());
            }
        }

        synchronized (lockLatchPosition) {
            if (lastPositionUpdateCountDown != null) {
                lastPositionUpdateCountDown.countDown();
            }
        }

        return true;
    }

    protected void requestUpdatePosition(boolean synchronous) {
        if (isBacktest) {
            return;
        }
        if (synchronous) {
            synchronized (lockLatchPosition) {
                if (lastPositionUpdateCountDown == null || lastPositionUpdateCountDown.getCount() == 0) {
                    lastPositionUpdateCountDown = new CountDownLatch(1);
                }
            }
        }
        requestInfo(algorithmInfo + "." + REQUESTED_POSITION_INFO);

        if (synchronous) {
            try {
                boolean answered = lastPositionUpdateCountDown.await(requestPositionTimeoutSeconds, TimeUnit.SECONDS);
                if (!answered) {
                    System.err.println(Configuration.formatLog("[{}] timed out after {}s waiting for {} answer -> proceeding with last-known position",
                            algorithmInfo, requestPositionTimeoutSeconds, REQUESTED_POSITION_INFO));
                    logger.warn("[{}] timed out after {}s waiting for {} answer -> proceeding with last-known position",
                            algorithmInfo, requestPositionTimeoutSeconds, REQUESTED_POSITION_INFO);
                }
                if (!isPaper && !initialPositionLogged && lastReceivedPositions != null) {
                    String initialPositionLog = Configuration.formatLog("[{}] initial position received: {}",
                            algorithmInfo, positionsToLog(lastReceivedPositions));
                    logger.info(initialPositionLog);
                    System.out.println(initialPositionLog);
                    initialPositionLogged = true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

    }

    /**
     * Positions of the instrumentPks parameter, or all of them when it is not set.
     */
    private Map<String, Double> positionsToLog(Map<String, Double> positions) {
        Map<String, Double> output = new TreeMap<>(positions);
        if (instrumentPks != null && instrumentPks.length > 0) {
            output.keySet().retainAll(Arrays.asList(instrumentPks));
        }
        return output;
    }

    @Override
    public boolean onInfoUpdate(String header, Object message) {
        if (header.startsWith(REQUESTED_POSITION_INFO)) {
            if (message != null && message.toString().isEmpty()) {
                return true;
            }
            Map<?, ?> rawPositions = fromJsonString(fromObject(message, String.class), Map.class);
            Map<String, Double> positions = new HashMap<>();
            for (Map.Entry<?, ?> entry : rawPositions.entrySet()) {
                // FastJSON deserializes numbers as BigDecimal when target type is raw Map;
                // use Number.doubleValue() to safely handle both BigDecimal and Double.
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                positions.put((String) entry.getKey(), ((Number) entry.getValue()).doubleValue());
            }

            if (!brokerPositionLogged) {
                Map<String, Double> loggedPositions = positionsToLog(positions);
                StringBuilder positionsLog = new StringBuilder(Configuration.formatLog(
                        "[{}] received position from broker ({} entries):", getCurrentTime(), loggedPositions.size()));
                loggedPositions.forEach((key, value) ->
                        positionsLog.append("\n\t").append(key).append(" = ").append(value));
                logger.info(positionsLog.toString());
                System.out.println(positionsLog);
                brokerPositionLogged = true;
            }
            lastReceivedPositions = positions;
            return onPosition(positions);
        }
        if (header.startsWith(REQUESTED_PORTFOLIO_INFO + ".") || header.endsWith(REQUESTED_PORTFOLIO_INFO)) {
            Portfolio portfolio = fromJsonString(fromObject(message, String.class), Portfolio.class);
            if (isBacktest) {
                return true;
            }
            logger.info("received portfolio from broker");
            setPortfolio(portfolio);
            return true;
        }
        if (header.contains(REQUESTED_CANDLES_INFO)) {
            Map<String, List<Candle>> candles = null;
            String messageStr = fromObject(message, String.class);
            if (messageStr != null && !messageStr.isEmpty()) {
                try {
                    candles = JSON.parseObject(messageStr, new TypeReference<Map<String, List<Candle>>>() {
                    }.getType());
                } catch (Exception e) {
                    logger.error("[{}] error parsing candles received from broker on {}", getCurrentTime(), header, e);
                }
            }
            synchronized (lockLatchCandles) {
                lastCandlesReceived = candles;
                if (lastCandlesUpdateCountDown != null) {
                    lastCandlesUpdateCountDown.countDown();
                }
            }
            return true;
        }
        logger.warn("unknown onInfoUpdate header {} -> return false", header);
        return false;
    }

    /**
     * Requests candles to the broker (TradingEngineConnector) and blocks until either the response
     * arrives or {@link #REQUESTED_CANDLES_TIMEOUT_SECONDS} elapses.
     *
     * @return the candles received from the broker, or {@code null} if none/timeout/error.
     */
    private Map<String, List<Candle>> requestCandlesFromBroker(Date startDate, Date endDate, Set<String> instrumentPks,
                                                               CandleType candleType, int secondsCandles) {
        CandlesInfoRequest candlesRequest = new CandlesInfoRequest(startDate, endDate, instrumentPks, candleType, secondsCandles);

        synchronized (lockLatchCandles) {
            lastCandlesUpdateCountDown = new CountDownLatch(1);
            lastCandlesReceived = null;
        }

        requestInfo(algorithmInfo + "." + REQUESTED_CANDLES_INFO + "|" + toJsonString(candlesRequest));

        try {
            lastCandlesUpdateCountDown.await(REQUESTED_CANDLES_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        synchronized (lockLatchCandles) {
            return lastCandlesReceived;
        }
    }

    public Map<String, List<Candle>> downloadCandles(Date startDate, Date endDate, Set<Instrument> instruments, CandleType candleType, int secondsCandles) {
        Set<String> instrumentPks = new HashSet<>();
        for (Instrument instrument : instruments) {
            instrumentPks.add(instrument.getPrimaryKey());
        }

        if (!isBacktest) {
            Map<String, List<Candle>> candlesFromBroker = requestCandlesFromBroker(startDate, endDate, instrumentPks, candleType, secondsCandles);
            if (candlesFromBroker != null) {
                return candlesFromBroker;
            }
        }
        return candleData.downloadCandles(startDate, endDate, instrumentPks, candleType, secondsCandles);

    }
}
