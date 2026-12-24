package com.lambda.investing.algorithmic_trading.observer;

import com.lambda.investing.algorithmic_trading.AlgorithmObserver;
import com.lambda.investing.algorithmic_trading.pnl_calculation.PortfolioSnapshot;
import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.Trade;
import com.lambda.investing.model.trading.ExecutionReport;
import com.lambda.investing.model.trading.OrderRequest;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.FileAppender;
import org.apache.logging.log4j.core.appender.RollingFileAppender;

import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * Paper-trading observer that appends one CSV row per minute with the {@link PortfolioSnapshot}
 * aggregated variables (pnl evolution). Uses the dedicated log4j2 logger named after this class' FQCN,
 * same pattern as {@link LiveTradeReport}.
 */
public class PortfolioReport implements AlgorithmObserver {

    private static final Logger reportLogger = LogManager.getLogger(PortfolioReport.class);
    private static final long REPORT_INTERVAL_MS = 60_000L;
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());
    private static final String CSV_HEADER = "timestamp,date,algorithmInfo,netInvestment,grossInvestment,realizedPnl,unrealizedPnl,totalPnl,totalFees,realizedFees,unrealizedFees,netPosition";

    // log4j2.xml reads this as $${sys:report.header.portfolio} to write the header on each new file
    static {
        System.setProperty("report.header.portfolio", CSV_HEADER);
    }

    private boolean headerWritten = false;
    private long lastReportMinute = -1;

    @Override
    public synchronized void onUpdatePortfolioSnapshot(String algorithmInfo, PortfolioSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        long timestamp = snapshot.lastTimestampUpdate > 0 ? snapshot.lastTimestampUpdate : System.currentTimeMillis();
        long minute = timestamp / REPORT_INTERVAL_MS;
        if (minute == lastReportMinute) {
            return;
        }
        lastReportMinute = minute;
        writeHeaderIfNeeded();
        reportLogger.info("{},{},{},{},{},{},{},{},{},{},{},{}", timestamp,
                DATE_FORMATTER.format(Instant.ofEpochMilli(timestamp)), algorithmInfo,
                snapshot.netInvestment, snapshot.grossInvestment, snapshot.realizedPnl, snapshot.unrealizedPnl,
                snapshot.totalPnl, snapshot.totalFees, snapshot.realizedFees, snapshot.unrealizedFees,
                snapshot.netPosition);
    }

    private void writeHeaderIfNeeded() {
        if (headerWritten) {
            return;
        }
        String logFileName = getReportLogFileName();
        if (logFileName != null) {
            File logFile = new File(logFileName);
            if (logFile.exists() && logFile.length() > 0) {
                headerWritten = true;
                return;
            }
        }
        reportLogger.info(CSV_HEADER);
        headerWritten = true;
    }

    private String getReportLogFileName() {
        try {
            LoggerContext context = (LoggerContext) LogManager.getContext(false);
            org.apache.logging.log4j.core.Logger coreLogger = context.getLogger(PortfolioReport.class.getName());
            for (var entry : coreLogger.getAppenders().entrySet()) {
                var appender = entry.getValue();
                if (appender instanceof RollingFileAppender) {
                    return ((RollingFileAppender) appender).getFileName();
                } else if (appender instanceof FileAppender) {
                    return ((FileAppender) appender).getFileName();
                }
            }
        } catch (Exception e) {
            reportLogger.debug("Could not determine log file name, will write header: {}", e.getMessage());
        }
        return null;
    }

    @Override
    public void onExecutionReportUpdate(String algorithmInfo, ExecutionReport executionReport) {
    }

    @Override
    public void onUpdateDepth(String algorithmInfo, Depth depth) {
    }

    @Override
    public void onUpdateTrade(String algorithmInfo, Trade trade) {
    }

    @Override
    public void onUpdateParams(String algorithmInfo, Map<String, Object> newParams) {
    }

    @Override
    public void onUpdateMessage(String algorithmInfo, String name, String body) {
    }

    @Override
    public void onOrderRequest(String algorithmInfo, OrderRequest orderRequest) {
    }

    @Override
    public void onCustomColumns(long timestamp, String algorithmInfo, String instrumentPk, String key, Double value) {
    }
}
