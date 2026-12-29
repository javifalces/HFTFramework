package com.lambda.investing.xchange;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import info.bitrich.xchangestream.core.ProductSubscription;
import info.bitrich.xchangestream.core.StreamingExchangeFactory;
import info.bitrich.xchangestream.krakenfutures.KrakenFuturesStreamingExchange;
import info.bitrich.xchangestream.krakenfutures.dto.KrakenFuturesStreamingOrderBookDeltaResponse.KrakenFuturesStreamingSide;
import info.bitrich.xchangestream.krakenfutures.dto.KrakenFuturesStreamingTradeResponse;
import info.bitrich.xchangestream.krakenfutures.dto.KrakenFuturesStreamingTradeResponse.KrakenFuturesStreamingType;
import info.bitrich.xchangestream.service.netty.NettyStreamingService;
import info.bitrich.xchangestream.service.netty.StreamingObjectMapperHelper;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Observable;
import lombok.Getter;
import org.knowm.xchange.ExchangeFactory;
import org.knowm.xchange.ExchangeSpecification;
import org.knowm.xchange.currency.CurrencyPair;
import org.knowm.xchange.derivative.FuturesContract;
import org.knowm.xchange.dto.marketdata.OrderBook;
import org.knowm.xchange.dto.marketdata.Trade;
import org.knowm.xchange.instrument.Instrument;
import org.knowm.xchange.krakenfutures.KrakenFuturesExchange;
import org.knowm.xchange.utils.nonce.CurrentTimeIncrementalNonceFactory;
import si.mazi.rescu.SynchronizedValueFactory;

import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Kraken Futures linear perpetuals (PF_*). XChange identifies them as {@link FuturesContract}, the rest of the
 * connector keeps using {@link CurrencyPair} as key: convert with {@link #toContract}.
 */
@Getter
public class KrakenFuturesBrokerConnector extends XChangeBrokerConnector {

    private static Map<String, KrakenFuturesBrokerConnector> instances = new ConcurrentHashMap<>();

    //REST and streaming exchanges share the API key, so they must share the nonce (see KrakenBrokerConnector)
    private static final SynchronizedValueFactory<Long> SHARED_NONCE_FACTORY = new CurrentTimeIncrementalNonceFactory(
            TimeUnit.MILLISECONDS);

    private static final int MAX_FRAME_LENGTH = 8 * 1024 * 1024;
    private static final long RECONNECT_TIMEOUT_MS = 60_000L;

    static {
        StreamingObjectMapperHelper.getObjectMapper()
                .addMixIn(KrakenFuturesStreamingTradeResponse.class, TradeQuantityMixin.class);
    }

    //XChange 5.2.5 maps the trade quantity from "qyt", Kraken sends "qty".
    //Its type enum also misses values such as "partialLiquidation", and one failure ends the trade subscription.
    abstract static class TradeQuantityMixin {
        TradeQuantityMixin(@JsonProperty("feed") String feed, @JsonProperty("product_id") String productId,
                           @JsonProperty("uid") String uid, @JsonProperty("side") KrakenFuturesStreamingSide side,
                           @JsonProperty("type") @JsonDeserialize(using = LenientTradeTypeDeserializer.class)
                           KrakenFuturesStreamingType type, @JsonProperty("seq") Long seq,
                           @JsonProperty("time") Date time, @JsonProperty("price") BigDecimal price,
                           @JsonProperty("qty") BigDecimal qty) {
        }
    }

    //not JsonFormat.Feature.READ_UNKNOWN_ENUM_VALUES_AS_NULL: needs Jackson 2.15, some engines run 2.12
    static class LenientTradeTypeDeserializer extends JsonDeserializer<KrakenFuturesStreamingType> {
        @Override
        public KrakenFuturesStreamingType deserialize(JsonParser parser, DeserializationContext context)
                throws IOException {
            String value = parser.getValueAsString();
            for (KrakenFuturesStreamingType type : KrakenFuturesStreamingType.values()) {
                if (type.name().equals(value)) {
                    return type;
                }
            }
            return null;
        }
    }

    public static class SharedNonceKrakenFuturesExchange extends KrakenFuturesExchange {
        @Override
        public SynchronizedValueFactory<Long> getNonceFactory() {
            return SHARED_NONCE_FACTORY;
        }
    }

    public static class SharedNonceKrakenFuturesStreamingExchange extends KrakenFuturesStreamingExchange {
        @Override
        public SynchronizedValueFactory<Long> getNonceFactory() {
            return SHARED_NONCE_FACTORY;
        }

        private Consumer<Object> stateListener;

        @Override
        public Completable connect(ProductSubscription... args) {
            Completable connection = super.connect(args);
            raiseMaxFrameLength(this);
            //the streaming service only exists from here on
            if (stateListener != null) {
                connectionStateObservable().subscribe(stateListener::accept);
                reconnectFailure().subscribe(stateListener::accept);
            }
            return connection;
        }
    }

    //XChange 5.2.5 keeps netty's 64KB frame limit and offers no setting: the book snapshot is bigger, which drops the
    //connection in a loop. Must run after the streaming service is created and before connect is subscribed.
    static void raiseMaxFrameLength(KrakenFuturesStreamingExchange streamingExchange) {
        try {
            Field service = KrakenFuturesStreamingExchange.class.getDeclaredField("streamingService");
            service.setAccessible(true);
            Field maxFrameLength = NettyStreamingService.class.getDeclaredField("maxFramePayloadLength");
            maxFrameLength.setAccessible(true);
            maxFrameLength.setInt(service.get(streamingExchange), MAX_FRAME_LENGTH);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cant raise Kraken Futures websocket frame limit", e);
        }
    }

    public static KrakenFuturesBrokerConnector getInstance(String apiKey, String secretKey) {
        return instances.computeIfAbsent(apiKey + secretKey,
                key -> new KrakenFuturesBrokerConnector(apiKey, secretKey));
    }

    private KrakenFuturesBrokerConnector(String apiKey, String secretKey) {
        //blank keys (public market data only) break XChange's request signer
        this.apiKey = apiKey == null || apiKey.isBlank() ? null : apiKey;
        this.secretKey = secretKey == null || secretKey.isBlank() ? null : secretKey;
        setPrivateAccountInfo();
    }

    public static FuturesContract toContract(CurrencyPair currencyPair) {
        return new FuturesContract(currencyPair, "PERP");
    }

    //XChange registers a channel subscribed while disconnected with a dead emitter: it never delivers, not even
    //after the automatic reconnection
    @Override
    public void awaitConnection() {
        if (isAlive(webSocketClient)) {
            return;
        }
        logger.warn("Kraken Futures websocket is down, waiting for reconnection before subscribing");
        long deadline = System.currentTimeMillis() + RECONNECT_TIMEOUT_MS;
        while (!isAlive(webSocketClient)) {
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("Kraken Futures websocket not reconnected");
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted waiting for Kraken Futures reconnection", e);
            }
        }
    }

    @Override
    public Observable<Trade> getTrades(CurrencyPair currencyPair) {
        Instrument contract = toContract(currencyPair);
        return webSocketClient.getStreamingMarketDataService().getTrades(contract);
    }

    @Override
    public Observable<OrderBook> getOrderBook(CurrencyPair currencyPair) {
        Instrument contract = toContract(currencyPair);
        return webSocketClient.getStreamingMarketDataService().getOrderBook(contract);
    }

    @Override
    protected boolean shouldPreSubscribeChannels() {
        return false;
    }

    @Override
    protected void setPrivateAccountInfo() {
        exchangeSpecification = specification(new SharedNonceKrakenFuturesStreamingExchange());
        streamingExchange = StreamingExchangeFactory.INSTANCE.createExchange(exchangeSpecification);
        logConnectionChanges((SharedNonceKrakenFuturesStreamingExchange) streamingExchange);
        exchange = ExchangeFactory.INSTANCE.createExchange(specification(new SharedNonceKrakenFuturesExchange()));
        marketDataService = exchange.getMarketDataService();
    }

    private void logConnectionChanges(SharedNonceKrakenFuturesStreamingExchange streaming) {
        streaming.stateListener = event -> logger.warn("Kraken Futures websocket: {}", String.valueOf(event));
    }

    private ExchangeSpecification specification(KrakenFuturesExchange prototype) {
        ExchangeSpecification specification = prototype.getDefaultExchangeSpecification();
        specification.setUserName(userName);
        specification.setApiKey(apiKey);
        specification.setSecretKey(secretKey);
        return specification;
    }

    @Override
    public synchronized void resetClient() {
        if (webSocketClient != null && isAlive(webSocketClient)) {
            webSocketClient.disconnect().subscribe(() -> logger.info("Disconnected from the Exchange"));
        }
        //the new exchange must exist before connecting: its services are only created by connect()
        setPrivateAccountInfo();
        connectWebsocket(lastInstrumentSetSubscribed);
    }
}
