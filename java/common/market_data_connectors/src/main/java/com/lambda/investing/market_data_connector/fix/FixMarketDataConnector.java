package com.lambda.investing.market_data_connector.fix;

import com.lambda.investing.fix.FixApplicationListener;
import com.lambda.investing.fix.FixBrokerConnector;
import com.lambda.investing.fix.FixConnectionConfiguration;
import com.lambda.investing.fix.FixInstrumentMapper;
import com.lambda.investing.fix.FixTagReader;
import com.lambda.investing.fix.FixTags;
import com.lambda.investing.fix.adapter.FixMarketDataRequestParameters;
import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.Trade;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import org.agrona.DirectBuffer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class FixMarketDataConnector implements FixApplicationListener {
    private final Logger logger = LogManager.getLogger(FixMarketDataConnector.class);
    private final FixBrokerConnector brokerConnector;
    private final FixConnectionConfiguration configuration;
    private final FixInstrumentMapper instrumentMapper;
    private final FixMarketDataListener listener;
    private final Map<String, String> requestInstruments = new ConcurrentHashMap<>();
    private final Map<String, FixOrderBook> orderBooks = new ConcurrentHashMap<>();
    private final FixTagReader reader = new FixTagReader();
    private final FixTagReader fields = new FixTagReader();
    private volatile boolean started;

    public FixMarketDataConnector(FixBrokerConnector brokerConnector, FixConnectionConfiguration configuration,
                                  List<Instrument> instruments, FixMarketDataListener listener) {
        this.brokerConnector = brokerConnector;
        this.configuration = configuration;
        this.instrumentMapper = new FixInstrumentMapper(configuration);
        this.listener = listener;
        for (Instrument instrument : instruments) {
            instrumentMapper.register(instrument);
            orderBooks.put(instrument.getPrimaryKey(), new FixOrderBook(instrument.getPrimaryKey(),
                    configuration.getMarketDataDepth()));
        }
    }

    public synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        try {
            brokerConnector.register(this);
            brokerConnector.start();
        } catch (RuntimeException e) {
            brokerConnector.deregister(this);
            started = false;
            throw e;
        }
    }

    private void subscribe(Instrument instrument) {
        if (instrument == null) {
            return;
        }
        FixMarketDataRequestParameters request = new FixMarketDataRequestParameters();
        instrumentMapper.fill(request, instrument);
        request.mdReqId = "MD-" + instrument.getPrimaryKey();
        request.subscriptionRequestType = FixMarketDataRequestParameters.SNAPSHOT_PLUS_UPDATES;
        request.marketDepth = configuration.getMarketDataDepth();
        request.incremental = configuration.isMarketDataIncremental();
        request.includeTrades = configuration.isMarketDataSubscribeTrades();
        requestInstruments.put(request.mdReqId, instrument.getPrimaryKey());
        long result = brokerConnector.sendMarketDataRequest(request);
        if (result < 0) {
            logger.error("FIX market-data subscription failed for {}: {}", instrument.getPrimaryKey(), result);
        }
    }

    public synchronized void stop() {
        if (started) {
            for (Map.Entry<String, String> entry : requestInstruments.entrySet()) {
                Instrument instrument = Instrument.getInstrument(entry.getValue());
                if (instrument == null) {
                    continue;
                }
                FixMarketDataRequestParameters request = new FixMarketDataRequestParameters();
                instrumentMapper.fill(request, instrument);
                request.mdReqId = entry.getKey();
                request.subscriptionRequestType = FixMarketDataRequestParameters.UNSUBSCRIBE;
                request.marketDepth = configuration.getMarketDataDepth();
                request.incremental = configuration.isMarketDataIncremental();
                request.includeTrades = configuration.isMarketDataSubscribeTrades();
                long result = brokerConnector.sendMarketDataRequest(request);
                if (result < 0) {
                    logger.warn("FIX market-data unsubscribe failed for {}: {}", entry.getValue(), result);
                }
            }
            requestInstruments.clear();
            brokerConnector.deregister(this);
            started = false;
        }
    }

    @Override
    public synchronized void onLogon(FixBrokerConnector connector) {
        if (!started) {
            return;
        }
        for (String instrumentPk : orderBooks.keySet()) {
            subscribe(Instrument.getInstrument(instrumentPk));
        }
    }

    @Override
    public void onDisconnect(FixBrokerConnector connector) {
        for (FixOrderBook book : orderBooks.values()) {
            book.clear();
            Depth depth = Depth.getInstancePool();
            book.copyTo(depth, System.currentTimeMillis());
            listener.onDepthUpdate(book.getInstrumentPk(), depth);
        }
    }

    @Override
    public void onMessage(FixBrokerConnector connector, long messageType, DirectBuffer buffer, int offset,
                          int length, long timestamp) {
        if (messageType == FixBrokerConnector.MARKET_DATA_SNAPSHOT) {
            onSnapshot(buffer, offset, length, timestamp);
        } else if (messageType == FixBrokerConnector.MARKET_DATA_INCREMENTAL) {
            onIncremental(buffer, offset, length, timestamp);
        } else if (messageType == FixBrokerConnector.MARKET_DATA_REQUEST_REJECT) {
            logger.error("FIX market-data request rejected: {}", text(buffer, offset, length));
        }
    }

    private void onSnapshot(DirectBuffer buffer, int offset, int length, long timestamp) {
        reader.wrap(buffer, offset, length);
        String requestId = reader.getString(FixTags.MD_REQ_ID);
        String instrumentPk = requestId == null ? null : requestInstruments.get(requestId);
        if (instrumentPk == null) {
            instrumentPk = instrumentMapper.findInstrumentPk(reader);
        }
        FixOrderBook book = orderBooks.get(instrumentPk);
        if (book == null) {
            logger.warn("Ignoring FIX market-data snapshot for unknown instrument");
            return;
        }
        book.clear();
        fields.wrap(buffer, offset, length);
        char entryType = 0;
        double price = Double.NaN;
        double size = Double.NaN;
        int position = 0;
        boolean inEntry = false;
        while (fields.next()) {
            switch (fields.tag()) {
                case FixTags.MD_ENTRY_TYPE:
                    if (inEntry) {
                        applySnapshotEntry(book, entryType, price, size, position, instrumentPk, timestamp);
                    }
                    inEntry = true;
                    entryType = fields.charValue();
                    price = Double.NaN;
                    size = Double.NaN;
                    position = 0;
                    break;
                case FixTags.MD_ENTRY_PX:
                    price = fields.doubleValue();
                    break;
                case FixTags.MD_ENTRY_SIZE:
                    size = fields.doubleValue();
                    break;
                case FixTags.MD_ENTRY_POSITION_NO:
                    position = fields.intValue();
                    break;
            }
        }
        if (inEntry) {
            applySnapshotEntry(book, entryType, price, size, position, instrumentPk, timestamp);
        }
        publishDepth(book, instrumentPk, timestamp);
    }

    private void applySnapshotEntry(FixOrderBook book, char type, double price, double size, int position,
                                   String instrumentPk, long timestamp) {
        if (type == FixOrderBook.ENTRY_TRADE) {
            notifyTrade(instrumentPk, price, size, timestamp);
        } else if (type == FixOrderBook.ENTRY_BID || type == FixOrderBook.ENTRY_ASK) {
            book.update(type, FixOrderBook.ACTION_NEW, price, size, position);
        }
    }

    private void onIncremental(DirectBuffer buffer, int offset, int length, long timestamp) {
        reader.wrap(buffer, offset, length);
        String requestId = reader.getString(FixTags.MD_REQ_ID);
        String defaultInstrumentPk = requestId == null ? null : requestInstruments.get(requestId);
        fields.wrap(buffer, offset, length);
        char action = 0;
        char entryType = 0;
        double price = Double.NaN;
        double size = Double.NaN;
        int position = 0;
        String symbol = null;
        String securityId = null;
        boolean inEntry = false;
        while (fields.next()) {
            if (fields.tag() == FixTags.MD_UPDATE_ACTION) {
                if (inEntry) {
                    applyIncrementalEntry(defaultInstrumentPk, action, entryType, price, size, position, symbol,
                            securityId, timestamp);
                }
                inEntry = true;
                action = fields.charValue();
                entryType = 0;
                price = Double.NaN;
                size = Double.NaN;
                position = 0;
                symbol = null;
                securityId = null;
                continue;
            }
            if (!inEntry) {
                continue;
            }
            switch (fields.tag()) {
                case FixTags.MD_ENTRY_TYPE:
                    entryType = fields.charValue();
                    break;
                case FixTags.MD_ENTRY_PX:
                    price = fields.doubleValue();
                    break;
                case FixTags.MD_ENTRY_SIZE:
                    size = fields.doubleValue();
                    break;
                case FixTags.MD_ENTRY_POSITION_NO:
                    position = fields.intValue();
                    break;
                case FixTags.SYMBOL:
                    symbol = fields.valueAsString();
                    break;
                case FixTags.SECURITY_ID:
                    securityId = fields.valueAsString();
                    break;
            }
        }
        if (inEntry) {
            applyIncrementalEntry(defaultInstrumentPk, action, entryType, price, size, position, symbol, securityId,
                    timestamp);
        }
    }

    private void applyIncrementalEntry(String defaultInstrumentPk, char action, char entryType, double price,
                                       double size, int position, String symbol, String securityId, long timestamp) {
        String instrumentPk = defaultInstrumentPk;
        if (instrumentPk == null && securityId != null) {
            instrumentPk = instrumentMapper.getInstrumentPkBySecurityId(securityId);
        }
        if (instrumentPk == null && symbol != null) {
            instrumentPk = instrumentMapper.getInstrumentPkBySymbol(symbol);
        }
        FixOrderBook book = orderBooks.get(instrumentPk);
        if (book == null) {
            logger.error("FIX market-data incremental entry has no known instrument");
            return;
        }
        if (entryType == FixOrderBook.ENTRY_TRADE) {
            if (action != FixOrderBook.ACTION_DELETE) {
                notifyTrade(instrumentPk, price, size, timestamp);
            }
            return;
        }
        if (book.update(entryType, action, price, size, position)) {
            publishDepth(book, instrumentPk, timestamp);
        }
    }

    private void publishDepth(FixOrderBook book, String instrumentPk, long timestamp) {
        if (book.getBidLevels() == 0 && book.getAskLevels() == 0) {
            return;
        }
        Depth depth = Depth.getInstancePool();
        book.copyTo(depth, timestamp);
        listener.onDepthUpdate(instrumentPk, depth);
    }

    private void notifyTrade(String instrumentPk, double price, double quantity, long timestamp) {
        if (!Double.isFinite(price) || !Double.isFinite(quantity) || quantity <= 0) {
            return;
        }
        Trade trade = Trade.getInstancePool();
        trade.setInstrument(instrumentPk);
        trade.setPrice(price);
        trade.setQuantity(quantity);
        trade.setTimestamp(timestamp > 0 ? timestamp : System.currentTimeMillis());
        listener.onTradeUpdate(instrumentPk, trade);
    }

    private String text(DirectBuffer buffer, int offset, int length) {
        reader.wrap(buffer, offset, length);
        String text = reader.getString(FixTags.TEXT);
        return text == null ? "unknown reason" : text;
    }
}
