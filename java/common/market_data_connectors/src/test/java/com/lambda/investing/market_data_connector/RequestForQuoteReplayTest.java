package com.lambda.investing.market_data_connector;

import com.alibaba.fastjson2.JSON;
import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.Trade;
import com.lambda.investing.model.trading.RequestForQuote;
import com.lambda.investing.model.trading.RequestForQuoteInstrument;
import com.lambda.investing.model.trading.RequestForQuoteOutcome;
import com.lambda.investing.model.trading.RequestForQuoteReport;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class RequestForQuoteReplayTest {
    private static final String INSTRUMENT = "eurusd_idealpro";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void replaysOptionalRfqsAndReportsInTimestampOrder() throws Exception {
        Path dataPath = temporaryFolder.newFolder().toPath();
        Calendar calendar = Calendar.getInstance();
        calendar.setTime(new SimpleDateFormat("yyyyMMdd").parse("20250101"));
        long startTimestamp = calendar.getTimeInMillis();
        Instrument instrument = new Instrument();
        instrument.setPrimaryKey(INSTRUMENT);
        Path requestFile = dataPath.resolve("type=request_for_quote/instrument=" + INSTRUMENT
                + "/date=20250101/data.jsonl");
        Path reportFile = dataPath.resolve("type=request_for_quote_report/instrument=" + INSTRUMENT
                + "/date=20250101/data.jsonl");
        Files.createDirectories(requestFile.getParent());
        Files.createDirectories(reportFile.getParent());

        RequestForQuote request = new RequestForQuote("rfq-1",
                new RequestForQuoteInstrument(INSTRUMENT, "client-1", "tier-1", 3), null, 2.0,
                startTimestamp + 1000);
        RequestForQuoteReport report = new RequestForQuoteReport("rfq-1", RequestForQuoteOutcome.Covered,
                startTimestamp + 2000);
        Files.writeString(requestFile, JSON.toJSONString(request) + System.lineSeparator());
        Files.writeString(reportFile, JSON.toJSONString(report) + System.lineSeparator());

        RecordingPublisher publisher = new RecordingPublisher();
        RequestForQuoteReplay replay = new RequestForQuoteReplay(dataPath, List.of(instrument),
                new Date(startTimestamp), new Date(startTimestamp + 2000));

        replay.notifyThrough(startTimestamp + 1500, publisher);
        assertEquals(List.of("request:rfq-1"), publisher.events);
        replay.notifyThrough(Long.MAX_VALUE, publisher);

        assertEquals(List.of("request:rfq-1", "report:rfq-1:Covered"), publisher.events);
    }

    private static class RecordingPublisher implements MarketDataConnectorPublisher {
        private final List<String> events = new ArrayList<>();

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public void notifyDepth(String topic, Depth depth) {
        }

        @Override
        public void notifyTrade(String topic, Trade trade) {
        }

        @Override
        public void notifyRequestForQuote(String topic, RequestForQuote requestForQuote) {
            events.add("request:" + requestForQuote.getRfqId());
        }

        @Override
        public void notifyRequestForQuoteReport(String topic, RequestForQuoteReport report) {
            events.add("report:" + report.getRfqId() + ":" + report.getOutcome());
        }
    }
}
