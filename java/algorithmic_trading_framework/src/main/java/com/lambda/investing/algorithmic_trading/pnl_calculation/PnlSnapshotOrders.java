package com.lambda.investing.algorithmic_trading.pnl_calculation;

import com.lambda.investing.Configuration;
import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.trading.ExecutionReport;
import com.lambda.investing.model.trading.ExecutionReportStatus;
import com.lambda.investing.model.trading.Verb;

import java.util.*;

public class PnlSnapshotOrders extends PnlSnapshot {

	private static final double QUANTITY_EPSILON = 1E-9;

	protected TreeMap<Double, Double> openBuys;
	protected TreeMap<Double, Double> openSells;
	protected TreeMap<Double, Double> openFees;//price to fee

	public PnlSnapshotOrders(String instrumentPk) {
		super(instrumentPk);
		openSells = new TreeMap<>();
		openBuys = new TreeMap<>();
		openFees = new TreeMap<>();
	}

	@Override
	protected void clearCostBasis() {
		super.clearCostBasis();
		openBuys.clear();
		openSells.clear();
		openFees.clear();
	}

	@Override
	protected void seedCostBasis(double price) {
		if (avgOpenPrice != 0) {
			return;
		}
		super.seedCostBasis(price);
		if (avgOpenPrice != 0) {
			//without an open order, closing the inherited position would realize no pnl
			(netPosition > 0 ? openBuys : openSells).put(avgOpenPrice, Math.abs(netPosition));
		}
	}

	/**
	 * Closes {@code closeQty} against the open lots of the current position, most losing lots first.
	 */
	private void updateClosePosition(double closeQty, double tradeQty, double quantityMultiplier) {
		double sidePosition = Math.signum(netPosition);
		NavigableMap<Double, Double> lots = netPosition > 0 ? openBuys.descendingMap() : openSells;

		double remainQty = closeQty;
		Iterator<Map.Entry<Double, Double>> iterator = lots.entrySet().iterator();
		while (remainQty > QUANTITY_EPSILON && iterator.hasNext()) {
			Map.Entry<Double, Double> lot = iterator.next();
			double initialPrice = lot.getKey();
			double lotQty = lot.getValue();
			double matchedQty = Math.min(lotQty, remainQty);

			double lotFee = openFees.getOrDefault(initialPrice, 0.0);
			double entryFee = lotFee * matchedQty / lotQty;
			realize(initialPrice, matchedQty, sidePosition, quantityMultiplier,
					entryFee + lastFee * matchedQty / tradeQty);

			remainQty -= matchedQty;
			if (lotQty - matchedQty <= QUANTITY_EPSILON) {
				openFees.remove(initialPrice);
				iterator.remove();
			} else {
				openFees.put(initialPrice, lotFee - entryFee);
				lot.setValue(lotQty - matchedQty);
			}
		}
		if (remainQty > QUANTITY_EPSILON) {
			//position without lots (changed externally)
			realize(avgOpenPrice, remainQty, sidePosition, quantityMultiplier, lastFee * remainQty / tradeQty);
		}
	}

	private void realize(double initialPrice, double quantity, double sidePosition, double quantityMultiplier,
	                     double fee) {
		double realizedPnlTemp = (lastPrice - initialPrice) * quantity * sidePosition * quantityMultiplier - fee;
		if (!Double.isNaN(realizedPnlTemp)) {
			realizedPnl += realizedPnlTemp;
		}
	}

	private double getAvgOpenPrice(TreeMap<Double, Double> priceMap) {

		double num = 0.;
		double den = 0.0;
		for (double price : priceMap.keySet()) {
			double qty = priceMap.get(price);
			num += price * qty;
			den += qty;
		}
		return num / den;

	}

	public synchronized void updateExecutionReportTrade(ExecutionReport executionReport) {

		boolean validQuantity = !(executionReport.getLastQuantity() == 0 || Double
				.isNaN(executionReport.getLastQuantity()) || Double.isInfinite(executionReport.getLastQuantity()));

		if (!validQuantity) {
			logger.warn("cant update trade in portfolio manager with lastQuantity {}",
					executionReport.getLastQuantity());
			return;
		}
		boolean validPrice = !(Double.isNaN(executionReport.getPrice()) || Double
				.isInfinite(executionReport.getPrice()));

		if (!validPrice) {
			logger.warn("cant update trade in portfolio manager with not valid price {}", executionReport.getPrice());
			return;
		}
		if (lastTimestampExecutionReportUpdate != 0
				&& executionReport.getTimestampCreation() < lastTimestampExecutionReportUpdate) {
			logger.warn("execution report received of the past {}", executionReport);
		}
		if (processedClOrdId.containsKey(executionReport.getClientOrderId()) && processedClOrdId
                .get(executionReport.getClientOrderId()).equals(ExecutionReportStatus.CompletelyFilled)) {
			logger.warn("cant update trade in portfolio manager {} already processed with status {} received {} ",
					executionReport.getClientOrderId(), processedClOrdId.get(executionReport.getClientOrderId()),
					executionReport.getExecutionReportStatus());
			return;
		}

		//check only for live trading
		long currentTime = System.currentTimeMillis();
		if (!isBacktest && !isPaper && (currentTime - executionReport.getTimestampCreation()) > 60 * 60 * 1000) {
			logger.warn(
					"execution report {} {} created more than 1 hour ago (order resting for a long time or delayed report)  now={} created={}",
					executionReport.getClientOrderId(), executionReport.getExecutionReportStatus(),
					new Date(currentTime), executionReport.getDateCreation());
		}
		//

		//		if ((currentTime - executionReport.getTimestampCreation()<1000*60)) {
		//			logger.error("something is wrong  currentTime less ER time  {}<{}",new Date(currentTime),new Date( executionReport.getTimestampCreation()));
		//
		//		}
		double previousPrice = lastPrice;
		double previousQty = lastQuantity;
		String previousVerb = lastVerb;

		lastPrice = executionReport.getPrice();
		lastQuantity = executionReport.getLastQuantity();
		lastVerb = executionReport.getVerb().name();
		lastClOrdId = executionReport.getClientOrderId();
		//		lastPrice = Math.min(lastPrice, maxExecutionPriceValid);
		//		lastPrice = Math.max(lastPrice, minExecutionPriceValid);
		//		if (lastPrice == maxExecutionPriceValid || lastPrice == minExecutionPriceValid) {
		//			logger.warn("{} ER price {} bounded to max or min value {}", executionReport.getClientOrderId(),
		//					executionReport.getPrice(), lastPrice);
		//		}

		Instrument instrument = Instrument.getInstrument(executionReport.getInstrument());
		boolean isTaker = executionReport.isAggressor();//isTaker(instrument, executionReport.getPrice(), executionReport.getVerb());

		double closeFee = 0.0;
		if (Configuration.FEES_COMMISSIONS_INCLUDED) {
			closeFee = instrument.calculateFee(isTaker, executionReport.getPrice(), executionReport.getLastQuantity() * instrument.getLeverage());
		}
		lastFee = closeFee;

		realizedFees += lastFee;

		double quantityMultiplier = DEFAULT_QUANTITY_MULTIPLIER;
		if (instrument != null) {
			quantityMultiplier = instrument.getPnlMultiplier();
		}

		double quantityWithDirection = executionReport.getLastQuantity();
		if (executionReport.getVerb().equals(Verb.Sell)) {
			quantityWithDirection = -1 * quantityWithDirection;
		}
		seedCostBasis(executionReport.getPrice());
		double newPosition = netPosition + quantityWithDirection;
//		logger.info("{} {} new position: {}", executionReport.getInstrument(),executionReport.getClientOrderId(), newPosition);

		double tradeQty = Math.abs(quantityWithDirection);
		double closeQty = netPosition != 0 && Math.signum(netPosition) != Math.signum(quantityWithDirection)
				? Math.min(tradeQty, Math.abs(netPosition)) : 0.0;
		//			realizedPnl
		if (closeQty > 0) {
			updateClosePosition(closeQty, tradeQty, quantityMultiplier);
		}
		if (Math.abs(newPosition) <= QUANTITY_EPSILON) {
			newPosition = 0.0;//avoid floating point dust
			openBuys.clear();
			openSells.clear();
			openFees.clear();
		}

		//			avg open price
		double openQty = tradeQty - closeQty;
		if (newPosition != 0) {
			TreeMap<Double, Double> positionLots = newPosition > 0 ? openBuys : openSells;
			if (openQty > QUANTITY_EPSILON) {
				positionLots.merge(lastPrice, openQty, Double::sum);
				openFees.merge(lastPrice, lastFee * openQty / tradeQty, Double::sum);
			}
			if (!positionLots.isEmpty()) {
				avgOpenPrice = getAvgOpenPrice(positionLots);
			}
		}

		//			net investment : nets buys (added) against sells (discounted)
		netInvestment += quantityWithDirection * lastPrice;
		//net position
		netPosition = newPosition;
		updateGrossInvestment(instrument, lastPrice);

		//number of trades
		numberOfTrades.incrementAndGet();
		if (executionReport.isAggressor()) {
			numberOfAggressorTrades.incrementAndGet();
		} else {
			numberOfAggressedTrades.incrementAndGet();
		}

		lastTimestampExecutionReportUpdate = executionReport.getTimestampCreation();
		if (numberOfTrades.get() > 1) {
			updateDepth(lastDepth);//update unrealized pnl
		}
		totalPnl = realizedPnl + unrealizedPnl;
		totalFees = realizedFees + unrealizedFees;
		//historical only Cf or Pf
		updateHistoricals(executionReport.getTimestampCreation());
		processedClOrdId.put(executionReport.getClientOrderId(), executionReport.getExecutionReportStatus());
//		if (!isBacktest && ExecutionReport.isTradeStatus(executionReport)) {
//			String tradeMessage = Configuration.formatLog("TRADE[{}] {} {} {} {} netPosition {} totalPnl {}", numberOfTrades.get(), executionReport.getExecutionReportStatus(), executionReport.getVerb(), executionReport.getLastQuantity(), executionReport.getPrice(), netPosition, totalPnl);
//			System.out.println(tradeMessage);
//		}
	}

	private void updateOpenPosition(Depth depth, double quantityMultiplier) {
		lastPriceForUnrealized = lastPrice;
		boolean lastPriceSideFound = false;

		TreeMap<Double, Double> priceMap = openBuys;
		Set<Double> priceSet = priceMap.keySet();

		int levelsOrderbook = depth.getAskLevels();
		double[] quantities = depth.getAsksQuantities();
		double[] prices = depth.getAsks();

		if (netPosition > 0) {
			priceMap = openSells;
			priceSet = priceMap.descendingKeySet();
			levelsOrderbook = depth.getBidLevels();
			quantities = depth.getBidsQuantities();
			prices = depth.getBids();
		}
		//check spread
		boolean spreadIsRight = true;
		if (CHECK_SPREAD) {
			spreadIsRight = checkSpreadHistorical(depth.getSpread());
		}
		int levelFill = 0;
		double qtyLeft = Math.abs(netPosition);///should be the same as in priceMap
		double priceTotal = 0.;

		double unrealizedPnlTemp = 0.0;
		while (levelFill < levelsOrderbook) {
			qtyLeft -= quantities[levelFill];
			priceTotal += prices[levelFill];
			levelFill++;

			if (qtyLeft <= 0) {
				break;
			}
		}
		if (levelsOrderbook > 1 && spreadIsRight) {
			if (levelFill > 0) {
				lastPriceForUnrealized = priceTotal / levelFill;
				lastPriceSideFound = true;
			}
			if (!lastPriceSideFound) {
				lastPriceForUnrealized = depth.getMidPrice();//to have something negative at least
			}
		}

		double initialPrice = avgOpenPrice;//TODO use openBids or openAsks

		Instrument instrument = Instrument.getInstrument(depth.getInstrument());

		//supposing maker fees!
		Verb verbEntry = netPosition > 0 ? Verb.Buy : Verb.Sell;
		//		double entryFee = instrument.calculateFee(false, initialPrice, netPosition);
		double exitFee = 0.0;
		if (Configuration.FEES_COMMISSIONS_INCLUDED) {
			exitFee = instrument.calculateFee(true, lastPriceForUnrealized, netPosition * instrument.getLeverage());
		}

		unrealizedFees = exitFee;

		double unrealizedPnlProposal = ((lastPriceForUnrealized - initialPrice) * netPosition);
		boolean isOnLimitsOfPnl = true;
		if (CHECK_OPEN_PNL) {
			isOnLimitsOfPnl = checkUnrealizedHistorical(unrealizedPnlProposal);//remove here
		}
		if (!isOnLimitsOfPnl) {
			//dont update unrealized to not distort results open pnl plots
			//			logger.warn("unrealizedPnlProposal is out of bounds {} => using previous {}", unrealizedPnlProposal,
			//					unrealizedPnl);
		} else {
			unrealizedPnl = (unrealizedPnlProposal * quantityMultiplier) - unrealizedFees;
			midpricesQueue.offer(lastPrice);
			calculateBoundariesPrice(lastPriceForUnrealized);
		}

	}

	public synchronized void updateDepth(Depth depth) {
		if (depth == null || !depth.isDepthFilled()) {
			return;
		}
		Instrument instrument = Instrument.getInstrument(depth.getInstrument());
		if (lastDepth != null && lastDepth.getTimestamp() > depth.getTimestamp()) {
			return;
		}


		double quantityMultiplier = DEFAULT_QUANTITY_MULTIPLIER;
		if (instrument != null) {
			quantityMultiplier = instrument.getPnlMultiplier();
		}

		double lastPrice = depth.getMidPrice();
		seedCostBasis(lastPrice);
		updateGrossInvestment(instrument, lastPrice);
		if (lastPrice != 0 && avgOpenPrice != 0 && Double.isFinite(lastPrice) && Double.isFinite(avgOpenPrice)) {
			updateOpenPosition(depth, quantityMultiplier);
		}
		totalPnl = unrealizedPnl + realizedPnl;
		totalFees = realizedFees + unrealizedFees;
		lastDepth = depth;
		spread = depth.getSpread();
//		updateHistoricals(depth.getTimestamp());

	}

}
