package com.lambda.investing.market_data_connector.parquet_file_reader;

import com.google.common.base.Stopwatch;
import com.lambda.investing.Configuration;
import com.lambda.investing.connector.ConnectorConfiguration;
import com.lambda.investing.connector.ConnectorPublisher;
import com.lambda.investing.connector.zero_mq.ZeroMqPublisher;
import com.lambda.investing.data_manager.DataManager;
import com.lambda.investing.data_manager.FileDataUtils;
import com.lambda.investing.data_manager.parquet.TableSawParquetDataManager;
import com.lambda.investing.market_data_connector.AbstractMarketDataConnectorPublisher;
import com.lambda.investing.market_data_connector.RequestForQuoteReplay;
import com.lambda.investing.model.asset.Instrument;
import com.lambda.investing.model.market_data.Depth;
import com.lambda.investing.model.market_data.DepthParquet;
import com.lambda.investing.model.market_data.Trade;
import com.lambda.investing.model.market_data.TradeParquet;
import com.lambda.investing.model.messaging.Command;
import me.tongfei.progressbar.ProgressBar;
import me.tongfei.progressbar.ProgressBarStyle;
import net.openhft.affinity.AffinityLock;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import tech.tablesaw.api.*;
import tech.tablesaw.columns.Column;

import java.io.File;
import java.text.DateFormat;
import java.text.DecimalFormat;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.lambda.investing.Configuration.BACKTEST_SYNCHRONIZED_TRADES_DEPTH_MAX_MS;
import static com.lambda.investing.data_manager.FileDataUtils.*;


public class ParquetMarketDataConnectorPublisher extends AbstractMarketDataConnectorPublisher implements Runnable {
    private static boolean ENABLE_CACHE = true;
    public static String ALGORITHM_INFO_MM = Depth.ALGORITHM_INFO_MM;
    public static String TOPIC_COMMAND = "command";

    public static Command STOP_COMMAND = new Command(Command.ClassMessage.stop.name());

    public static Command FINISHED_BACKTEST_COMMAND = new Command(Command.ClassMessage.finishedBacktest.name());
    public static Command START_COMMAND = new Command(Command.ClassMessage.start.name());

    private static long TIMEOUT_WAIT_PAUSE_MS = 60000L * 5;
    private static boolean TIMEOUT_CLOSE_PROCESS = true;

    /**
     * Disables the automatic process kill that fires when the backtest pause-timeout is
     * reached.  Call this before starting the backtest when a live monitoring UI (e.g.
     * {@code WebAlgorithmObserver}) is active so that the user can still interact with
     * the dashboard after the run finishes.
     */
    public static void setTimeoutCloseProcess(boolean timeoutCloseProcess) {
        TIMEOUT_CLOSE_PROCESS = timeoutCloseProcess;
    }
    private ParquetFileConfiguration parquetFileConfiguration;
    private RequestForQuoteReplay requestForQuoteReplay;
    protected Logger logger = LogManager.getLogger(ParquetMarketDataConnectorPublisher.class);
    private Thread readingThread;

    private DataManager dataManager;
    private Map<Date, Table> readingTable = new HashMap<>();
    private List<Date> dates;

    //static date format day/month/year hour:minute:second.millisecond
    private static DateFormat DATE_FORMAT = new SimpleDateFormat("dd/MM HH:mm:ss.SSS");//"dd/MM/yyyy HH:mm:ss.SSS"


    public ParquetMarketDataConnectorPublisher(ConnectorConfiguration connectorConfiguration,
                                               ConnectorPublisher connectorPublisher, ParquetFileConfiguration parquetFileConfiguration) {
        super("ParquetMarketDataConnectorPublisher", connectorConfiguration, connectorPublisher);

        enable = false;
        dataManager = new TableSawParquetDataManager();

        this.parquetFileConfiguration = parquetFileConfiguration;
        dates = this.parquetFileConfiguration.getDatesToLoad();
        requestForQuoteReplay = new RequestForQuoteReplay(parquetFileConfiguration.getInstruments(),
                parquetFileConfiguration.getStartTime(), parquetFileConfiguration.getEndTime());

        readingThread = new Thread(this, "backtestReader");
//        readingThread = new Thread(this::runAffinity, "backtestReader");

        this.setStatistics(null);//disable statistics
    }

    @Override
    public void start() {
        //		enable=true;
    }

    public void init() {
        startBacktest();
    }

    public void startBacktest() {
        try {
            for (Date date : this.parquetFileConfiguration.getDatesToLoad()) {
                loadPathMemory(date);
            }
            enable = false;
            readingThread.start();
        } catch (Exception e) {
            logger.error("Error loading files !!", e);
            e.printStackTrace();
            System.exit(-1);
        }
    }

    private static Table readTrade(String tradeFile, Date date, Logger logger, DataManager dataManager) {
        File file = new File(tradeFile);
        if (!file.exists()) {
            System.out.println("skipping reading date:" + date + " " + tradeFile);
            return null;
        }
        try {

            //		for (String tradeFile : parquetFileConfiguration.getTradeFilesPath()) {
            logger.info("reading {}...", tradeFile);
            int sizeMb = (int) (file.length() / 1E6);
            String sizeString = "";
            if (sizeMb > 0) {
                sizeString = Configuration.formatLog("({} MB)", sizeMb);
            } else {
                sizeMb = (int) (file.length() / 1E3);
                sizeString = Configuration.formatLog("({} KB)", sizeMb);
            }


            System.out.println(Configuration.formatLog("reading {} {}", tradeFile, sizeString));
            Table tableTrade = (Table) dataManager.getData(tradeFile, TradeParquet.class);
            tableTrade.setName(tradeFile);

            Column<String> typeColumn = StringColumn.create(TYPE_COLUMN, tableTrade.rowCount());
            typeColumn.setMissingTo("trade");
            tableTrade = tableTrade.addColumns(typeColumn);

//            Column<String> pathColumn = StringColumn.create(PATH_COLUMN, tableTrade.rowCount());
//            pathColumn.setMissingTo(tradeFile);
//            tableTrade = tableTrade.addColumns(pathColumn);

            Column<Double> timestampDiff = DoubleColumn.create(MS_TO_NEXT_UPDATE_COL, tableTrade.rowCount());
            timestampDiff.setMissingTo(1.0);
            tableTrade = tableTrade.addColumns(timestampDiff);


            Column<String> instrument = StringColumn.create(INSTRUMENT_COLUMN, tableTrade.rowCount());
            Instrument instrumentObject = PATH_TO_INSTRUMENT.get(tableTrade.name());
            instrument.setMissingTo(instrumentObject.getPrimaryKey());
            tableTrade = tableTrade.addColumns(instrument);


            logger.info("added {} ", tradeFile);
            System.out.println("added " + tradeFile);
            return tableTrade;
        } catch (Exception e) {
            logger.error("error reading {}", tradeFile, e);
            System.err.println("error reading trade date:" + date + " " + tradeFile);
            return null;
        }
    }

    private static Table readDepth(String depthFile, Date date, Logger logger, DataManager dataManager) {
        File file = new File(depthFile);
        if (!file.exists()) {
            System.out.println("skipping reading date:" + date + " " + depthFile);
            return null;
        }
        try {
            //		for (String depthFile : parquetFileConfiguration.getDepthFilesPath().get(date)) {
            logger.info("reading {}...", depthFile);
            int sizeMb = (int) (file.length() / 1E6);
            String sizeString = "";
            if (sizeMb > 0) {
                sizeString = Configuration.formatLog("({} MB)", sizeMb);
            } else {
                sizeMb = (int) (file.length() / 1E3);
                sizeString = Configuration.formatLog("({} KB)", sizeMb);
            }
            System.out.println(Configuration.formatLog("reading {} {}", depthFile, sizeString));

            Table tableDepth = (Table) dataManager.getData(depthFile, DepthParquet.class);
            tableDepth = tableDepth.setName(depthFile);

            Column<String> typeColumn = StringColumn.create(TYPE_COLUMN, tableDepth.rowCount());
            typeColumn.setMissingTo("depth");
            tableDepth = tableDepth.addColumns(typeColumn);

//            Column<String> pathColumn = StringColumn.create(PATH_COLUMN, tableDepth.rowCount());
//            typeColumn.setMissingTo(depthFile);
//            tableDepth = tableDepth.addColumns(pathColumn);

            Column<String> instrument = StringColumn.create(INSTRUMENT_COLUMN, tableDepth.rowCount());
            Instrument instrumentObject = PATH_TO_INSTRUMENT.get(tableDepth.name());
            instrument.setMissingTo(instrumentObject.getPrimaryKey());
            tableDepth = tableDepth.addColumns(instrument);

            //create a column with the Timestamp in milliseconds diff
            Column<Double> timestampDiff = tableDepth.longColumn(TIMESTAMP_COL).difference().lag(-1);
            timestampDiff.setName(MS_TO_NEXT_UPDATE_COL);
            timestampDiff.setMissingTo(0.0);
            tableDepth = tableDepth.addColumns(timestampDiff);


            logger.info("added {} ", depthFile);
            System.out.println("added " + depthFile);
            return tableDepth;
        } catch (Exception e) {
            logger.error("error reading {}", depthFile, e);
            System.err.println("error reading depth date:" + date + " " + depthFile);
            return null;
        }
    }

    private static Table readCacheFile(File cacheFile, Logger logger, CacheManager cacheManager) {
        logger.info("reading cache {}...", cacheFile.getAbsolutePath());

        int sizeMb = (int) (cacheFile.length() / 1E6);
        String sizeString = "";
        if (sizeMb > 0) {
            sizeString = Configuration.formatLog("({} MB)", sizeMb);
        } else {
            sizeMb = (int) (cacheFile.length() / 1E3);
            sizeString = Configuration.formatLog("({} KB)", sizeMb);
        }
        System.out.println(Configuration.formatLog("reading cache {} {}", cacheFile.getAbsolutePath(), sizeString));

        long currentTime = new Date().getTime();
        Table output = cacheManager.loadCache(cacheFile);
        if (output != null) {
            long elapsedSeconds = (new Date().getTime() - currentTime) / 1000;
            System.out.println(Configuration.formatLog("read cache done in {} seconds", elapsedSeconds));

            logger.info("loaded cache {}...", cacheFile.getAbsolutePath());
            return output;
        }
        return null;
    }

    private static Table loadMarketData(Date date, Date startDateTotal, Date endDateTotal, DataManager dataManager, List<String> depthFiles, List<String> tradesFile) throws Exception {
        if (startDateTotal.getTime() > endDateTotal.getTime()) {
            throw new Exception("startDateTotal>endDateTotal -> fix backtest configuration");
        }
        if (startDateTotal.getTime() == endDateTotal.getTime() && startDateTotal.getHours() == 0) {
            System.err.println("startDateTotal.getTime()==endDateTotal.getTime() and hour==0 -> change to all day date");
            endDateTotal = new Date(endDateTotal.getTime() + 23 * 60 * 60 * 1000 + 59 * 60 * 1000);
        }
        CacheManager cacheManager = new CacheManager(date, startDateTotal, endDateTotal, depthFiles, tradesFile);
        File cacheFile = cacheManager.getCacheFile();
        Logger logger = LogManager.getLogger(ParquetMarketDataConnectorPublisher.class);

        if (ENABLE_CACHE && cacheFile.exists()) {
            System.out.println(Configuration.formatLog("Cache file found {} {} reading...", cacheManager.toString(), cacheFile.getAbsolutePath()));
            Table output = readCacheFile(cacheFile, logger, cacheManager);
            if (output != null) {
                return output;
            } else {
                logger.error("error reading cache {} -> regenerate it", cacheFile.getAbsolutePath());
            }
        } else if (ENABLE_CACHE && !cacheFile.exists()) {
            System.out.println(Configuration.formatLog("Cache file not found {} {}", cacheManager.toString(), cacheFile.getAbsolutePath()));
        }

        List<Table> tablesList = new ArrayList<>();
        Table depth = null;
        if (depthFiles != null) {
            for (String depthFile : depthFiles) {
                depth = readDepth(depthFile, date, logger, dataManager);
                if (depth != null)
                    tablesList.add(depth);
            }
        }
        Table trade = null;
        if (tradesFile != null) {
            //not needed -> darwinex
            for (String tradeFile : tradesFile) {
                trade = readTrade(tradeFile, date, logger, dataManager);
                if (trade != null)
                    tablesList.add(trade);
            }
        }
        System.out.println(Configuration.formatLog("Loading data(merging/sorting {} files of {} )... ", tablesList.size(), startDateTotal, endDateTotal));
        Table output = FileDataUtils.createTableMerged(startDateTotal, endDateTotal, tablesList);

        //clean memory
        tablesList.clear();//clear memory
        if (depth != null) {
            depth.clear();
            depth = null;//delete depth from pool
        }

        if (trade != null) {
            trade.clear();
            trade = null;//delete depth from pool
        }

        if (BACKTEST_SYNCHRONIZED_TRADES_DEPTH_MAX_MS > 0 && tradesFile != null) {
            System.out.println(Configuration.formatLog("Synchronizing trades with depth until {} ms... ", BACKTEST_SYNCHRONIZED_TRADES_DEPTH_MAX_MS));
            output = FileDataUtils.AdjustTradeTimestamp(output, BACKTEST_SYNCHRONIZED_TRADES_DEPTH_MAX_MS);
        }

        if (ENABLE_CACHE) {
            System.out.println(Configuration.formatLog("Cache file saving {} {} ...", cacheManager.toString(), cacheFile.getAbsolutePath()));
            cacheManager.saveCache(output, cacheFile);
        }
        return output;

    }


    private void loadPathMemory(Date date) throws Exception {
        System.out.println("loading memory " + date.toString() + " parquet files");
        List<String> depthFiles = parquetFileConfiguration.getDepthFilesPath().get(date);
        List<String> tradesFile = parquetFileConfiguration.getTradeFilesPath().get(date);
        if (depthFiles == null && tradesFile == null) {
            System.out.println("skipping reading depth for date:" + date.toString());
            return;
        }

        Table dayData = loadMarketData(date, parquetFileConfiguration.getStartTime(), parquetFileConfiguration.getEndTime(), dataManager, depthFiles, tradesFile);

        if (dayData != null) {
            readingTable.put(date, dayData);
        }

    }

    public int getSpeed() {
        if (SPEED != Integer.MIN_VALUE) {
            return SPEED;
        }

        return parquetFileConfiguration.getSpeed();
    }

    public static void setSpeed(int speed) {
        SPEED = speed;
    }

    public void runAffinity() {
        try (AffinityLock al = AffinityLock.acquireLock(Configuration.GET_AFFINITY_CPUS())) {
            run();
        } catch (Configuration.LambdaConfigurationException e) {
            run();
        } catch (Exception e) {
            logger.warn("error AffinityLock ", e);
            if (Configuration.IS_LINUX) {
                System.err.println("error AffinityLock  -> " + e.toString());
            }
            run();
        }
    }

    @Override
    public void run() {
        int iterations = 0;
        BACKTEST_IS_READY = false;

        try {
            if (connectorPublisher instanceof ZeroMqPublisher) {
                Thread.sleep(10000);
            } else {
                Thread.sleep(1000);
            }
        } catch (InterruptedException e) {
            e.printStackTrace();
        }

        Date firstDate = this.dates.get(0);
        Table readingTableDate = readingTable.get(firstDate);
        for (Date date : dates) {
            Table dayData = readingTable.get(date);
            if (dayData != null && dayData.rowCount() > 0) {
                firstDate = date;
                readingTableDate = dayData;
                break;
            }
        }
        long timeStamp = 0;
        if (readingTableDate == null || readingTableDate.rowCount() == 0) {
            if (requestForQuoteReplay.getFirstTimestamp(0) > 0) {
                timeStamp = requestForQuoteReplay.getFirstTimestamp(System.currentTimeMillis());
                START_COMMAND.setTimestamp(timeStamp);
                notifyCommand(TOPIC_COMMAND, START_COMMAND);
                BACKTEST_IS_READY = true;
                requestForQuoteReplay.notifyThrough(Long.MAX_VALUE, this);
                timeStamp = requestForQuoteReplay.getLastTimestamp(timeStamp);
                endOfBacktest(Stopwatch.createStarted(), timeStamp);
                System.exit(0);
                return;
            }
            System.err.println(
                    "Error readingTableDate is null or size 0!! and readingTable size is " + readingTable.size()
                            + " check LAMBDA_DATA_PATH to " + Configuration.getDataPath());

            logger.error("Error readingTableDate is null  or size 0!! and readingTable size is " + readingTable.size()
                    + " check LAMBDA_DATA_PATH to " + Configuration.getDataPath());
            System.exit(-1);
        }

        timeStamp = requestForQuoteReplay.getFirstTimestamp(readingTableDate.row(0).getLong(TIMESTAMP_COL));
        START_COMMAND.setTimestamp(timeStamp);
        notifyCommand(TOPIC_COMMAND, START_COMMAND);

        long startTime = System.currentTimeMillis();
        boolean firstStart = true;

        if (parquetFileConfiguration.getInitialSleepSeconds() <= 0) {
            enable = true;
        }
        while (!enable) {
            if (firstStart) {
                firstStart = false;
                logger.info("waiting start in ParquetMarketDataConnectorPublisher to start until {} seconds",
                        parquetFileConfiguration.getInitialSleepSeconds());
            }
            long elapsedMs = System.currentTimeMillis() - startTime;

            if (elapsedMs >= parquetFileConfiguration.getInitialSleepSeconds() * 1000) {
                enable = true;
            }

            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                logger.error("can't sleep waiting ", e);
            }

        }
        long startTimeParquet = parquetFileConfiguration.getStartTime().getTime();
        long endTimeParquet = parquetFileConfiguration.getEndTime().getTime();
        if (startTimeParquet == endTimeParquet && parquetFileConfiguration.getStartTime().getHours() == 0) {
            endTimeParquet = endTimeParquet + 23 * 60 * 60 * 1000 + 59 * 60 * 1000;
        }


        Map<Instrument, Depth> lastDepth = new HashMap<>();
        Stopwatch stopwatch = Stopwatch.createStarted();

        for (Date date : dates) {
            String dateRowString = "";
            readingTableDate = readingTable.get(date);
            readingTableDate = readingTableDate.where(readingTableDate.longColumn(TIMESTAMP_COL).isBetweenInclusive(startTimeParquet, endTimeParquet));
            //System.setErr(App.ERR_STREAM_CONSOLE);
            //			new ProgressBar("parquet_reader", readingTableDate.size(), 1000, System.err, ProgressBarStyle.ASCII, "", 1L, false, (DecimalFormat)null, ChronoUnit.SECONDS, 0L, Duration.ZERO))
            //			new ProgressBar("parquet_reader", readingTableDate.size())
            try (ProgressBar pb = new ProgressBar("backtest", readingTableDate.rowCount(), 1000, System.out,
                    ProgressBarStyle.ASCII, "", 1L, false, (DecimalFormat) null, ChronoUnit.SECONDS, 0L,
                    Duration.ZERO)) {

                for (int rowNumber = 0; rowNumber < readingTableDate.rowCount(); rowNumber++) {
                    Row row = readingTableDate.row(rowNumber);
                    BACKTEST_IS_READY = true;
                    boolean timeout = waitIfPause(TIMEOUT_WAIT_PAUSE_MS);
                    if (!timeout) {
                        logger.warn("timeout waiting paused reached step not received after {} ms , resetPause and continue ", TIMEOUT_WAIT_PAUSE_MS);
                        System.err.println("WARNING: timeout waiting paused reached step not received after " + TIMEOUT_WAIT_PAUSE_MS + " ms");
                        if (TIMEOUT_CLOSE_PROCESS) {
                            System.err.println("WARNING: TIMEOUT_CLOSE_PROCESS is true, FORCE_STOP_BACKTEST");
                            logger.warn("WARNING: TIMEOUT_CLOSE_PROCESS is true, FORCE_STOP_BACKTEST");
                            FORCE_STOP_BACKTEST = true;
                        }

                        resetPause();
                    }

                    try {
                        timeStamp = row.getLong(TIMESTAMP_COL);
                        requestForQuoteReplay.notifyThrough(timeStamp, this);
                        pb.step();
                        Date dateRow = new Date(timeStamp);
                        //format dateRow to string with format DATE_FORMAT
                        dateRowString = DATE_FORMAT.format(dateRow);

                        if (Configuration.BACKTEST_MESSAGE_PRINT != null) {
                            String extraMessage = Configuration.formatLog("{}{}", dateRowString, Configuration.BACKTEST_MESSAGE_PRINT);
                            //WARNING max len of 23 characters for extraMessage, 18 in date print ->
                            pb.setExtraMessage(extraMessage);
                        } else {
                            pb.setExtraMessage(dateRowString);
                        }
                        if (startTimeParquet != endTimeParquet) {
                            if (timeStamp < startTimeParquet) {
                                //check time start in same day
                                continue;
                            }
                            if (timeStamp > endTimeParquet) {
                                //check time start in same day
                                continue;
                            }
                        }

                        String type = row.getString(TYPE_COLUMN);
                        String instrumentPk = row.getString(INSTRUMENT_COLUMN);
                        Instrument instrument = Instrument.getInstrument(instrumentPk);

                        try {
                            if (type.equalsIgnoreCase("depth")) {
                                long timeToNextUpdateMs = (long) readingTableDate.row(rowNumber).getDouble(MS_TO_NEXT_UPDATE_COL);
                                Depth depth = createDepth(row, instrument);//create depth from pool
                                if (timeToNextUpdateMs != Long.MIN_VALUE) {
                                    depth.setTimeToNextUpdateMs(timeToNextUpdateMs);
                                }
                                depth.setTimestampBrokerConnector(depth.getTimestamp());
                                String topic = getTopic(instrument);

                                if (depth.isDepthValid()) {
                                    lastDepth.put(instrument, depth);
                                    notifyDepth(topic, depth);//delete from pool
                                } else {
                                    depth.delete();//delete from pool
                                }
                            }

                            if (type.equalsIgnoreCase("trade")) {
                                long timeToNextUpdateMs = 1L;
                                Trade trade = createTrade(row, instrument);//create trade from pool
                                if (timeToNextUpdateMs != Long.MIN_VALUE) {
                                    trade.setTimeToNextUpdateMs(timeToNextUpdateMs);
                                }
                                String topic = getTopic(instrument);
                                ;
                                if (trade.isTradeValid(lastDepth.get(instrument))) {
                                    notifyTrade(topic, trade);//delete from pool
                                } else {
                                    trade.delete();//delete from pool
                                }
                            }

                        } catch (Exception ex) {
                            logger.error("Error reading row : {} ", row, ex);
                            logger.error(ex.getStackTrace());
                        }


                        sleepDifference(readingTableDate, rowNumber, timeStamp, getSpeed());
                    } catch (Exception ex) {
                        logger.error("unknown error ", ex);
                    } finally {
                        //check it always after every iteration
                        if (FORCE_STOP_BACKTEST) {
                            System.out.println("FORCE_STOP_BACKTEST detected : " + new Date(timeStamp));
                            logger.info("FORCE_STOP_BACKTEST detected in ParquetMarketDataConnectorPublisher {} ", new Date(timeStamp));
                            FORCE_STOP_BACKTEST = false;
                            break;
                        }

                    }
                }


            }


        }
        requestForQuoteReplay.notifyThrough(Long.MAX_VALUE, this);
        timeStamp = requestForQuoteReplay.getLastTimestamp(timeStamp);
        endOfBacktest(stopwatch, timeStamp);


        System.exit(0);

    }

    private void endOfBacktest(Stopwatch stopwatch, long timeStamp) {
        System.out.println("Finished reading backtest Parquet: " + stopwatch.stop());
        logger.info("************************* END OF Parquets ***************");
        logger.info("End of {} reading table", this.getClass().getSimpleName());
        logger.info("Depth.pool: {} ", Depth.logPool());
        logger.info("Trade.pool: {} ", Trade.logPool());
        //stop the algorithm
        STOP_COMMAND.setTimestamp(timeStamp);
        notifyCommand(TOPIC_COMMAND, STOP_COMMAND);
        //notify end of file => RL is going to set isDone
        notifyEndOfFile();

        //save backtest results + if exitOnStop will exit the process
        FINISHED_BACKTEST_COMMAND.setTimestamp(timeStamp);
        notifyCommand(TOPIC_COMMAND, FINISHED_BACKTEST_COMMAND);//kill the process if setExitOnStop Algorithm
    }

    private String getTopic(Instrument instrument) {
        return instrument.getPrimaryKey();
    }

    private Depth createDepth(Row row, Instrument instrument) {
        return FileDataUtils.createDepth(row, instrument, ALGORITHM_INFO_MM);
    }

    private Trade createTrade(Row row, Instrument instrument) {
        return FileDataUtils.createTrade(row, instrument, ALGORITHM_INFO_MM);
    }
}
