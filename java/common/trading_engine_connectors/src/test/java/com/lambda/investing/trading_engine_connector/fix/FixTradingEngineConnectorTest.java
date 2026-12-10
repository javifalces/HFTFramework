package com.lambda.investing.trading_engine_connector.fix;

import com.lambda.investing.model.trading.ExecutionReportStatus;
import com.lambda.investing.model.trading.RequestForQuoteOutcome;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class FixTradingEngineConnectorTest {

    @Test
    public void mapsExecutionTypesToFrameworkStatuses() {
        assertEquals(ExecutionReportStatus.Active, FixTradingEngineConnector.status('0', '0', 5));
        assertEquals(ExecutionReportStatus.PartialFilled, FixTradingEngineConnector.status('1', '1', 2));
        assertEquals(ExecutionReportStatus.CompletelyFilled, FixTradingEngineConnector.status('2', '2', 0));
        assertEquals(ExecutionReportStatus.PartialFilled, FixTradingEngineConnector.status('F', '1', 1));
        assertEquals(ExecutionReportStatus.CompletelyFilled, FixTradingEngineConnector.status('F', '2', 0));
        assertEquals(ExecutionReportStatus.PartialFilled, FixTradingEngineConnector.status('F', '1', Double.NaN));
        assertEquals(ExecutionReportStatus.Cancelled, FixTradingEngineConnector.status('4', '4', 0));
        assertEquals(ExecutionReportStatus.Rejected, FixTradingEngineConnector.status('8', '8', 0));
        assertNull(FixTradingEngineConnector.status('?', '?', 0));
    }

    @Test
    public void mapsPendingCancelAndReplaceToActiveStatus() {
        assertEquals(ExecutionReportStatus.Active, FixTradingEngineConnector.status('6', '6', 1));
        assertEquals(ExecutionReportStatus.Active, FixTradingEngineConnector.status('E', 'E', 1));
    }

    @Test
    public void mapsQuoteStatusToRequestForQuoteOutcome() {
        assertEquals(RequestForQuoteOutcome.Done, FixTradingEngineConnector.outcome(0));
        assertEquals(RequestForQuoteOutcome.Done, FixTradingEngineConnector.outcome(21));
        assertEquals(RequestForQuoteOutcome.Covered, FixTradingEngineConnector.outcome(11));
        assertEquals(RequestForQuoteOutcome.TradedAway, FixTradingEngineConnector.outcome(7));
        assertNull(FixTradingEngineConnector.outcome(10));
    }
}
