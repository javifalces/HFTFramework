package com.lambda.investing.xchange;

import com.lambda.investing.Configuration;
import com.lambda.investing.model.asset.Instrument;
import info.bitrich.xchangestream.core.ProductSubscription;
import info.bitrich.xchangestream.core.StreamingExchange;
import io.reactivex.rxjava3.core.Observable;
import lombok.Getter;
import lombok.Setter;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.knowm.xchange.Exchange;
import org.knowm.xchange.ExchangeSpecification;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.currency.Currency;
import org.knowm.xchange.dto.marketdata.OrderBook;
import org.knowm.xchange.dto.marketdata.Trade;
import org.knowm.xchange.service.marketdata.MarketDataService;

import java.text.NumberFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Getter
@Setter
public abstract class XChangeBrokerConnector {

    protected Logger logger = LogManager.getLogger(XChangeBrokerConnector.class);
    protected StreamingExchange streamingExchange;
    protected Exchange exchange;
    protected ExchangeSpecification exchangeSpecification;

    protected MarketDataService marketDataService;

    protected static NumberFormat NUMBER_FORMAT = NumberFormat
            .getInstance(Locale.US);//US has dot instead of commas in decimals

    protected static Map<String, XChangeBrokerConnector> instances = new ConcurrentHashMap<>();

    private static final int MAX_CONNECT_RETRIES = 3;

    protected String userName, apiKey, secretKey;

    protected abstract void setPrivateAccountInfo();

    public abstract void resetClient();

    protected static Map<String, Currency> stringToCurrency = new HashMap<>();
    protected static Map<String, CurrencyPair> stringToCurrencyPair = new HashMap<>();
    protected StreamingExchange webSocketClient;
    protected Map<String, Instrument> symbolToInstrument = new ConcurrentHashMap<>();
    protected List<CurrencyPair> pairs = new ArrayList<>();
    Map<CurrencyPair, Instrument> currencyPairToInstrument = new HashMap<>();
    Set<Instrument> lastInstrumentSetSubscribed = null;

    /**
     * Whether {@link #connectWebsocket} should eagerly pre-subscribe every public/private channel
     * for every pair in the single {@code connect(ProductSubscription)} call.
     * <p>
     * Both {@code XChangeMarketDataPublisher} (book/trades) and {@code XChangeTradingEngine}
     * (userTrades/orderChanges) already subscribe individually per pair right after
     * {@code connectWebsocket()} returns, so this pre-subscription is redundant by construction.
     * For exchanges whose streaming client fires the whole {@code ProductSubscription} as one
     * burst of "subscribe" websocket frames, doing this for every channel x every pair can exceed
     * the exchange's message-rate limit once the instrument count grows, causing a random subset
     * of pairs to be silently dropped (e.g. Kraken replies {@code "Exceeded msg rate"}). Subclasses
     * for such exchanges should override this to {@code false} and rely solely on the explicit
     * per-pair subscriptions performed by the callers above.
     */
    protected boolean shouldPreSubscribeChannels() {
        return true;
    }

    public static Currency getCurrency(String currency) {
        return getCurrency(currency, true);
    }

    public static Currency getSearchCurrency(boolean startFirst, String symbol) {
        if (startFirst) {
            for (Currency currency : Currency.getAvailableCurrencies()) {
                if (symbol.startsWith(currency.getCurrencyCode())) {
                    stringToCurrency.put(symbol, currency);
                    return currency;
                }
            }
        } else {
            for (Currency currency : Currency.getAvailableCurrencies()) {
                if (symbol.endsWith(currency.getCurrencyCode())) {
                    stringToCurrency.put(symbol, currency);
                    return currency;
                }
            }
        }
        return null;
    }

    public static Currency getCurrency(String currency, boolean printError) {
        if (stringToCurrency.containsKey(currency.toUpperCase())) {
            return stringToCurrency.get(currency.toUpperCase());
        } else {
            for (Currency currencyIteration : Currency.getAvailableCurrencies()) {
                stringToCurrency.put(currencyIteration.getCurrencyCode().toUpperCase(), currencyIteration);
            }
            Currency currencyOut = stringToCurrency.get(currency.toUpperCase());
            if (currencyOut == null && printError) {
                System.err.println(Configuration.formatLog("Currency {} not found!!!", currency));
            }
            return currencyOut;
        }
    }


    /**
     * @param instrumentPk BTCUSDT_coinbase
     * @return
     */
    public static CurrencyPair getCurrencyPair(String instrumentPk) {
        // Prefer the registered Instrument (symbol + declared quote currency) when available: it lets us
        // split base/quote exactly instead of guessing via Currency.getAvailableCurrencies() prefix/suffix
        // scanning below, which silently mismatches (e.g. AVAXEUR -> AVA/EUR) or fails outright for
        // currencies unknown to XChange's static currency list (e.g. newly listed tokens like WLFI).
        Instrument instrument = Instrument.getInstrument(instrumentPk);
        if (instrument != null && instrument.getSymbol() != null && instrument.getCurrency() != null) {
            String symbolUpper = instrument.getSymbol().toUpperCase();
            String quoteCode = instrument.getCurrency().name().toUpperCase();
            if (symbolUpper.endsWith(quoteCode) && symbolUpper.length() > quoteCode.length()) {
                String baseCode = symbolUpper.substring(0, symbolUpper.length() - quoteCode.length());
                //Kraken futures perpetuals, eg. PF_XBTUSD -> BTC/USD
                if (baseCode.startsWith("PF_")) {
                    baseCode = baseCode.substring(3).replace("XBT", "BTC");
                }
                Currency currencyBaseObj = Currency.getInstance(baseCode);
                Currency currencyQuoteObj = Currency.getInstance(quoteCode);
                return new CurrencyPair(currencyBaseObj, currencyQuoteObj);
            }
        }

        String instrumentSymbol = instrumentPk.toUpperCase();
        if (instrumentPk.contains("_")) {
            instrumentSymbol = instrumentPk.split("_")[0].toUpperCase();
        }
        Currency currencyBaseObj = getSearchCurrency(true, instrumentSymbol);
        Currency currencyQuoteObj = getSearchCurrency(false, instrumentSymbol);
        if (currencyBaseObj != null && currencyQuoteObj != null) {
            CurrencyPair pair = new CurrencyPair(currencyBaseObj, currencyQuoteObj);
            return pair;
        }
        System.err.println(Configuration.formatLog("Currency pair {} not found!!!", instrumentPk));
        return null;

    }

    /**
     * Called before each market data subscription. No-op by default: {@link StreamingExchange#isAlive()} is not
     * reliable on every exchange (see {@link #isAlive}).
     */
    public void awaitConnection() {
    }

    public Observable<Trade> getTrades(CurrencyPair currencyPair) {
        return webSocketClient.getStreamingMarketDataService().getTrades(currencyPair);
    }

    public Observable<OrderBook> getOrderBook(CurrencyPair currencyPair) {
        return webSocketClient.getStreamingMarketDataService().getOrderBook(currencyPair);
    }

    /**
     * Returns only the last {@code visibleChars} characters of a secret, for safe logging
     * (never log full API secrets/private keys).
     */
    protected static String lastChars(String secret, int visibleChars) {
        if (secret == null) {
            return "null";
        }
        if (secret.length() <= visibleChars) {
            return secret;
        }
        return secret.substring(secret.length() - visibleChars);
    }


    /**
     * Safe wrapper around {@link StreamingExchange#isAlive()}.
     * <p>
     * Some implementations (e.g. {@code BinanceStreamingExchange}) throw a {@link NullPointerException}
     * when {@code isAlive()} is invoked before the underlying streaming service has ever been created,
     * i.e. before the first successful {@code connect()}. In that situation the exchange is simply not
     * connected, so treat the NPE as "not alive" instead of propagating it.
     */
    protected static boolean isAlive(StreamingExchange streamingExchange) {
        try {
            return streamingExchange.isAlive();
        } catch (NullPointerException e) {
            return false;
        }
    }

    /**
     * Whether the connected exchange (including its authenticated user-data channels, when an
     * API key is set) is reporting itself as alive. Callers that need authenticated channels
     * (e.g. user trades/order changes) should check this before subscribing: a successful
     * {@link #connectWebsocket} does not guarantee the authenticated login has completed, since
     * Binance's user-data-stream login happens asynchronously right after the socket connects.
     */
    public boolean isConnectionAlive() {
        return isAlive(this.getStreamingExchange());
    }

    /**
     * Connects the websocket subscribing to public (market data) and, when needed, authenticated
     * (user data: orders/userTrades/balances) channels.
     * <p>
     * Authenticated channels require Binance to open a user-data-stream (listenKey), which is only
     * needed by trading engines that listen to order/trade updates. Market-data-only publishers
     * must not request them to avoid unnecessary private API calls (and failures on accounts/keys
     * that cannot open a user-data-stream).
     */
    public synchronized void connectWebsocket(Set<Instrument> instrumentSet) {

        if (instrumentSet == null || instrumentSet.isEmpty()) {
            logger.warn("connectWebsocket() called with empty instrument set");
            return;
        }

        if (lastInstrumentSetSubscribed != null && lastInstrumentSetSubscribed.containsAll(instrumentSet)
                && isAlive(this.getStreamingExchange())) {
            logger.info("connectWebsocket() called with same instrument set and websocket is alive, returning");
            return;
        }

        logger.info("Connecting {} : userName={} apiKey={} secretKey=***{}", getClass().getSimpleName(),
                userName, apiKey, lastChars(secretKey, 4));
        System.out.println(Configuration.formatLog("Connecting {} : userName={} apiKey={} secretKey=***{}",
                getClass().getSimpleName(), userName, apiKey, lastChars(secretKey, 4)));


        if (lastInstrumentSetSubscribed != null) {
            if (lastInstrumentSetSubscribed.containsAll(instrumentSet)) {
                if (isAlive(this.getStreamingExchange())) {
                    return;
                }
            } else {
                instrumentSet.addAll(lastInstrumentSetSubscribed);
            }
        }


        StringBuilder symbolsList = new StringBuilder();
        ProductSubscription.ProductSubscriptionBuilder productSubscriptionBuilder = ProductSubscription.create();

        for (Instrument instrument : instrumentSet) {
            symbolsList.append(instrument.getPrimaryKey().toLowerCase());
            symbolToInstrument.put(instrument.getSymbol().toLowerCase(), instrument);
            symbolsList.append(',');

            CurrencyPair currencyPair = XChangeBrokerConnector.getCurrencyPair(instrument.getPrimaryKey());
            // connectWebsocket() can be invoked more than once on the same shared/singleton connector
            // (e.g. once from the market data publisher and once from the trading engine, or again when
            // isAlive() falsely reports "not alive" - see isAlive() javadoc). Guard against re-adding the
            // same pair, otherwise every subsequent call duplicates the subscriptions (and, downstream,
            // every onUserTrades/onOrderChange/getTrades/getOrderBook subscription attempt) for each pair.
            if (!pairs.contains(currencyPair)) {
                pairs.add(currencyPair);
            }
            currencyPairToInstrument.put(currencyPair, instrument);

            if (shouldPreSubscribeChannels()) {
                // Only subscribe to the channels actually consumed (market data + user order/trade updates).
                // NOTE: avoid ProductSubscriptionBuilder#addAll(): it also subscribes to funding rates and
                // balances, which are unused here and, for funding rates on Binance spot pairs, NPE because
                // the spot exchange has no BinanceFuturesAuthenticated REST client configured.
                productSubscriptionBuilder.addOrderbook(currencyPair);
                productSubscriptionBuilder.addTrades(currencyPair);
                productSubscriptionBuilder.addUserTrades(currencyPair);
                productSubscriptionBuilder.addOrders(currencyPair);
            }
        }

        logger.info("subscribing to websocket on symbols {}", symbolsList.toString());

        webSocketClient = this.getStreamingExchange();
        if (webSocketClient == null) {
            logger.error("webSocketClient is null");
            return;
        }

        if (!isAlive(webSocketClient)) {
            connect(webSocketClient, productSubscriptionBuilder);

            // Don't return until the websocket is actually up: connect(...) above can return before the
            // underlying connection is fully established, so callers subscribing right after connectWebsocket()
            // would otherwise race with the connection handshake.
            int retries = 0;
            while (!isAlive(webSocketClient)) {
                if (retries >= MAX_CONNECT_RETRIES) {
                    String errorMsg = Configuration.formatLog(
                            "Cant connect {} websocket after {} retries : userName={} apiKey={}",
                            getClass().getSimpleName(), MAX_CONNECT_RETRIES, userName, apiKey);
                    logger.error(errorMsg);
                    System.out.println(errorMsg);
                    throw new IllegalStateException(errorMsg);
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    logger.warn("interrupted waiting for websocket to connect");
                    return;
                }
                retries++;
            }
        }


        logger.info("Connected {} : userName={} apiKey={} secretKey=***{}", getClass().getSimpleName(),
                userName, apiKey, lastChars(secretKey, 4));
        System.out.println(Configuration.formatLog("Connected {} : userName={} apiKey={} secretKey=***{}",
                getClass().getSimpleName(), userName, apiKey, lastChars(secretKey, 4)));

        lastInstrumentSetSubscribed = instrumentSet;
    }

    /**
     * Connects a (possibly already connected) {@link StreamingExchange}, tolerating implementations
     * whose {@link StreamingExchange#isAlive()} unreliably reports {@code false} for an already
     * connected exchange.
     * <p>
     * {@code BinanceStreamingExchange.isAlive()} requires the authenticated user-data services to be
     * non-null and authorized once an API key is set; those services are only created when the
     * {@code ed25519} exchange-specific parameter is enabled, which this connector does not set. As a
     * result {@code isAlive()} can NPE (see {@link #isAlive}) right after a successful connect, making
     * this method believe a (re)connect is needed. Since the underlying exchange only supports a single
     * connection, retrying then throws {@link UnsupportedOperationException}, which is safe to ignore:
     * it means the exchange is already connected (e.g. shared singleton with the market data publisher).
     */
    private void connect(StreamingExchange streamingExchange,
                         ProductSubscription.ProductSubscriptionBuilder productSubscriptionBuilder) {
        try {
            streamingExchange.connect(productSubscriptionBuilder.build()).blockingAwait();
        } catch (UnsupportedOperationException e) {
            logger.warn("{} is already connected (isAlive() falsely reported not-alive): {}",
                    streamingExchange.getClass().getSimpleName(), e.getMessage());
        }
    }

}
