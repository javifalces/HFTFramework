package com.lambda.investing.trading_engine_connector.xchange;

import com.lambda.investing.trading_engine_connector.RateLimiter;
import com.lambda.investing.connector.ConnectorConfiguration;
import com.lambda.investing.connector.ConnectorProvider;
import com.lambda.investing.connector.ConnectorPublisher;
import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.candle.Candle;
import com.lambda.investing.model.candle.CandleType;
import com.lambda.investing.model.trading.*;
import com.lambda.investing.trading_engine_connector.TradingEngineConfiguration;
import com.lambda.investing.trading_engine_connector.kraken.KrakenFuturesCandleRestClient;
import com.lambda.investing.xchange.KrakenFuturesBrokerConnector;
import com.lambda.investing.xchange.XChangeBrokerConnector;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.derivative.FuturesContract;
import org.knowm.xchange.dto.Order;
import org.knowm.xchange.dto.account.OpenPosition;
import org.knowm.xchange.dto.trade.LimitOrder;
import org.knowm.xchange.dto.trade.MarketOrder;
import org.knowm.xchange.dto.trade.UserTrade;
import org.knowm.xchange.krakenfutures.dto.trade.KrakenFuturesCancel;
import org.knowm.xchange.krakenfutures.service.KrakenFuturesTradeServiceRaw;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Kraken Futures has no private order-update stream in XChange, only fills. Execution reports are therefore built
 * from the REST response (Active, Cancelled, Rejected) and the fills stream (PartialFilled, CompletelyFilled).
 * <p>
 * shortcut: cancellations initiated by the exchange or outside this engine are not reported, subscribe to the
 * "open_orders" feed if that is needed.
 */
public class KrakenFuturesXChangeTradingEngine extends XChangeTradingEngine {

    private static final int MAX_TRACKED = 10_000;

    //Futures costs, the budget is shared by the whole account
    private static final String RATE_LIMIT_KEY = "krakenFutures";
    private static final double ORDER_COST = 10;
    private static final double OPEN_POSITIONS_COST = 2;
    //https://docs.kraken.com/api/docs/guides/futures-rate-limits, 500 cost every 10 s:
    //200 of burst + 10 s of decay at 30/s = 500, so no window can exceed the budget
    private static final double RATE_LIMIT_MAX_COUNTER = 200;
    private static final double RATE_LIMIT_DECAY_PER_SECOND = 30;
    private final RateLimiter rateLimiter;

    //keyed by the clientOrderId sent as Kraken's cliOrdId, registered BEFORE sending so no fill can be unknown.
    //Finished orders are kept for late fills.
    private final Map<String, LiveOrder> orders = boundedMap();
    private final Map<String, Boolean> processedFillIds = boundedMap();
    private final KrakenFuturesCandleRestClient candleRestClient = new KrakenFuturesCandleRestClient();

    public KrakenFuturesXChangeTradingEngine(ConnectorConfiguration orderRequestConnectorConfiguration,
                                             ConnectorProvider orderRequestConnectorProvider,
                                             ConnectorConfiguration executionReportConnectorConfiguration,
                                             ConnectorPublisher executionReportConnectorPublisher,
                                             TradingEngineConfiguration tradingEngineConfiguration,
                                             Set<Instrument> instrumentSet) {
        super(orderRequestConnectorConfiguration, orderRequestConnectorProvider, executionReportConnectorConfiguration,
                executionReportConnectorPublisher, tradingEngineConfiguration, instrumentSet);
        rateLimiter = new RateLimiter(RATE_LIMIT_MAX_COUNTER, RATE_LIMIT_DECAY_PER_SECOND,
                ((KrakenFuturesTradingEngineConfiguration) tradingEngineConfiguration).getRateLimitMode());
    }

    private static <V> Map<String, V> boundedMap() {
        return Collections.synchronizedMap(new LinkedHashMap<String, V>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > MAX_TRACKED;
            }
        });
    }

    static class LiveOrder {
        private final OrderRequest request;
        private final double quantity;
        private final double quantityTick;
        private double filled;
        private boolean activeNotified;
        private volatile String exchangeOrderId;

        LiveOrder(OrderRequest request, double quantity, double quantityTick) {
            this.request = request;
            this.quantity = quantity;
            this.quantityTick = quantityTick;
        }

        /**
         * @return the Active report, only the first time it is asked for
         */
        synchronized Optional<ExecutionReport> activate() {
            if (activeNotified) {
                return Optional.empty();
            }
            activeNotified = true;
            ExecutionReport report = new ExecutionReport(request);
            report.setExecutionReportStatus(ExecutionReportStatus.Active);
            return Optional.of(report);
        }

        synchronized ExecutionReport fill(double fillQuantity, double fillPrice) {
            filled += fillQuantity;
            ExecutionReport report = new ExecutionReport(request);
            report.setExecutionReportStatus(filled >= quantity - quantityTick / 2 ?
                    ExecutionReportStatus.CompletelyFilled :
                    ExecutionReportStatus.PartialFilled);
            report.setLastQuantity(fillQuantity);
            report.setQuantityFill(filled);
            report.setPrice(fillPrice);
            return report;
        }
    }

    @Override
    protected void subscribeER() {
        webSocketClient = brokerConnector.getWebSocketClient();
        subscriptionTrades.add(webSocketClient.getStreamingTradeService().getUserTrades()
                .subscribe(this::onFill, throwable -> logger.error("Error in fills subscription", throwable)));
    }

    private void onFill(UserTrade userTrade) {
        //an exception here would terminate the subscription
        try {
            if (processedFillIds.put(userTrade.getId(), true) != null) {
                return;
            }
            String clientOrderId = userTrade.getOrderUserReference();
            LiveOrder order = clientOrderId == null ? null : orders.get(clientOrderId);
            if (order == null) {
                logger.warn("fill received for unknown order {}", userTrade);
                return;
            }
            synchronized (order) {
                order.activate().ifPresent(this::notifyExecutionReport);
                notifyExecutionReport(
                        order.fill(userTrade.getOriginalAmount().doubleValue(), userTrade.getPrice().doubleValue()));
            }
        } catch (Exception e) {
            logger.error("error processing fill {}", userTrade, e);
        }
    }

    @Override
    public boolean orderRequest(OrderRequest orderRequest) {
        //a modify is cancel + new: reserve both before cancelling, not to stay without order while waiting
        double cost = orderRequest.getOrderRequestAction() == OrderRequestAction.Modify ? 2 * ORDER_COST : ORDER_COST;
        String rateLimitReason = rateLimiter.acquireOrder(RATE_LIMIT_KEY, cost, orderRequest);
        if (rateLimitReason != null) {
            reject(orderRequest, orderRequest.getOrderRequestAction() == OrderRequestAction.Cancel ?
                    ExecutionReportStatus.CancelRejected :
                    ExecutionReportStatus.Rejected, rateLimitReason);
            return false;
        }
        switch (orderRequest.getOrderRequestAction()) {
            case Send:
                return send(orderRequest);
            case Cancel:
                String cancelError = cancel(orderRequest);
                if (cancelError != null) {
                    reject(orderRequest, ExecutionReportStatus.CancelRejected,
                            "order could not be cancelled: " + cancelError);
                    return false;
                }
                notifyCancelled(orderRequest);
                return true;
            case Modify:
                //cancel + new: XChange 5.2.5 changeOrder() doesn't report whether Kraken applied the edit
                String modifyError = cancel(orderRequest);
                if (modifyError != null) {
                    reject(orderRequest, ExecutionReportStatus.Rejected,
                            "order to modify could not be cancelled: " + modifyError);
                    return false;
                }
                if (!send(orderRequest)) {
                    //the original order is gone
                    notifyCancelled(orderRequest);
                    return false;
                }
                return true;
            default:
                return true;
        }
    }

    private boolean send(OrderRequest orderRequest) {
        String clientOrderId = orderRequest.getClientOrderId();
        try {
            Instrument instrument = Instrument.getInstrument(orderRequest.getInstrument());
            FuturesContract contract = KrakenFuturesBrokerConnector
                    .toContract(XChangeBrokerConnector.getCurrencyPair(orderRequest.getInstrument()));
            Order.OrderType side = orderRequest.getVerb().equals(Verb.Buy) ? Order.OrderType.BID : Order.OrderType.ASK;
            BigDecimal quantity = BigDecimal.valueOf(instrument.roundQty(orderRequest.getQuantity()));
            LiveOrder order = new LiveOrder(orderRequest, quantity.doubleValue(), instrument.getQuantityTick());
            orders.put(clientOrderId, order);

            String orderId;
            if (orderRequest.getOrderType().equals(OrderType.Market)) {
                orderId = tradeService.placeMarketOrder(
                        new MarketOrder.Builder(side, contract).originalAmount(quantity).userReference(clientOrderId)
                                .build());
            } else if (orderRequest.getOrderType().equals(OrderType.Limit)) {
                BigDecimal price = BigDecimal.valueOf(instrument.roundPrice(orderRequest.getPrice()));
                orderId = tradeService.placeLimitOrder(
                        new LimitOrder.Builder(side, contract).originalAmount(quantity).limitPrice(price)
                                .userReference(clientOrderId).build());
            } else {
                throw new IllegalArgumentException("unsupported order type " + orderRequest.getOrderType());
            }
            synchronized (order) {
                order.exchangeOrderId = orderId;
                order.activate().ifPresent(this::notifyExecutionReport);
            }
            return true;
        } catch (Exception e) {
            //the entry stays in the map: after a timeout the order may still exist and get filled
            logger.error("error sending order ->reject {} {}", clientOrderId, orderRequest, e);
            reject(orderRequest, ExecutionReportStatus.Rejected, e.getMessage());
            return false;
        }
    }

    /**
     * @return null if cancelled, otherwise why not (the algorithm needs it to detect rate limits)
     */
    private String cancel(OrderRequest orderRequest) {
        String origClientOrderId = orderRequest.getOrigClientOrderId();
        LiveOrder order = origClientOrderId == null ? null : orders.get(origClientOrderId);
        if (order == null || order.exchangeOrderId == null) {
            logger.warn("cant cancel unknown order {}", origClientOrderId);
            return "unknown order";
        }
        try {
            KrakenFuturesCancel response = ((KrakenFuturesTradeServiceRaw) tradeService)
                    .cancelKrakenFuturesOrder(order.exchangeOrderId);
            //a successful response can still say "filled" or "notFound"
            String status = response.getCancelStatus().getStatus();
            if (!"cancelled".equals(status)) {
                logger.warn("order {} not cancelled: {}", origClientOrderId, status);
                return status;
            }
            return null;
        } catch (Exception e) {
            logger.error("error cancelling order {}", origClientOrderId, e);
            return String.valueOf(e.getMessage());
        }
    }

    private void notifyCancelled(OrderRequest orderRequest) {
        ExecutionReport report = new ExecutionReport(orderRequest);
        report.setExecutionReportStatus(ExecutionReportStatus.Cancelled);
        notifyExecutionReport(report);
    }

    private void reject(OrderRequest orderRequest, ExecutionReportStatus status, String reason) {
        ExecutionReport report = createRejectionExecutionReport(orderRequest, reason);
        report.setExecutionReportStatus(status);
        notifyExecutionReport(report);
    }

    /**
     * @return signed open position (negative is short) per instrumentPk, or null if the exchange failed
     */
    @Override
    public Map<String, Double> getPositionFromBroker() {
        if (!rateLimiter.acquire(RATE_LIMIT_KEY, OPEN_POSITIONS_COST, "open positions")) {
            return null;
        }
        try {
            List<OpenPosition> openPositions = brokerConnector.getExchange().getTradeService().getOpenPositions()
                    .getOpenPositions();
            Map<String, Double> positions = new HashMap<>();
            for (Instrument instrument : instrumentSet) {
                CurrencyPair pair = XChangeBrokerConnector.getCurrencyPair(instrument.getPrimaryKey());
                FuturesContract contract = KrakenFuturesBrokerConnector.toContract(pair);
                double position = 0.0;
                for (OpenPosition openPosition : openPositions) {
                    if (contract.equals(openPosition.getInstrument())) {
                        double size = openPosition.getSize().doubleValue();
                        position += openPosition.getType() == OpenPosition.Type.SHORT ? -size : size;
                    }
                }
                positions.put(instrument.getPrimaryKey(), position);
            }
            return positions;
        } catch (Exception e) {
            logger.error("Error getting positions from the exchange account, maybe the API is down?", e);
            return null;
        }
    }

    @Override
    public Map<String, List<Candle>> requestCandles(Date startDate, Date endDate, Set<String> instruments,
                                                    CandleType candleType, int secondsCandles) {
        logger.info("requesting candles for instruments {} from {} to {} with candleType {} and secondsCandles {}",
                instruments, startDate, endDate, candleType, secondsCandles);
        Map<String, List<Candle>> candles = new ConcurrentHashMap<>();
        instruments.parallelStream().forEach(instrumentPk -> {
            Instrument instrument = Instrument.getInstrument(instrumentPk);
            List<Candle> downloaded = new ArrayList<>();
            if (instrument == null) {
                logger.error("unknown instrument {} -> skipping candles request", instrumentPk);
            } else {
                try {
                    downloaded = candleRestClient.getCandles(instrument.getSymbol().toUpperCase(), instrumentPk,
                            candleType, secondsCandles, startDate.getTime(), endDate.getTime());
                } catch (Exception e) {
                    logger.error("error requesting candles from Kraken Futures for {}", instrumentPk, e);
                }
            }
            candles.put(instrumentPk, downloaded);
        });
        return candles;
    }
}
