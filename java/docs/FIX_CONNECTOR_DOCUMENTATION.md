# FIX Connector

`FixEngine` bridges a FIX venue to the framework's ZeroMQ market-data and order channels. The
algorithm process remains unchanged: configure it with `ZeroMqMarketDataConnector` and
`ZeroMqTradingEngineConnector`, and use the matching ports from `FixEngine/application.properties`.
Market-data subscriptions and order routing share one FIX session.

## Build and run

From `java/`, build the runnable executable and its dependencies:

```shell
mvn -pl executables/FixEngine -am package
```

Copy `executables/FixEngine/target/FixEngine.jar`, `executables/FixEngine/application.properties`,
and `start.sh` or `start.bat` to the deployment directory. Set the required FIX identity and endpoint
properties, then launch the script. A local FIX acceptor must be available at the
configured host and port. Artio requires Java 17 module access; the packaged JAR declares the
`jdk.internal.misc` export and opens required by Artio/Agrona.

## Configuration

The executable includes defaults in `src/main/resources/fix-defaults.properties`; an
`application.properties` in the working directory overrides them. At minimum configure:

```properties
fix.version=FIX44
fix.host=localhost
fix.port=9880
fix.senderCompId=CLIENT
fix.targetCompId=BROKER
```

`fix.version` accepts `FIX42`, `FIX44`, or `FIX50SP2`. Configure `fix.senderSubId`,
`fix.targetSubId`, `fix.username`, `fix.password`, and `fix.account` when required by the venue.
Session and market-data options include `fix.heartbeatSeconds`, `fix.resetSeqNumOnLogon`,
`fix.logonTimeoutMs`, `fix.reconnectMs`, `fix.marketDataDepth`, `fix.marketDataIncremental`,
`fix.marketDataSubscribeTrades`, and `fix.logDir`. `fix.instrument.symbol`,
`fix.instrument.market`, and `fix.instrument.isin` describe
the instrument subscribed by this executable; add instruments to `fix_instruments.xml` to subscribe
to additional products.

The executable publishes depth and trades on `fix.marketdata.port` (default `688`). It receives
order requests on `fix.tradeengine.port` (default `699`) and publishes execution reports on
`fix.executionreport.port` (default `700`). Configure the algorithm's ZeroMQ endpoints to match.
The execution-report and order-request channels use an elevated high-water mark to protect trading
messages from ZeroMQ backpressure.

The dictionaries and adapters cover standard FIX messages needed for logon, orders, execution
reports, and market data. Venue-specific custom fields and behavior are not configured here;
implement them in the FIX message adapter or connector extension point.

## Request for quote (RFQ)

The trading connector bridges FIX quoting messages to the framework RFQ models (published on the execution report channel):

| FIX message | Direction | Framework model |
|---|---|---|
| `QuoteRequest` (R) | venue → engine | `RequestForQuote` (`QuoteReqID` → `rfqId`, `Side` → client verb, `OrderQty` → quantity) |
| `QuoteStatusReport` (AI, FIX 4.4+) | venue → engine | `RequestForQuoteReport` (`QuoteStatus` 0/21/22 → `Done`, 11 → `Covered`, 1-7/9/17 → `TradedAway`; pending statuses are ignored) |
| `Quote` (S) | engine → venue | `RequestForQuoteResponse` with status `Accept` (price on `OfferPx` if the client buys, `BidPx` if it sells, both if the side is unknown) |
| `QuoteCancel` (Z, `QuoteCancelType=5`) | engine → venue | `RequestForQuoteResponse` with status `Reject` |

Instruments in `fix_instruments.xml` are used to map the FIX `Symbol`/`SecurityID` of incoming requests.
