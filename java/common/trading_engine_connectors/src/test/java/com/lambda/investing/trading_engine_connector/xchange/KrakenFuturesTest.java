package com.lambda.investing.trading_engine_connector.xchange;

import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.trading.ExecutionReport;
import com.lambda.investing.model.trading.ExecutionReportStatus;
import com.lambda.investing.model.trading.OrderRequest;
import com.lambda.investing.xchange.KrakenFuturesBrokerConnector;
import com.lambda.investing.xchange.XChangeBrokerConnector;
import info.bitrich.xchangestream.krakenfutures.dto.KrakenFuturesStreamingTradeResponse;
import info.bitrich.xchangestream.service.netty.StreamingObjectMapperHelper;
import org.junit.Test;
import org.knowm.xchange.currency.CurrencyPair;

import static org.junit.Assert.*;

public class KrakenFuturesTest {

    @Test
    public void mapsPerpetualSymbolToCurrencyPair() {
        Instrument instrument = new Instrument();
        instrument.setSymbol("pf_xbtusd");
        instrument.setMarket("kraken");
        instrument.setCurrency(com.lambda.investing.model.asset.Currency.USD);
        instrument.addMap();
        assertEquals(new CurrencyPair("BTC", "USD"),
                XChangeBrokerConnector.getCurrencyPair(instrument.getPrimaryKey()));
    }

    @Test
    public void parsesPublicTradeQuantity() throws Exception {
        //registers the workaround
        Class.forName(KrakenFuturesBrokerConnector.class.getName());
        KrakenFuturesStreamingTradeResponse trade = StreamingObjectMapperHelper.getObjectMapper().readValue(
                "{\"feed\":\"trade\",\"product_id\":\"PF_XBTUSD\",\"side\":\"sell\",\"type\":\"fill\","
                        + "\"time\":1700000000000,\"qty\":0.5,\"price\":100}",
                KrakenFuturesStreamingTradeResponse.class);
        assertEquals(0.5, trade.getQty().doubleValue(), 0);
    }

    @Test
    public void accumulatesFillsUntilCompletelyFilled() {
        OrderRequest request = new OrderRequest();
        request.setClientOrderId("a");
        request.setQuantity(0.3);
        KrakenFuturesXChangeTradingEngine.LiveOrder order = new KrakenFuturesXChangeTradingEngine.LiveOrder(request,
                0.3, 0.0001);

        assertEquals(ExecutionReportStatus.Active, order.activate().get().getExecutionReportStatus());
        assertFalse(order.activate().isPresent());
        assertEquals(ExecutionReportStatus.PartialFilled, order.fill(0.1, 100).getExecutionReportStatus());
        ExecutionReport last = order.fill(0.2, 101);
        assertEquals(ExecutionReportStatus.CompletelyFilled, last.getExecutionReportStatus());
        assertEquals(0.2, last.getLastQuantity(), 1e-9);
        assertEquals(0.3, last.getQuantityFill(), 1e-9);
    }
}
