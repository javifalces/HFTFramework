package com.lambda.investing.fix.adapter;

import com.lambda.investing.fix.codecs.fix42.FixDictionaryImpl;
import com.lambda.investing.fix.codecs.fix42.builder.MarketDataRequestEncoder;
import com.lambda.investing.fix.codecs.fix42.builder.NewOrderSingleEncoder;
import com.lambda.investing.fix.codecs.fix42.builder.OrderCancelReplaceRequestEncoder;
import com.lambda.investing.fix.codecs.fix42.builder.OrderCancelRequestEncoder;
import com.lambda.investing.fix.codecs.fix42.builder.QuoteCancelEncoder;
import com.lambda.investing.fix.codecs.fix42.builder.QuoteEncoder;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.dictionary.FixDictionary;

public class Fix42MessageAdapter extends AbstractFixMessageAdapter {
    private final NewOrderSingleEncoder newOrderSingle = new NewOrderSingleEncoder();
    private final OrderCancelRequestEncoder cancelRequest = new OrderCancelRequestEncoder();
    private final OrderCancelReplaceRequestEncoder replaceRequest = new OrderCancelReplaceRequestEncoder();
    private final MarketDataRequestEncoder marketDataRequest = new MarketDataRequestEncoder();
    private final QuoteEncoder quote = new QuoteEncoder();
    private final QuoteCancelEncoder quoteCancel = new QuoteCancelEncoder();

    @Override
    public Class<? extends FixDictionary> fixDictionary() {
        return FixDictionaryImpl.class;
    }

    @Override
    public Encoder newOrderSingle(FixOrderParameters order) {
        requireSet(order.clOrdId, "ClOrdID");
        requireSet(order.symbol, "Symbol");
        NewOrderSingleEncoder encoder = newOrderSingle;
        encoder.reset();
        encoder.clOrdID(order.clOrdId);
        if (order.hasAccount()) {
            encoder.account(order.account);
        }
        encoder.handlInst(order.handlInst);
        encoder.symbol(order.symbol);
        if (order.hasSecurityId()) {
            encoder.securityID(order.securityId);
            encoder.securityIDSource(order.securityIdSource);
        }
        if (order.hasSecurityExchange()) {
            encoder.securityExchange(order.securityExchange);
        }
        encoder.side(order.side);
        byte[] time = timestamp(order.transactTimeMs);
        encoder.transactTime(time, timestampLength);
        encoder.orderQty(decimal(order.quantity));
        encoder.ordType(order.ordType);
        if (order.hasPrice()) {
            encoder.price(decimal(order.price));
        }
        if (order.hasStopPx()) {
            encoder.stopPx(decimal(order.stopPx));
        }
        if (order.hasTimeInForce()) {
            encoder.timeInForce(order.timeInForce);
        }
        if (order.hasText()) {
            encoder.text(order.text);
        }
        return encoder;
    }

    @Override
    public Encoder orderCancelRequest(FixOrderParameters order) {
        requireSet(order.clOrdId, "ClOrdID");
        requireSet(order.origClOrdId, "OrigClOrdID");
        requireSet(order.symbol, "Symbol");
        OrderCancelRequestEncoder encoder = cancelRequest;
        encoder.reset();
        encoder.origClOrdID(order.origClOrdId);
        if (order.hasOrderId()) {
            encoder.orderID(order.orderId);
        }
        encoder.clOrdID(order.clOrdId);
        if (order.hasAccount()) {
            encoder.account(order.account);
        }
        encoder.symbol(order.symbol);
        if (order.hasSecurityId()) {
            encoder.securityID(order.securityId);
            encoder.securityIDSource(order.securityIdSource);
        }
        if (order.hasSecurityExchange()) {
            encoder.securityExchange(order.securityExchange);
        }
        encoder.side(order.side);
        byte[] time = timestamp(order.transactTimeMs);
        encoder.transactTime(time, timestampLength);
        if (order.hasQuantity()) {
            encoder.orderQty(decimal(order.quantity));
        }
        if (order.hasText()) {
            encoder.text(order.text);
        }
        return encoder;
    }

    @Override
    public Encoder orderCancelReplaceRequest(FixOrderParameters order) {
        requireSet(order.clOrdId, "ClOrdID");
        requireSet(order.origClOrdId, "OrigClOrdID");
        requireSet(order.symbol, "Symbol");
        OrderCancelReplaceRequestEncoder encoder = replaceRequest;
        encoder.reset();
        if (order.hasOrderId()) {
            encoder.orderID(order.orderId);
        }
        encoder.origClOrdID(order.origClOrdId);
        encoder.clOrdID(order.clOrdId);
        if (order.hasAccount()) {
            encoder.account(order.account);
        }
        encoder.handlInst(order.handlInst);
        encoder.symbol(order.symbol);
        if (order.hasSecurityId()) {
            encoder.securityID(order.securityId);
            encoder.securityIDSource(order.securityIdSource);
        }
        if (order.hasSecurityExchange()) {
            encoder.securityExchange(order.securityExchange);
        }
        encoder.side(order.side);
        byte[] time = timestamp(order.transactTimeMs);
        encoder.transactTime(time, timestampLength);
        encoder.orderQty(decimal(order.quantity));
        encoder.ordType(order.ordType);
        if (order.hasPrice()) {
            encoder.price(decimal(order.price));
        }
        if (order.hasStopPx()) {
            encoder.stopPx(decimal(order.stopPx));
        }
        if (order.hasTimeInForce()) {
            encoder.timeInForce(order.timeInForce);
        }
        if (order.hasText()) {
            encoder.text(order.text);
        }
        return encoder;
    }

    @Override
    public Encoder marketDataRequest(FixMarketDataRequestParameters request) {
        requireSet(request.mdReqId, "MDReqID");
        requireSet(request.symbol, "Symbol");
        MarketDataRequestEncoder encoder = marketDataRequest;
        encoder.reset();
        encoder.mDReqID(request.mdReqId);
        encoder.subscriptionRequestType(request.subscriptionRequestType);
        encoder.marketDepth(request.marketDepth);
        if (request.subscriptionRequestType == FixMarketDataRequestParameters.SNAPSHOT_PLUS_UPDATES) {
            encoder.mDUpdateType(request.incremental ? 1 : 0);
        }
        int entryTypes = request.entryTypesCount();
        MarketDataRequestEncoder.MDEntryTypesGroupEncoder typeGroup = encoder.mDEntryTypesGroup(entryTypes);
        for (int i = 0; i < entryTypes; i++) {
            typeGroup.mDEntryType(request.entryType(i));
            if (i + 1 < entryTypes) {
                typeGroup = typeGroup.next();
            }
        }
        encoder.relatedSymGroup(1).symbol(request.symbol);
        return encoder;
    }

    @Override
    public Encoder quote(FixQuoteParameters parameters) {
        requireSet(parameters.quoteId, "QuoteID");
        requireSet(parameters.symbol, "Symbol");
        QuoteEncoder encoder = quote;
        encoder.reset();
        if (parameters.quoteReqId != null && !parameters.quoteReqId.isEmpty()) {
            encoder.quoteReqID(parameters.quoteReqId);
        }
        encoder.quoteID(parameters.quoteId);
        encoder.symbol(parameters.symbol);
        if (parameters.hasSecurityId()) {
            encoder.securityID(parameters.securityId);
            encoder.securityIDSource(parameters.securityIdSource);
        }
        if (parameters.hasSecurityExchange()) {
            encoder.securityExchange(parameters.securityExchange);
        }
        if (Double.isFinite(parameters.bidPx)) {
            encoder.bidPx(decimal(parameters.bidPx));
        }
        if (Double.isFinite(parameters.offerPx)) {
            encoder.offerPx(decimal(parameters.offerPx));
        }
        if (Double.isFinite(parameters.bidSize)) {
            encoder.bidSize(decimal(parameters.bidSize));
        }
        if (Double.isFinite(parameters.offerSize)) {
            encoder.offerSize(decimal(parameters.offerSize));
        }
        return encoder;
    }

    @Override
    public Encoder quoteCancel(FixQuoteParameters parameters) {
        requireSet(parameters.symbol, "Symbol");
        QuoteCancelEncoder encoder = quoteCancel;
        encoder.reset();
        if (parameters.quoteReqId != null && !parameters.quoteReqId.isEmpty()) {
            encoder.quoteReqID(parameters.quoteReqId);
        }
        if (parameters.quoteId != null && !parameters.quoteId.isEmpty()) {
            encoder.quoteID(parameters.quoteId);
        }
        encoder.quoteCancelType(FixQuoteParameters.CANCEL_ALL_QUOTES);
        QuoteCancelEncoder.QuoteEntriesGroupEncoder entry = encoder.quoteEntriesGroup(1);
        entry.symbol(parameters.symbol);
        if (parameters.hasSecurityId()) {
            entry.securityID(parameters.securityId);
            entry.securityIDSource(parameters.securityIdSource);
        }
        if (parameters.hasSecurityExchange()) {
            entry.securityExchange(parameters.securityExchange);
        }
        return encoder;
    }
}
