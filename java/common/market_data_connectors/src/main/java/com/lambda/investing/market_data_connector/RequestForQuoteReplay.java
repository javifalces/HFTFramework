package com.lambda.investing.market_data_connector;

import com.alibaba.fastjson2.JSON;
import com.lambda.investing.Configuration;
import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.trading.RequestForQuote;
import com.lambda.investing.model.trading.RequestForQuoteInstrument;
import com.lambda.investing.model.trading.RequestForQuoteReport;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Comparator;
import java.util.Date;
import java.util.List;

public class RequestForQuoteReplay {
    private static final Logger logger = LogManager.getLogger(RequestForQuoteReplay.class);
    private static final String FILE_NAME = "data.jsonl";

    private final List<Event> events = new ArrayList<>();
    private int nextEvent;

    public RequestForQuoteReplay(List<Instrument> instruments, Date startTime, Date endTime) {
        this(Path.of(Configuration.getDataPath()), instruments, startTime, endTime);
    }

    RequestForQuoteReplay(Path dataPath, List<Instrument> instruments, Date startTime, Date endTime) {
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyyMMdd");
        Calendar date = Calendar.getInstance();
        date.setTime(startTime);
        while (!date.getTime().after(endTime)) {
            for (Instrument instrument : instruments) {
                if (instrument == null) {
                    continue;
                }
                String instrumentPk = instrument.getPrimaryKey();
                readEvents(path(dataPath, "request_for_quote", instrument, dateFormat.format(date.getTime())),
                        RequestForQuote.class, instrumentPk);
                readEvents(path(dataPath, "request_for_quote_report", instrument, dateFormat.format(date.getTime())),
                        RequestForQuoteReport.class, instrumentPk);
            }
            date.add(Calendar.DATE, 1);
        }
        events.sort(Comparator.comparingLong(Event::getTimestamp));
    }

    private Path path(Path dataPath, String type, Instrument instrument, String date) {
        return dataPath.resolve("type=" + type)
                .resolve("instrument=" + instrument.getPrimaryKey())
                .resolve("date=" + date)
                .resolve(FILE_NAME);
    }

    private <T> void readEvents(Path path, Class<T> eventType, String instrumentPk) {
        if (!Files.exists(path)) {
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(path)) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isBlank()) {
                    continue;
                }
                try {
                    T event = JSON.parseObject(line, eventType);
                    long timestamp = event instanceof RequestForQuote
                            ? ((RequestForQuote) event).getTimestamp()
                            : ((RequestForQuoteReport) event).getTimestamp();
                    if (timestamp <= 0) {
                        throw new IllegalArgumentException("timestamp must be positive");
                    }
                    if (event instanceof RequestForQuote requestForQuote) {
                        RequestForQuoteInstrument requestInstrument = requestForQuote.getRequestForQuoteInstrument();
                        if (requestInstrument == null) {
                            requestInstrument = new RequestForQuoteInstrument();
                            requestForQuote.setRequestForQuoteInstrument(requestInstrument);
                        }
                        if (requestInstrument.getInstrument() == null) {
                            requestInstrument.setInstrument(instrumentPk);
                        }
                    } else if (event instanceof RequestForQuoteReport report && report.getInstrument() == null) {
                        report.setInstrument(instrumentPk);
                    }
                    events.add(new Event(timestamp, event, instrumentPk));
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("Invalid RFQ event at " + path + ":" + lineNumber, e);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not read RFQ replay file " + path, e);
        }
    }

    public void notifyThrough(long timestamp, MarketDataConnectorPublisher publisher) {
        while (nextEvent < events.size() && events.get(nextEvent).timestamp <= timestamp) {
            Event replayEvent = events.get(nextEvent++);
            Object event = replayEvent.payload;
            if (event instanceof RequestForQuote) {
                publisher.notifyRequestForQuote(replayEvent.instrumentPk, (RequestForQuote) event);
            } else {
                publisher.notifyRequestForQuoteReport(replayEvent.instrumentPk, (RequestForQuoteReport) event);
            }
        }
    }

    public long getFirstTimestamp(long defaultTimestamp) {
        return events.isEmpty() ? defaultTimestamp : Math.min(defaultTimestamp, events.get(0).timestamp);
    }

    public long getLastTimestamp(long defaultTimestamp) {
        return events.isEmpty() ? defaultTimestamp : Math.max(defaultTimestamp, events.get(events.size() - 1).timestamp);
    }

    public boolean isEmpty() {
        return events.isEmpty();
    }

    private static final class Event {
        private final long timestamp;
        private final Object payload;
        private final String instrumentPk;

        private Event(long timestamp, Object payload, String instrumentPk) {
            this.timestamp = timestamp;
            this.payload = payload;
            this.instrumentPk = instrumentPk;
        }

        private long getTimestamp() {
            return timestamp;
        }
    }
}
