package com.lambda.investing.xchange;

import info.bitrich.xchangestream.core.StreamingExchangeFactory;
import info.bitrich.xchangestream.kraken.KrakenStreamingExchange;
import lombok.Getter;
import org.knowm.xchange.ExchangeFactory;
import org.knowm.xchange.ExchangeSpecification;
import org.knowm.xchange.kraken.KrakenExchange;
import org.knowm.xchange.utils.nonce.CurrentTimeIncrementalNonceFactory;
import si.mazi.rescu.SynchronizedValueFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Getter public class KrakenBrokerConnector extends XChangeBrokerConnector {

	private static Map<String, KrakenBrokerConnector> instances = new ConcurrentHashMap<>();

	/**
	 * XChange gives every Exchange object its own (final) nonce factory, and this connector uses two
	 * of them for the same API key (REST {@code exchange} and {@code streamingExchange}, whose
	 * websocket-token call is a private REST call). Each factory drifts ahead of the clock when
	 * bursting, so the other one then sends a lower nonce and Kraken answers
	 * {@code EAPI:Invalid nonce} (knowm/XChange#1347). Both must draw from ONE factory.
	 */
	private static final SynchronizedValueFactory<Long> SHARED_NONCE_FACTORY = new CurrentTimeIncrementalNonceFactory(
			TimeUnit.MILLISECONDS);

	public static class SharedNonceKrakenExchange extends KrakenExchange {
		@Override
		public SynchronizedValueFactory<Long> getNonceFactory() {
			return SHARED_NONCE_FACTORY;
		}
	}

	public static class SharedNonceKrakenStreamingExchange extends KrakenStreamingExchange {
		@Override
		public SynchronizedValueFactory<Long> getNonceFactory() {
			return SHARED_NONCE_FACTORY;
		}
	}

	/**
	 * Each {@code KrakenBrokerConnector} owns its own {@code streamingExchange}/{@code exchange}
	 * (and therefore its own nonce factory). Kraken's REST API rejects a request as
	 * {@code NonceException: EAPI:Invalid nonce} if it sees a nonce lower than one already used for
	 * the same API key, so two independent connector instances sharing one API key must never both
	 * be "live" - the previous implementation always eagerly constructed a brand-new connector (with
	 * its own nonce factory) before consulting the cache, which is not only wasteful but, under
	 * concurrent callers (eg. market-data publisher and trading engine beans initializing around the
	 * same time), race-prone: two threads could each see an empty cache slot and each "win" with a
	 * different object, leaving one caller's requests permanently interleaving nonces against the
	 * other's. Compute-if-absent under a lock so exactly one instance is ever created per key.
	 */
	public static KrakenBrokerConnector getInstance(String apiKey, String secretKey) {
		String key = apiKey + secretKey;
		KrakenBrokerConnector output = instances.get(key);
		if (output != null) {
			return output;
		}
		synchronized (instances) {
			output = instances.get(key);
			if (output == null) {
				output = new KrakenBrokerConnector(apiKey, secretKey);
				instances.put(key, output);
			}
		}
		return output;
	}

	private KrakenBrokerConnector(String apiKey, String secretKey) {
		this.apiKey = apiKey;//tGdJZa9Z7Yjxxxxx+4X63
		this.secretKey = secretKey;//FL8iRtxhh9xxxx
		streamingExchange = StreamingExchangeFactory.INSTANCE.createExchange(SharedNonceKrakenStreamingExchange.class);
		exchange = ExchangeFactory.INSTANCE.createExchange(SharedNonceKrakenExchange.class);
		marketDataService = exchange.getMarketDataService();

		setPrivateAccountInfo();

	}

	/**
	 * Kraken's WS v1 streaming client fires every channel of the {@code ProductSubscription} passed
	 * to {@code connect()} as one burst of "subscribe" frames. With enough instruments this burst
	 * exceeds Kraken's message-rate limit and Kraken silently rejects a random subset of them
	 * ({@code {"event":"subscriptionStatus","status":"error","errorMessage":"Exceeded msg rate"}}),
	 * which looked like some instruments simply never receiving market data. Kraken fully supports
	 * subscribing per pair/channel dynamically after the connection is up, which is exactly what
	 * {@code XChangeMarketDataPublisher}/{@code XChangeTradingEngine} already do right after
	 * {@code connectWebsocket()} returns, so skip the redundant, burst-prone pre-subscription here.
	 */
	@Override
	protected boolean shouldPreSubscribeChannels() {
		return false;
	}

	@Override protected void setPrivateAccountInfo() {
		exchangeSpecification = new SharedNonceKrakenStreamingExchange().getDefaultExchangeSpecification();
		exchangeSpecification.setUserName(userName);
		exchangeSpecification.setApiKey(apiKey);
		exchangeSpecification.setSecretKey(secretKey);

		///recreate with api accounts
		streamingExchange = (KrakenStreamingExchange) StreamingExchangeFactory.INSTANCE
				.createExchange(exchangeSpecification);
		ExchangeSpecification restSpecification = new ExchangeSpecification(SharedNonceKrakenExchange.class);
		restSpecification.setUserName(userName);
		restSpecification.setApiKey(apiKey);
		restSpecification.setSecretKey(secretKey);
		exchange = ExchangeFactory.INSTANCE.createExchange(restSpecification);
		marketDataService = exchange.getMarketDataService();

	}

	public void resetClient() {
		webSocketClient.disconnect().subscribe(() -> logger.info("Disconnected from the Exchange"));
		streamingExchange.disconnect();

		connectWebsocket(lastInstrumentSetSubscribed);
		streamingExchange = StreamingExchangeFactory.INSTANCE.createExchange(SharedNonceKrakenStreamingExchange.class);
		exchange = ExchangeFactory.INSTANCE.createExchange(SharedNonceKrakenExchange.class);
		marketDataService = exchange.getMarketDataService();

	}
}
