package com.lambda.investing.trading_engine_connector.fix;

import com.lambda.investing.connector.ConnectorConfiguration;
import com.lambda.investing.connector.ConnectorProvider;
import com.lambda.investing.connector.ConnectorPublisher;
import com.lambda.investing.fix.FixApplicationListener;
import com.lambda.investing.fix.FixBrokerConnector;
import com.lambda.investing.fix.FixConnectionConfiguration;
import com.lambda.investing.fix.FixInstrumentMapper;
import com.lambda.investing.fix.FixTagReader;
import com.lambda.investing.fix.FixTags;
import com.lambda.investing.fix.adapter.FixOrderParameters;
import com.lambda.investing.fix.adapter.FixQuoteParameters;
import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.trading.ExecutionReport;
import com.lambda.investing.model.trading.ExecutionReportStatus;
import com.lambda.investing.model.trading.OrderRequest;
import com.lambda.investing.model.trading.OrderRequestAction;
import com.lambda.investing.model.trading.OrderType;
import com.lambda.investing.model.trading.RequestForQuote;
import com.lambda.investing.model.trading.RequestForQuoteInstrument;
import com.lambda.investing.model.trading.RequestForQuoteOutcome;
import com.lambda.investing.model.trading.RequestForQuoteReport;
import com.lambda.investing.model.trading.RequestForQuoteResponse;
import com.lambda.investing.model.trading.Verb;
import com.lambda.investing.trading_engine_connector.AbstractBrokerTradingEngine;
import org.agrona.DirectBuffer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class FixTradingEngineConnector extends AbstractBrokerTradingEngine implements FixApplicationListener {
    private final Logger logger = LogManager.getLogger(FixTradingEngineConnector.class);
    private final FixBrokerConnector brokerConnector;
    private final FixConnectionConfiguration configuration;
    private final FixInstrumentMapper instrumentMapper;
    private final FixOrderParameters parameters = new FixOrderParameters();
    private final Map<String, OrderRequest> requestsByClientOrderId = new ConcurrentHashMap<>();
    private final Map<String, Double> cumulativeQuantityByClientOrderId = new ConcurrentHashMap<>();
    private final Map<String, String> orderIdsByClientOrderId = new ConcurrentHashMap<>();
    private final FixTagReader reader = new FixTagReader();
    private final FixQuoteParameters quoteParameters = new FixQuoteParameters();
    private final Map<String, RequestForQuote> requestsForQuoteById = new ConcurrentHashMap<>();

    public FixTradingEngineConnector(ConnectorConfiguration orderRequestConnectorConfiguration,
                                     ConnectorProvider orderRequestConnectorProvider,
                                     ConnectorConfiguration executionReportConnectorConfiguration,
                                     ConnectorPublisher executionReportConnectorPublisher,
                                     FixBrokerConnector brokerConnector) {
        super(orderRequestConnectorConfiguration, orderRequestConnectorProvider, executionReportConnectorConfiguration,
                executionReportConnectorPublisher);
        this.brokerConnector = brokerConnector;
        this.configuration = brokerConnector.getConfiguration();
        this.instrumentMapper = new FixInstrumentMapper(configuration);
    }

    private static final int MAX_PENDING_REQUESTS_FOR_QUOTE = 1000;
    private static final long REQUEST_FOR_QUOTE_RETENTION_MS = 3_600_000L;

    public void setInstruments(Collection<Instrument> instruments) {
        if (instruments != null) {
            instruments.forEach(instrumentMapper::register);
        }
    }

    @Override
    public void start() {
        super.start();
        brokerConnector.register(this);
        brokerConnector.start();
    }

    public void stop() {
        brokerConnector.deregister(this);
    }

    @Override
    public void setDemoTrading() {
        logger.warn("FIX demo or production environment is selected by the configured host and port");
    }

    @Override
    public boolean orderRequest(OrderRequest request) {
        if (request == null || request.getOrderRequestAction() == null) {
            return reject(request, "OrderRequestAction is missing");
        }
        if (request.getClientOrderId() == null || request.getClientOrderId().isEmpty()) {
            return reject(request, "ClientOrderID is required");
        }
        Instrument instrument = Instrument.getInstrument(request.getInstrument());
        if (instrument == null) {
            return reject(request, "Unknown instrument " + request.getInstrument());
        }
        OrderRequest original = null;
        if (request.getOrderRequestAction() != OrderRequestAction.Send) {
            if (request.getOrigClientOrderId() == null || request.getOrigClientOrderId().isEmpty()) {
                return reject(request, "OrigClientOrderID is required");
            }
            original = requestsByClientOrderId.get(request.getOrigClientOrderId());
            if (original == null) {
                return reject(request, String.format(REJECT_ORIG_NOT_FOUND_FORMAT,
                        request.getOrigClientOrderId(), request.getOrderRequestAction(), request.getInstrument()));
            }
        }
        String invalidReason;
        long result;
        synchronized (parameters) {
            invalidReason = fillParameters(parameters, request, original, instrument);
            if (invalidReason != null) {
                result = FixBrokerConnector.SEND_ERROR;
            } else {
                OrderRequest normalizedRequest = normalizedRequest(request, original, parameters);
                requestsByClientOrderId.put(normalizedRequest.getClientOrderId(), normalizedRequest);
                switch (request.getOrderRequestAction()) {
                    case Send:
                        result = brokerConnector.sendNewOrderSingle(parameters);
                        break;
                    case Modify:
                        result = brokerConnector.sendOrderCancelReplaceRequest(parameters);
                        break;
                    case Cancel:
                        result = brokerConnector.sendOrderCancelRequest(parameters);
                        break;
                    default:
                        invalidReason = "Unsupported order action " + request.getOrderRequestAction();
                        result = FixBrokerConnector.SEND_ERROR;
                }
            }
        }
        if (result < 0) {
            requestsByClientOrderId.remove(request.getClientOrderId());
            if (invalidReason == null) {
                invalidReason = result == FixBrokerConnector.NOT_CONNECTED
                        ? "FIX session is not logged on" : "FIX send failed with code " + result;
            }
            return reject(request, invalidReason);
        }
        return true;
    }

    private String fillParameters(FixOrderParameters output, OrderRequest request, OrderRequest original,
                                  Instrument instrument) {
        output.reset();
        instrumentMapper.fill(output, instrument);
        output.clOrdId = request.getClientOrderId();
        output.origClOrdId = request.getOrigClientOrderId();
        output.orderId = orderIdsByClientOrderId.get(request.getOrigClientOrderId());
        output.account = configuration.getAccount();
        output.text = request.getFreeText();
        output.handlInst = configuration.getHandlInst();
        output.transactTimeMs = request.getTimestampCreation();

        Verb verb = request.getVerb() == null && original != null ? original.getVerb() : request.getVerb();
        if (verb == Verb.Buy) {
            output.side = '1';
        } else if (verb == Verb.Sell) {
            output.side = '2';
        } else {
            return "FIX orders require Buy or Sell";
        }

        OrderType type = request.getOrderType() == null && original != null
                ? original.getOrderType() : request.getOrderType();
        output.timeInForce = configuration.getLimitTimeInForce();
        if (type == OrderType.Market) {
            output.ordType = '1';
        } else if (type == OrderType.Limit || type == OrderType.InmediateOrCancel) {
            output.ordType = '2';
            if (type == OrderType.InmediateOrCancel) {
                output.timeInForce = '3';
            }
        } else if (type == OrderType.Stop) {
            output.ordType = '3';
        } else {
            return "Unsupported FIX order type " + type;
        }

        double quantity = request.getQuantity() > 0 ? request.getQuantity()
                : original == null ? request.getQuantity() : original.getQuantity();
        output.quantity = instrument.roundQty(quantity);
        if (!Double.isFinite(output.quantity) || output.quantity <= 0) {
            return "FIX order quantity must be positive";
        }
        double requestPrice = request.getPrice();
        double price = requestPrice != OrderRequest.NOT_SET_PRICE_VALUE && Double.isFinite(requestPrice)
                ? requestPrice : original == null ? Double.NaN : original.getPrice();
        if (Double.isFinite(price)) {
            price = instrument.roundPrice(price);
        }
        if (output.ordType == '2' && !Double.isFinite(price)) {
            return "FIX limit orders require a price";
        }
        if (output.ordType == '3') {
            if (!Double.isFinite(price)) {
                return "FIX stop orders require a stop price";
            }
            output.stopPx = price;
        } else {
            output.price = price;
        }
        return null;
    }

    private OrderRequest normalizedRequest(OrderRequest request, OrderRequest original,
                                            FixOrderParameters parameters) {
        OrderRequest normalized = (OrderRequest) request.clone();
        if (normalized.getVerb() == null && original != null) {
            normalized.setVerb(original.getVerb());
        }
        if (normalized.getOrderType() == null && original != null) {
            normalized.setOrderType(original.getOrderType());
        }
        normalized.setQuantity(parameters.quantity);
        double effectivePrice = Double.isFinite(parameters.stopPx) ? parameters.stopPx : parameters.price;
        if (Double.isFinite(effectivePrice)) {
            normalized.setPrice(effectivePrice);
        } else if (original != null) {
            normalized.setPrice(original.getPrice());
        }
        return normalized;
    }

    private boolean reject(OrderRequest request, String reason) {
        if (request != null) {
            logger.warn("Rejecting FIX order {}: {}", request.getClientOrderId(), reason);
            notifyExecutionReport(createRejectionExecutionReport(request, reason));
        }
        return false;
    }

    @Override
    public void onLogon(FixBrokerConnector connector) {
        logger.info("FIX trading session logged on ({})", connector.getFixVersion());
    }

    @Override
    public void onDisconnect(FixBrokerConnector connector) {
        logger.warn("FIX trading session disconnected; venue order state is retained");
    }

    @Override
    public void onMessage(FixBrokerConnector connector, long messageType, DirectBuffer buffer, int offset,
                          int length, long timestamp) {
        reader.wrap(buffer, offset, length);
        if (messageType == FixBrokerConnector.EXECUTION_REPORT) {
            onExecutionReport(timestamp);
        } else if (messageType == FixBrokerConnector.ORDER_CANCEL_REJECT
                || messageType == FixBrokerConnector.BUSINESS_MESSAGE_REJECT) {
            onRejectedMessage(messageType);
        } else if (messageType == FixBrokerConnector.QUOTE_REQUEST) {
            onQuoteRequest(timestamp);
        } else if (messageType == FixBrokerConnector.QUOTE_STATUS_REPORT) {
            onQuoteStatusReport(timestamp);
        }
    }

    private void onQuoteRequest(long timestamp) {
        String rfqId = reader.getString(FixTags.QUOTE_REQ_ID);
        String instrumentPk = instrumentMapper.findInstrumentPk(reader);
        if (rfqId == null || instrumentPk == null) {
            logger.warn("Ignoring FIX quote request {} for unknown instrument", rfqId);
            return;
        }
        char side = reader.getChar(FixTags.SIDE);
        Verb verb = side == '1' ? Verb.Buy : side == '2' ? Verb.Sell : null;
        double quantity = reader.getDouble(FixTags.ORDER_QTY);
        RequestForQuote requestForQuote = new RequestForQuote(rfqId,
                new RequestForQuoteInstrument(instrumentPk, null, null, 0), verb,
                Double.isFinite(quantity) ? quantity : 0, timestamp > 0 ? timestamp : System.currentTimeMillis());
        if (requestsForQuoteById.size() >= MAX_PENDING_REQUESTS_FOR_QUOTE) {
            long limit = System.currentTimeMillis() - REQUEST_FOR_QUOTE_RETENTION_MS;
            requestsForQuoteById.values().removeIf(rfq -> rfq.getTimestamp() < limit);
        }
        requestsForQuoteById.put(rfqId, requestForQuote);
        notifyRequestForQuote(requestForQuote);
    }

    private void onQuoteStatusReport(long timestamp) {
        String rfqId = reader.getString(FixTags.QUOTE_REQ_ID);
        RequestForQuoteOutcome outcome = outcome(reader.getInt(FixTags.QUOTE_STATUS));
        if (rfqId == null || outcome == null) {
            return;
        }
        String instrumentPk = instrumentMapper.findInstrumentPk(reader);
        RequestForQuote requestForQuote = requestsForQuoteById.remove(rfqId);
        if (instrumentPk == null && requestForQuote != null) {
            instrumentPk = requestForQuote.getRequestForQuoteInstrument().getInstrument();
        }
        notifyRequestForQuoteReport(new RequestForQuoteReport(rfqId, instrumentPk, outcome,
                timestamp > 0 ? timestamp : System.currentTimeMillis()));
    }

    /**
     * Maps FIX QuoteStatus(297) to the framework outcome; pending/informational statuses return null.
     */
    public static RequestForQuoteOutcome outcome(int quoteStatus) {
        switch (quoteStatus) {
            case 0:
            case 21:
            case 22:
                return RequestForQuoteOutcome.Done;
            case 11:
                return RequestForQuoteOutcome.Covered;
            case 1:
            case 2:
            case 3:
            case 4:
            case 5:
            case 6:
            case 7:
            case 9:
            case 17:
                return RequestForQuoteOutcome.TradedAway;
            default:
                return null;
        }
    }

    @Override
    public boolean requestForQuoteResponse(RequestForQuoteResponse response) {
        if (response == null || response.getRfqId() == null || response.getStatus() == null) {
            logger.warn("Ignoring invalid request-for-quote response {}", response);
            return false;
        }
        RequestForQuote requestForQuote = requestsForQuoteById.get(response.getRfqId());
        String instrumentPk = response.getInstrument() != null ? response.getInstrument()
                : requestForQuote == null ? null : requestForQuote.getRequestForQuoteInstrument().getInstrument();
        Instrument instrument = instrumentPk == null ? null : Instrument.getInstrument(instrumentPk);
        if (instrument == null) {
            logger.warn("Unknown instrument for request-for-quote response {}", response.getRfqId());
            return false;
        }
        long result;
        synchronized (quoteParameters) {
            quoteParameters.reset();
            instrumentMapper.fill(quoteParameters, instrument);
            quoteParameters.quoteReqId = response.getRfqId();
            quoteParameters.quoteId = response.getRfqId();
            if (response.getStatus() == RequestForQuoteResponse.Status.Accept) {
                if (!Double.isFinite(response.getPrice())) {
                    logger.warn("Request-for-quote {} accepted without a valid price", response.getRfqId());
                    return false;
                }
                fillQuote(quoteParameters, requestForQuote, instrument.roundPrice(response.getPrice()));
                result = brokerConnector.sendQuote(quoteParameters);
            } else {
                result = brokerConnector.sendQuoteCancel(quoteParameters);
            }
        }
        if (result < 0) {
            logger.warn("Unable to send FIX quote response {} (code {})", response.getRfqId(), result);
            return false;
        }
        requestsForQuoteById.remove(response.getRfqId());
        return true;
    }

    private static void fillQuote(FixQuoteParameters output, RequestForQuote requestForQuote, double price) {
        Verb verb = requestForQuote == null ? null : requestForQuote.getVerb();
        double quantity = requestForQuote == null || requestForQuote.getQuantity() <= 0
                ? Double.NaN : requestForQuote.getQuantity();
        if (verb != Verb.Sell) {
            output.offerPx = price;
            output.offerSize = quantity;
        }
        if (verb != Verb.Buy) {
            output.bidPx = price;
            output.bidSize = quantity;
        }
    }

    private void onExecutionReport(long timestamp) {
        String clientOrderId = reader.getString(FixTags.CL_ORD_ID);
        String originalClientOrderId = reader.getString(FixTags.ORIG_CL_ORD_ID);
        OrderRequest request = requestsByClientOrderId.get(clientOrderId);
        if (request == null && originalClientOrderId != null) {
            request = requestsByClientOrderId.get(originalClientOrderId);
        }
        if (request == null) {
            logger.warn("Ignoring FIX execution report for unknown ClOrdID {}", clientOrderId);
            return;
        }

        char execType = reader.getChar(FixTags.EXEC_TYPE);
        char orderStatus = reader.getChar(FixTags.ORD_STATUS);
        double leavesQty = reader.getDouble(FixTags.LEAVES_QTY);
        ExecutionReportStatus status = status(execType, orderStatus, leavesQty);
        if (status == null) {
            return;
        }
        ExecutionReport report = new ExecutionReport(request);
        report.setClientOrderId(clientOrderId == null ? request.getClientOrderId() : clientOrderId);
        if (originalClientOrderId != null) {
            report.setOrigClientOrderId(originalClientOrderId);
        }
        report.setExecutionReportStatus(status);
        report.setInstrument(request.getInstrument());
        report.setVerb(request.getVerb());
        double reportedQuantity = reader.getDouble(FixTags.ORDER_QTY);
        report.setQuantity(Double.isFinite(reportedQuantity) && reportedQuantity > 0
                ? reportedQuantity : request.getQuantity());
        double lastQuantity = reader.getDouble(FixTags.LAST_QTY);
        report.setLastQuantity(Double.isFinite(lastQuantity) ? lastQuantity : 0);
        double cumulative = reader.getDouble(FixTags.CUM_QTY);
        if (!Double.isFinite(cumulative)) {
            cumulative = cumulativeQuantityByClientOrderId.getOrDefault(report.getClientOrderId(), 0.0)
                    + report.getLastQuantity();
        }
        report.setQuantityFill(cumulative);
        cumulativeQuantityByClientOrderId.put(report.getClientOrderId(), cumulative);
        report.setPrice(valueOr(reader.getDouble(FixTags.LAST_PX),
                valueOr(reader.getDouble(FixTags.AVG_PX), request.getPrice())));
        report.setRejectReason(reader.getString(FixTags.TEXT));
        report.setTimestampCreation(timestamp > 0 ? timestamp : System.currentTimeMillis());
        String orderId = reader.getString(FixTags.ORDER_ID);
        if (orderId != null) {
            orderIdsByClientOrderId.put(report.getClientOrderId(), orderId);
        }
        notifyExecutionReport(report);
        boolean replacementAccepted = request.getOrderRequestAction() == OrderRequestAction.Modify
                && (execType == '5' || execType == 0 && orderStatus == '5');
        if (replacementAccepted && originalClientOrderId != null) {
            removeClientOrderId(originalClientOrderId);
        }
        if (status == ExecutionReportStatus.CompletelyFilled || status == ExecutionReportStatus.Cancelled
                || status == ExecutionReportStatus.CancelRejected
                || status == ExecutionReportStatus.Rejected
                && request.getOrderRequestAction() == OrderRequestAction.Send) {
            cleanup(report.getClientOrderId(), originalClientOrderId);
        } else if (status == ExecutionReportStatus.Rejected) {
            removeClientOrderId(report.getClientOrderId());
        }
    }

    private void onRejectedMessage(long messageType) {
        String clientOrderId = reader.getString(FixTags.CL_ORD_ID);
        if (clientOrderId == null) {
            clientOrderId = reader.getString(FixTags.BUSINESS_REJECT_REF_ID);
        }
        String originalClientOrderId = reader.getString(FixTags.ORIG_CL_ORD_ID);
        OrderRequest request = requestsByClientOrderId.get(clientOrderId);
        if (request == null && originalClientOrderId != null) {
            request = requestsByClientOrderId.get(originalClientOrderId);
        }
        if (request == null) {
            logger.warn("Ignoring uncorrelated FIX rejection message {}", messageType);
            return;
        }
        ExecutionReport report = createRejectionExecutionReport(request, reader.getString(FixTags.TEXT));
        if (messageType == FixBrokerConnector.ORDER_CANCEL_REJECT) {
            report.setExecutionReportStatus(ExecutionReportStatus.CancelRejected);
        }
        notifyExecutionReport(report);
        removeClientOrderId(clientOrderId);
    }

    private void cleanup(String clientOrderId, String originalClientOrderId) {
        if (clientOrderId != null) {
            removeClientOrderId(clientOrderId);
        }
        if (originalClientOrderId != null) {
            removeClientOrderId(originalClientOrderId);
        }
    }

    private void removeClientOrderId(String clientOrderId) {
        requestsByClientOrderId.remove(clientOrderId);
        cumulativeQuantityByClientOrderId.remove(clientOrderId);
        orderIdsByClientOrderId.remove(clientOrderId);
    }

    private static double valueOr(double value, double fallback) {
        return Double.isFinite(value) ? value : fallback;
    }

    public static ExecutionReportStatus status(char execType, char orderStatus, double leavesQty) {
        char code = execType != 0 ? execType : orderStatus;
        if (code == 'I') {
            code = orderStatus;
        }
        switch (code) {
            case '0':
            case '5':
            case 'A':
                return ExecutionReportStatus.Active;
            case '1':
                return ExecutionReportStatus.PartialFilled;
            case '2':
                return ExecutionReportStatus.CompletelyFilled;
            case 'F':
                return leavesQty == 0 || orderStatus == '2' ? ExecutionReportStatus.CompletelyFilled
                        : ExecutionReportStatus.PartialFilled;
            case '4':
            case '3':
            case 'C':
                return ExecutionReportStatus.Cancelled;
            case '8':
                return ExecutionReportStatus.Rejected;
            case 'D':
            case '6':
            case 'E':
                return leavesQty > 0 ? ExecutionReportStatus.Active : ExecutionReportStatus.Cancelled;
            default:
                return null;
        }
    }
}
