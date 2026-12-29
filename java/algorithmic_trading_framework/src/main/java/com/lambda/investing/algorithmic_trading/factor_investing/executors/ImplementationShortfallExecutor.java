package com.lambda.investing.algorithmic_trading.factor_investing.executors;

import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import com.lambda.investing.algorithmic_trading.Algorithm;
import com.lambda.investing.algorithmic_trading.AlgorithmConnectorConfiguration;
import com.lambda.investing.algorithmic_trading.time_service.TimeServiceIfc;
import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.trading.ExecutionReport;
import com.lambda.investing.model.trading.ExecutionReportStatus;
import com.lambda.investing.model.trading.OrderRequest;
import com.lambda.investing.model.trading.Verb;
import lombok.Getter;

/**
 * Implementation Shortfall (IS) Executor.
 * <p>
 * Implementation Shortfall minimises the difference between the <em>decision price</em>
 * (the midprice at the moment {@link #increasePosition} is called) and the final
 * volume-weighted average fill price.  The algorithm balances two opposing costs:
 * <ul>
 *   <li><b>Market-impact cost</b> – trading too aggressively moves the market against you.</li>
 *   <li><b>Timing risk</b> – waiting too long exposes you to adverse price movement.</li>
 * </ul>
 *
 * <h3>Strategy</h3>
 * A single order is placed at an urgency-weighted price between the passive side (arrival
 * midprice) and the aggressive side (best ask/bid).  The effective urgency grows with:
 * <ol>
 *   <li>Base urgency set by the caller ({@code baseUrgency}).</li>
 *   <li>Time elapsed as a fraction of {@code totalDurationMs}.</li>
 *   <li>Adverse midprice movement (market moving against us accelerates urgency).</li>
 * </ol>
 * The order price is recalculated on every depth update and the active order is modified
 * when the effective urgency changes materially (by at least one price tick).
 *
 * <h3>Parameters</h3>
 * <ul>
 *   <li>{@code baseUrgency} [0, 1]: 0 = initially very passive (arrival price), 1 = immediately aggressive.</li>
 *   <li>{@code totalDurationMs}: the execution must complete within this window.</li>
 * </ul>
 *
 * <h3>Price formula (default {@link ModificationLimitMode#NONE})</h3>
 * <pre>
 * timeFraction     = min(elapsedMs / totalDurationMs, 1)
 * timeUrgency      = baseUrgency + timeFraction * (1 - baseUrgency)
 * adverseBoost     = max(signedMidMove / spread, 0)     // buy: mid - decisionMid, sell: decisionMid - mid
 * effectiveUrgency = min(timeUrgency + adverseBoost, 1)
 * buy price        = currentMid + effectiveUrgency * spread
 * sell price       = currentMid - effectiveUrgency * spread
 * </pre>
 * A price that reaches or crosses the opposite best (buy &gt;= ask, sell &lt;= bid) is sent as is, i.e. it
 * executes aggressively; otherwise it is capped by the modification limit. At
 * {@code elapsed >= totalDurationMs} the passive order is cancelled and a market order for the remaining
 * quantity is sent, so the execution always completes. Rate limit (HTTP 429) rejections pause the execution with
 * an exponential backoff (2 s up to 30 s) and are retried on a later depth update, without consuming the reject
 * retries; the safety timeout still applies. Modifications are sent only if the new price differs by at
 * least one tick, at most once per {@code minModifyIntervalMs}, and only against a broker-confirmed order.
 *
 * <h3>Examples: baseUrgency = 0.1, totalDurationMs = 60000 (1 min)</h3>
 * Book at decision time: bid 99.95, ask 100.05, mid 100.00, spread 0.10, tick 0.01, mode NONE.
 * <p>
 * <b>1. Static market, BUY</b> (mid and spread do not move; only time raises the urgency)
 * <table border="1">
 *   <caption>Static market, buy</caption>
 *   <tr><th>elapsed</th><th>timeFraction</th><th>effectiveUrgency</th><th>order price</th><th>comment</th></tr>
 *   <tr><td>0 s</td><td>0.00</td><td>0.100</td><td>100.01</td><td>passive, just above mid (below ask 100.05)</td></tr>
 *   <tr><td>15 s</td><td>0.25</td><td>0.325</td><td>100.03</td><td>still passive, joins the spread</td></tr>
 *   <tr><td>30 s</td><td>0.50</td><td>0.550</td><td>100.06</td><td>&gt;= ask: crosses, fills as aggressive</td></tr>
 *   <tr><td>45 s</td><td>0.75</td><td>0.775</td><td>100.08</td><td>crossing, even more aggressive</td></tr>
 *   <tr><td>60 s</td><td>1.00</td><td>1.000</td><td>100.10</td><td>deadline: cancel + market order for the remainder</td></tr>
 * </table>
 * <p>
 * <b>2. Static market, SELL</b> (mirrored): 0 s -&gt; 99.99, 15 s -&gt; 99.97, 30 s -&gt; ~99.94 (crosses bid 99.95),
 * 45 s -&gt; ~99.92, 60 s -&gt; 99.90 and market order.
 * <p>
 * <b>3. Adverse move, BUY at t = 0 s+</b>: the market rises to bid 99.98 / ask 100.08 / mid 100.03.
 * adverseBoost = (100.03 - 100.00) / 0.10 = 0.3, so urgency = 0.1 + 0.3 = 0.4 and the price becomes
 * 100.03 + 0.4 * 0.10 = 100.07 (instead of 100.01 + 0.03 following the mid). The order chases the market,
 *  but is still below the new ask 100.08, so it remains passive. A mid rise of +0.09 or more (boost &gt;= 0.9, plus
 * the base 0.1) caps urgency at 1.0 and the order is priced a full spread beyond the mid.
 * <p>
 * <b>4. Favourable move, BUY</b>: the market falls to mid 99.97 (bid 99.92 / ask 100.02). The boost is clamped
 * to 0 (no negative urgency), so urgency stays 0.1 and the price is 99.97 + 0.1 * 0.10 = 99.98: the order simply
 * follows the mid down and buys cheaper than the decision price.
 * <p>
 * <b>5. Adverse move combined with time, BUY</b>: at 30 s (timeUrgency 0.55) the mid is 100.02 (boost 0.2):
 * urgency = 0.75, price = 100.02 + 0.75 * 0.10 = 100.095 -&gt; 100.10, which crosses the ask and fills at once.
 * <p>
 * <b>6. Limited modes</b>: with {@link ModificationLimitMode#BEST} the anchor is this side's best (bid 99.95 for a
 * buy) and the price is {@code bid + urgency * (spread + tick)}; while passive it never exceeds the best bid
 * (minus {@code ticksBeforeLimit} ticks), e.g. 99.95 at t = 0 s with 0 ticks. {@code LIMIT_PRICE} and {@code MID}
 * bound a passive order by the caller's limit price and the current mid respectively, and use
 * {@code |limitPrice - mid| + tick} (LIMIT_PRICE) or {@code spread + tick} (MID) as the maximum distance to travel.
 */
public class ImplementationShortfallExecutor extends AbstractExecutor {

    // Configuration
    private static final long SAFETY_MARGIN_MS = 30_000;
    private final long totalDurationMs;
    private final double baseUrgency; // [0, 1]
    private boolean verbose = false; // enables the per-tick "effectiveUrgency increased" log

    public boolean isVerbose() {
        return verbose;
    }

    public void setVerbose(boolean verbose) {
        this.verbose = verbose;
    }

    // Execution state
    private long executionStartTimestampMs;
    private Verb currentVerb;
    private double currentQuantity;
    private double decisionMidPrice; // midprice at time of increasePosition call

    // Fill tracking
    private double totalFilledQuantity;
    private double totalFilledValue;

    // Active order tracking
    private String activeClientOrderId;
    private String activeConfirmedClientOrderId;
    private double activeOrderPrice;
    private double lastLoggedCrossingPrice = Double.NaN;

    // Execution duration statistics (ms)
    private long completedExecutions;
    private long totalExecutionDurationMs;
    private int modifyCount;
    private boolean modifiesDisabled;

    // Throttle: price chases on tiny-tick assets produced 1000+ modifies per 30 min order
    public static final long DEFAULT_MIN_MODIFY_INTERVAL_MS = 1_000;
    private long minModifyIntervalMs = DEFAULT_MIN_MODIFY_INTERVAL_MS;
    private long lastModifyTimestampMs = Long.MIN_VALUE;

    public void setMinModifyIntervalMs(long minModifyIntervalMs) {
        this.minModifyIntervalMs = Math.max(0, minModifyIntervalMs);
    }

    public static final int DEFAULT_MAX_REJECT_RETRIES = 3;
    private int maxRejectRetries = DEFAULT_MAX_REJECT_RETRIES;
    private int rejectRetryCount;
    // Order id the last request modified; null when the last request was a new order
    private String lastRequestModifiedId;
    // Every order of the current execution: a replaced order can still fill while its modify is in flight
    private final Set<String> executionOrderIds = ConcurrentHashMap.newKeySet();
    private boolean marketForced;

    // Rate limit (429) backoff
    public static final long MAX_RATE_LIMIT_BACKOFF_MS = 30_000;
    private int rateLimitCount;
    private ExecutionReport rateLimitedReport; // rejection waiting to be retried
    private long retryAtMs;
    private String lastCancelId;
    private int cancelRateLimitCount;
    private long cancelRetryAtMs; // 0 = no cancel waiting to be retried

    /**
     * Limit on how aggressive the order price may get when it is modified.
     * The cap is moved {@code ticksBeforeLimit} ticks back (less aggressive) from the reference.
     */
    public enum ModificationLimitMode {
        /**
         * Legacy behaviour: up to opposite best +/- 1 tick, market forced at deadline.
         */
        NONE,
        /**
         * Never beyond the limit price passed to increasePosition.
         */
        LIMIT_PRICE,
        /**
         * Never beyond this side's best (best bid for buy, best ask for sell).
         */
        BEST,
        /**
         * Never beyond the current midprice.
         */
        MID
    }

    @Getter
    private ModificationLimitMode modificationLimitMode = ModificationLimitMode.NONE;
    @Getter
    private int ticksBeforeLimit = 0;

    @Getter
    private double limitPrice = Double.NaN;

    public void setModificationLimit(ModificationLimitMode mode, int ticksBeforeLimit) {
        if (mode == null) throw new IllegalArgumentException("mode must not be null");
        if (ticksBeforeLimit < 0) throw new IllegalArgumentException("ticksBeforeLimit must be >= 0");
        this.modificationLimitMode = mode;
        this.ticksBeforeLimit = ticksBeforeLimit;
    }


    /**
     * Most aggressive price allowed: a maximum for buys, a minimum for sells.
     * NONE (or an invalid reference) falls back to opposite best +/- 1 tick.
     */
    private double getPriceBoundary() {
        boolean buy = currentVerb == Verb.Buy;
        double reference;
        switch (modificationLimitMode) {
            case LIMIT_PRICE:
                reference = limitPrice;
                break;
            case BEST:
                reference = buy ? lastDepth.getBestBid() : lastDepth.getBestAsk();
                break;
            case MID:
                reference = lastDepth.getMidPrice();
                break;
            default:
                reference = Double.NaN;
        }
        if (Double.isNaN(reference) || reference <= 0) {
            double best = buy ? lastDepth.getBestAsk() : lastDepth.getBestBid();
            return instrument.roundPrice(buy ? best + instrument.getPriceTick() : best - instrument.getPriceTick());
        }
        double offset = ticksBeforeLimit * instrument.getPriceTick();
        return instrument.roundPrice(buy ? reference - offset : reference + offset);
    }

    public void setMaxRejectRetries(int maxRejectRetries) {
        if (maxRejectRetries < 0) throw new IllegalArgumentException("maxRejectRetries must be >= 0");
        this.maxRejectRetries = maxRejectRetries;
    }

    public int getMaxRejectRetries() {
        return maxRejectRetries;
    }

    private String avgExecutionTimeDescription() {
        return completedExecutions == 0 ? "n/a"
                : String.format("%.0f ms (over %d executions)",
                (double) totalExecutionDurationMs / completedExecutions, completedExecutions);
    }

    public ImplementationShortfallExecutor(TimeServiceIfc timeServiceIfc, String algorithmInfo,
                                           Instrument instrument,
                                           AlgorithmConnectorConfiguration algorithmConnectorConfiguration,
                                           long totalDurationMs, double baseUrgency) {
        super(timeServiceIfc, algorithmInfo, instrument, algorithmConnectorConfiguration);
        if (baseUrgency < 0.0 || baseUrgency > 1.0) {
            throw new IllegalArgumentException("baseUrgency must be in [0, 1]");
        }
        if (totalDurationMs <= 0) throw new IllegalArgumentException("totalDurationMs must be positive");
        this.totalDurationMs = totalDurationMs;
        this.baseUrgency = baseUrgency;
        setTimeoutIsExecutingMs(this.timeoutIsExecutingMs);
    }

    /**
     * The safety timeout must outlive the execution window plus a margin for the forced market order;
     * otherwise it cancels the order at timeout and the remaining quantity is never executed.
     */
    @Override
    public void setTimeoutIsExecutingMs(long timeoutIsExecutingMs) {
        super.setTimeoutIsExecutingMs(Math.max(timeoutIsExecutingMs, totalDurationMs + SAFETY_MARGIN_MS));
    }

    @Override
    public boolean increasePosition(long timestamp, Verb verb, double quantity, double price) {
        if (isExecuting) {
            long elapsedMs = (timestamp - isExecutingSince.getTime());
            logger.error("{} {} on {} can't increasePosition when isExecuting since {} [elapsed {} ms < timeout {} ms] timeoutExpectedIn={} ms, deadline(totalDuration)={} ms, avgExecutionTime={}, activeOrder={} confirmed={} activePrice={} remainingQty={} filledQty={} modifies={} requested {} qty={} price={}",
                    getCurrentTime(), this.instrument, this.algorithmInfo, isExecutingSince, elapsedMs, timeoutIsExecutingMs,
                    Math.max(timeoutIsExecutingMs - elapsedMs, 0), totalDurationMs, avgExecutionTimeDescription(),
                    activeClientOrderId, activeConfirmedClientOrderId, activeOrderPrice, currentQuantity,
                    totalFilledQuantity, modifyCount, verb, quantity, price);
            return false;
        }

        logger.info("{} {} on {} IS increasePosition requested {} qty={} price={} lastDepth(bid={} ask={} mid={}) totalDuration={} ms timeoutIsExecuting={} ms avgExecutionTime={}",
                getCurrentTime(), instrument, algorithmInfo, verb, quantity, price,
                lastDepth.getBestBid(), lastDepth.getBestAsk(), lastDepth.getMidPrice(),
                totalDurationMs, timeoutIsExecutingMs, avgExecutionTimeDescription());
        modifyCount = 0;
        lastModifyTimestampMs = Long.MIN_VALUE;
        modifiesDisabled = false;
        rejectRetryCount = 0;
        lastRequestModifiedId = null;
        executionOrderIds.clear();
        marketForced = false;
        rateLimitCount = 0;
        rateLimitedReport = null;
        currentVerb = verb;
        currentQuantity = quantity;
        limitPrice = price;
        totalFilledQuantity = 0.0;
        totalFilledValue = 0.0;
        activeClientOrderId = null;
        activeConfirmedClientOrderId = null;
        lastLoggedCrossingPrice = Double.NaN;
        executionStartTimestampMs = timestamp;

        decisionMidPrice = lastDepth.getMidPrice();

        startExecuting();

        notifyExecutionStarted(verb, decisionMidPrice);

        double initialOrderPrice = computeOrderPrice(timestamp);
        sendOrder(timestamp, quantity, initialOrderPrice);

        logger.info("{} {} IS increasePosition sent qty={} decisionMid={} urgency={} initialOrderPrice={} clientOrderId={} forcedMarketAt={} timeoutAt={}",
                getCurrentTime(), instrument, quantity, decisionMidPrice, baseUrgency, initialOrderPrice,
                activeClientOrderId,
                new java.util.Date(timestamp + totalDurationMs),
                new java.util.Date(isExecutingSince.getTime() + timeoutIsExecutingMs));
        return true;
    }

    /**
     * Computes the effective urgency at the given time and returns the target order price.
     * <p>
     * effectiveUrgency = clamp(baseUrgency + timeFraction * (1 - baseUrgency) + adverseMidMovement, 0, 1)
     * orderPrice = anchor + effectiveUrgency * spread/2   (for buy; mirrored for sell)
     * where anchor is the current midprice (NONE, LIMIT_PRICE, MID) or this side's best (BEST).
     */
    private double computeOrderPrice(long nowMs) {
        double currentMid = lastDepth.getMidPrice();
        double spread = Math.max(lastDepth.getSpread(), instrument.getPriceTick());
        double effectiveUrgency = computeEffectiveUrgency(nowMs, currentMid, spread);

        // Re-anchored to the live book so the order follows the market: this side's best for BEST, current mid otherwise
        double maxSpreadTargetPrice = spread; // allow 1 tick beyond the spread to avoid being stuck at the best;
        boolean bestAnchor = modificationLimitMode == ModificationLimitMode.BEST;
        maxSpreadTargetPrice = switch (modificationLimitMode) {
            case LIMIT_PRICE -> Math.abs(limitPrice - currentMid) + instrument.getPriceTick();
            case BEST, MID -> spread + instrument.getPriceTick();
            default -> maxSpreadTargetPrice;
        };
        double targetPrice;
        boolean crossing;
        if (currentVerb == Verb.Buy) {
            double anchor = bestAnchor ? lastDepth.getBestBid() : currentMid;
            targetPrice = anchor + effectiveUrgency * maxSpreadTargetPrice;
            crossing = targetPrice >= lastDepth.getBestAsk();
        } else {
            double anchor = bestAnchor ? lastDepth.getBestAsk() : currentMid;
            targetPrice = anchor - effectiveUrgency * maxSpreadTargetPrice;
            crossing = targetPrice <= lastDepth.getBestBid();
        }

        if (crossing) {
            // Calculated price crosses the spread: send it as is and let the engine execute aggressively
            double crossingPrice = instrument.roundPrice(targetPrice);
            // Log moves of at least one tick (half tick absorbs floating point noise); negated so the initial NaN logs
            if (!(Math.abs(crossingPrice - lastLoggedCrossingPrice) < instrument.getPriceTick() / 2)) {
                lastLoggedCrossingPrice = crossingPrice;
                logger.info("{} {} IS calculated price {} crosses the spread (bid={} ask={}) -> sending aggressive, boundary {} not applied",
                        getCurrentTime(), instrument, crossingPrice,
                        lastDepth.getBestBid(), lastDepth.getBestAsk(), getPriceBoundary());
            }
        } else if (currentVerb == Verb.Buy) {
            // Passive: boundary is the most aggressive price allowed while waiting to be filled
            targetPrice = Math.min(targetPrice, getPriceBoundary());
        } else {
            targetPrice = Math.max(targetPrice, getPriceBoundary());
        }

        return instrument.roundPrice(targetPrice);
    }

    /**
     * effectiveUrgency = clamp(baseUrgency + timeFraction * (1 - baseUrgency) + adverseMidMovement / spread, 0, 1).
     * Logs the increase over baseUrgency and its reason.
     */
    private double computeEffectiveUrgency(long nowMs, double currentMid, double spread) {
        long elapsed = nowMs - executionStartTimestampMs;
        double timeFraction = Math.min((double) elapsed / totalDurationMs, 1.0);

        // Base urgency rises linearly toward 1.0 over the total duration
        double timeUrgency = baseUrgency + timeFraction * (1.0 - baseUrgency);

        // Adverse midprice movement adds extra urgency (normalised to spread units)
        double midMovement = currentMid - decisionMidPrice;
        if (currentVerb == Verb.Sell) {
            midMovement = -midMovement;
        }
        double adverseUrgencyBoost = midMovement / spread;
        double effectiveUrgency = Math.min(timeUrgency + Math.max(adverseUrgencyBoost, 0.0), 1.0);

        if (verbose && effectiveUrgency > baseUrgency) {
            String reason;
            if (adverseUrgencyBoost > 0.0 && timeUrgency > baseUrgency) {
                reason = "time elapsed + adverse mid movement";
            } else if (adverseUrgencyBoost > 0.0) {
                reason = "adverse mid movement";
            } else {
                reason = "time elapsed";
            }
            logger.info("{} {} IS effectiveUrgency increased {} -> {} reason=[{}] timeFraction={} elapsed={} ms totalDuration={} ms timeUrgency={} adverseBoost={} (decisionMid={} currentMid={} spread={}) verb={}",
                    getCurrentTime(), instrument, baseUrgency, effectiveUrgency, reason, timeFraction, elapsed,
                    totalDurationMs, timeUrgency, adverseUrgencyBoost, decisionMidPrice, currentMid, spread,
                    currentVerb);
        }
        return effectiveUrgency;
    }

    private void sendOrder(long timestamp, double qty, double price) {
        OrderRequest orderRequest = OrderRequest.createLimitOrderRequest(
                timestamp, algorithmInfo, instrument, currentVerb, qty, price);
        activeClientOrderId = orderRequest.getClientOrderId();
        executionOrderIds.add(activeClientOrderId);
        activeOrderPrice = price;
        lastRequestModifiedId = null;
        logger.info("{} {} IS new order {} {} qty={} price={}", getCurrentTime(), instrument,
                activeClientOrderId, currentVerb, qty, price);
        this.sendOrderRequest(orderRequest);
    }

    private void retryAfterReject(ExecutionReport executionReport) {
        long now = timeService.getCurrentTimestamp();
        if (marketForced) {
            logger.warn("{} {} IS market order REJECTED: {} -> retry {}/{}", getCurrentTime(), instrument,
                    executionReport.getRejectReason(), rejectRetryCount, maxRejectRetries);
            sendMarketOrder(now, null);
            return;
        }
        double price = computeOrderPrice(now);
        logger.warn("{} {} IS REJECTED: {} -> retry {}/{} qty={} price={}", getCurrentTime(), instrument,
                executionReport.getRejectReason(), rejectRetryCount, maxRejectRetries, currentQuantity, price);
        if (lastRequestModifiedId == null) {
            sendOrder(now, currentQuantity, price);
        } else {
            String idToModify = lastRequestModifiedId;
            OrderRequest modifyOrder = OrderRequest.modifyOrder(now, algorithmInfo, instrument,
                    currentVerb, currentQuantity, price, idToModify);
            logger.info("{} {} IS modifyOrder (retry) {} -> {} qty={} price={}", getCurrentTime(), instrument,
                    idToModify, modifyOrder.getClientOrderId(), currentQuantity, price);
            activeClientOrderId = modifyOrder.getClientOrderId();
            executionOrderIds.add(activeClientOrderId);
            activeConfirmedClientOrderId = null;
            activeOrderPrice = price;
            this.sendOrderRequest(modifyOrder);
        }
    }

    private static long rateLimitBackoffMs(int previousRejections) {
        return Math.min(Algorithm.RATE_LIMIT_BACKOFF_MS << Math.min(previousRejections, 4), MAX_RATE_LIMIT_BACKOFF_MS);
    }

    private void pauseAfterRateLimit(ExecutionReport executionReport) {
        long delayMs = rateLimitBackoffMs(rateLimitCount++);
        rateLimitedReport = executionReport;
        retryAtMs = timeService.getCurrentTimestamp() + delayMs;
        // the order we tried to modify may still be live: track its fills while paused
        activeClientOrderId = lastRequestModifiedId;
        activeConfirmedClientOrderId = lastRequestModifiedId;
        logger.warn("{} {} IS REJECTED by rate limit: {} -> retry in {} ms", getCurrentTime(), instrument,
                executionReport.getRejectReason(), delayMs);
    }

    private void sendCancel(long timestamp, String idToCancel) {
        lastCancelId = idToCancel;
        this.sendOrderRequest(OrderRequest.createCancel(timestamp, algorithmInfo, instrument, idToCancel));
    }

    @Override
    public boolean onExecutionReportUpdate(ExecutionReport executionReport) {
        if (!executionReport.getInstrument().equalsIgnoreCase(instrument.getPrimaryKey())) return false;
        logExecutionReport(executionReport);

        String clOrId = executionReport.getClientOrderId();
        String origClOrId = executionReport.getOrigClientOrderId();
        if (executionReport.getExecutionReportStatus() == ExecutionReportStatus.CancelRejected
                && lastCancelId != null && lastCancelId.equals(origClOrId)
                && Algorithm.isRateLimitRejection(executionReport.getRejectReason())) {
            cancelRetryAtMs = timeService.getCurrentTimestamp() + rateLimitBackoffMs(cancelRateLimitCount++);
        }
        // A modify whose new order failed: the previous order is gone, so the retry must be a new order
        if (executionReport.getExecutionReportStatus() == ExecutionReportStatus.Cancelled
                && lastRequestModifiedId != null && lastRequestModifiedId.equals(origClOrId)) {
            if (origClOrId.equals(activeClientOrderId)) {
                activeClientOrderId = null;
                activeConfirmedClientOrderId = null;
            }
            lastRequestModifiedId = null;
        }
        ExecutionReportStatus status = executionReport.getExecutionReportStatus();
        boolean isActiveOrder = clOrId.equals(activeClientOrderId);
        boolean isFill = status == ExecutionReportStatus.PartialFilled
                || status == ExecutionReportStatus.CompletelyFilled;
        if (!isActiveOrder && !(isFill && executionOrderIds.contains(clOrId))) {
            logger.debug("{} {} IS ignoring ER {} for {} (active={})", getCurrentTime(), instrument,
                    executionReport.getExecutionReportStatus(), clOrId, activeClientOrderId);
            return false;
        }

        logger.info("{} {} IS ER {} clOrdId={} price={} lastQty={} elapsed={} ms",
                getCurrentTime(), instrument, status, clOrId, executionReport.getPrice(),
                executionReport.getLastQuantity(), timeService.getCurrentTimestamp() - executionStartTimestampMs);

        boolean isConfirmed = status == ExecutionReportStatus.Active || status == ExecutionReportStatus.PartialFilled;
        if (isConfirmed) {
            if (isActiveOrder) {
                activeConfirmedClientOrderId = clOrId;
                rateLimitCount = 0;
            }
            if (status == ExecutionReportStatus.PartialFilled && executionReport.getLastQuantity() > 0) {
                totalFilledQuantity += executionReport.getLastQuantity();
                totalFilledValue += executionReport.getPrice() * executionReport.getLastQuantity();
                currentQuantity -= executionReport.getLastQuantity();
                logger.info("{} {} IS partial fill {}@{} totalFilled={}/{}",
                        getCurrentTime(), instrument, executionReport.getLastQuantity(),
                        executionReport.getPrice(), totalFilledQuantity,
                        totalFilledQuantity + currentQuantity);
            }
        }

        if (status == ExecutionReportStatus.CompletelyFilled) {
            // Accumulate the final-fill increment (lastQuantity) alongside any earlier partial fills
            double lastQty = executionReport.getLastQuantity() > 0
                    ? executionReport.getLastQuantity()
                    : executionReport.getQuantityFill() - totalFilledQuantity;
            totalFilledQuantity += lastQty;
            totalFilledValue += executionReport.getPrice() * lastQty;

            logger.info("{} {} IS CF {}@{} decisionMid={} IS={} ticks (positive = adverse)",
                    getCurrentTime(), instrument,
                    executionReport.getQuantityFill(), executionReport.getPrice(),
                    decisionMidPrice,
                    (currentVerb == Verb.Sell ? -1.0 : 1.0)
                            * (executionReport.getPrice() - decisionMidPrice) / instrument.getPriceTick());
            finishWithStatus(ExecutionReportStatus.CompletelyFilled);
        }

        if (status == ExecutionReportStatus.Rejected) {
            if (Algorithm.isRateLimitRejection(executionReport.getRejectReason())) {
                pauseAfterRateLimit(executionReport);
            } else if (rejectRetryCount < maxRejectRetries) {
                rejectRetryCount++;
                retryAfterReject(executionReport);
            } else if (lastRequestModifiedId != null && !marketForced) {
                // the order we tried to modify may still be live: keep it (no more modifies) until the deadline
                logger.warn("{} {} IS REJECTED: {} -> max retries {} reached, keeping previous order {} live without further modifies",
                        getCurrentTime(), instrument, executionReport.getRejectReason(), maxRejectRetries,
                        lastRequestModifiedId);
                activeClientOrderId = lastRequestModifiedId;
                activeConfirmedClientOrderId = lastRequestModifiedId;
                modifiesDisabled = true;
            } else {
                logger.warn("{} {} IS REJECTED: {} -> max retries {} reached, giving up", getCurrentTime(),
                        instrument, executionReport.getRejectReason(), maxRejectRetries);
                finishWithStatus(ExecutionReportStatus.Rejected);
            }
        }

        if (status == ExecutionReportStatus.Cancelled) {
            // Expected when we modify the order
            activeClientOrderId = null;
            activeConfirmedClientOrderId = null;
        }

        return true;
    }

    @Override
    public boolean onDepthUpdate(Depth depth) {
        boolean output = super.onDepthUpdate(depth);
        long now = timeService.getCurrentTimestamp();
        if (cancelRetryAtMs != 0 && now >= cancelRetryAtMs) {
            cancelRetryAtMs = 0;
            sendCancel(depth.getTimestamp(), lastCancelId);
        }
        if (isExecuting && rateLimitedReport != null) {
            if (now >= retryAtMs) {
                ExecutionReport rejected = rateLimitedReport;
                rateLimitedReport = null;
                if (!marketForced && now - executionStartTimestampMs >= totalDurationMs) {
                    sendMarketOrder(depth.getTimestamp(), lastRequestModifiedId);
                } else {
                    lastModifyTimestampMs = now;
                    retryAfterReject(rejected);
                }
            }
            return output;
        }
        if (!isExecuting || activeClientOrderId == null || marketForced) return output;

        double newPrice = computeOrderPrice(now);

        // Only modify against a broker-confirmed order: modifying an unacknowledged id caused
        // "can't cancel previous order" rejections and thousands of modifies per order.
        long newPriceTicks = Math.round(newPrice / instrument.getPriceTick());
        long activePriceTicks = Math.round(activeOrderPrice / instrument.getPriceTick());
        boolean modifyThrottled = lastModifyTimestampMs != Long.MIN_VALUE && now - lastModifyTimestampMs < minModifyIntervalMs;
        if (!modifiesDisabled && !modifyThrottled && activeConfirmedClientOrderId != null && Math.abs(newPriceTicks - activePriceTicks) >= 1) {
            lastModifyTimestampMs = now;
            String idToModify = activeConfirmedClientOrderId;

            OrderRequest modifyOrder = OrderRequest.modifyOrder(
                    depth.getTimestamp(), algorithmInfo, instrument,
                    currentVerb, currentQuantity, newPrice, idToModify);

            logger.info("{} {} IS modifyOrder {} -> {} qty={} @{} (urgency driven)",
                    getCurrentTime(), instrument, idToModify,
                    modifyOrder.getClientOrderId(), currentQuantity, newPrice);

            modifyCount++;
            lastRequestModifiedId = idToModify;
            activeClientOrderId = modifyOrder.getClientOrderId();
            executionOrderIds.add(activeClientOrderId);
            activeConfirmedClientOrderId = null;
            activeOrderPrice = newPrice;
            this.sendOrderRequest(modifyOrder);
        }

        // Deadline: cancel the passive order and send a real market order to guarantee execution
        long elapsed = now - executionStartTimestampMs;
        if (elapsed >= totalDurationMs && activeClientOrderId != null) {
            String idToCancel = (activeConfirmedClientOrderId != null)
                    ? activeConfirmedClientOrderId : activeClientOrderId;
            sendMarketOrder(depth.getTimestamp(), idToCancel);
        }

        return output;
    }

    private void sendMarketOrder(long timestamp, String idToCancel) {
        marketForced = true;
        if (idToCancel != null) {
            sendCancel(timestamp, idToCancel);
        }
        OrderRequest marketOrder = OrderRequest.createMarketOrderRequest(
                timestamp, algorithmInfo, instrument, currentVerb, currentQuantity);
        logger.info("{} {} IS deadline – sending market order {} {} qty={} (cancelled {})",
                getCurrentTime(), instrument, marketOrder.getClientOrderId(), currentVerb, currentQuantity, idToCancel);
        // Cancel ERs carry another id and are ignored; fills match this market order id
        activeClientOrderId = marketOrder.getClientOrderId();
        executionOrderIds.add(activeClientOrderId);
        activeConfirmedClientOrderId = null;
        lastRequestModifiedId = null;
        this.sendOrderRequest(marketOrder);
    }

    private void finishWithStatus(ExecutionReportStatus status) {
        long durationMs = timeService.getCurrentTimestamp() - executionStartTimestampMs;
        if (status == ExecutionReportStatus.CompletelyFilled) {
            completedExecutions++;
            totalExecutionDurationMs += durationMs;
        }
        logger.info("{} {} IS finished status={} duration={} ms (totalDuration={} ms, timeout={} ms) filled={} modifies={} avgExecutionTime={}",
                getCurrentTime(), instrument, status, durationMs, totalDurationMs, timeoutIsExecutingMs,
                totalFilledQuantity, modifyCount, avgExecutionTimeDescription());
        double avgFillPrice = (totalFilledQuantity > 0) ? totalFilledValue / totalFilledQuantity : decisionMidPrice;
        ExecutionReport syntheticEr = new ExecutionReport();
        syntheticEr.setInstrument(instrument.getPrimaryKey());
        syntheticEr.setVerb(currentVerb);
        syntheticEr.setPrice(avgFillPrice);
        syntheticEr.setQuantityFill(totalFilledQuantity);
        syntheticEr.setExecutionReportStatus(status);
        syntheticEr.setTimestampCreation(timeService.getCurrentTimestamp());

        notifyExecutionFinished(syntheticEr);
        finish();
    }

    @Override
    public boolean cancelAll() {
        long timestamp = timeService.getCurrentTimestamp();
        if (activeConfirmedClientOrderId != null) {
            logger.info("IS cancelling activeConfirmedClientOrderId {}", activeConfirmedClientOrderId);
            sendCancel(timestamp, activeConfirmedClientOrderId);
        } else if (activeClientOrderId != null) {
            logger.info("IS cancelling activeClientOrderId {}", activeClientOrderId);
            sendCancel(timestamp, activeClientOrderId);
        }
        finish();
        return true;
    }

    private void finish() {
        isExecuting = false;
        rateLimitedReport = null;
        activeClientOrderId = null;
        activeConfirmedClientOrderId = null;
        executionOrderIds.clear();
    }

    public double getBaseUrgency() {
        return baseUrgency;
    }

    public long getTotalDurationMs() {
        return totalDurationMs;
    }

    public double getDecisionMidPrice() {
        return decisionMidPrice;
    }
}
