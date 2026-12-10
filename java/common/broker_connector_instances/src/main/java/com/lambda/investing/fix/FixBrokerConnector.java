package com.lambda.investing.fix;

import com.lambda.investing.fix.adapter.FixMarketDataRequestParameters;
import com.lambda.investing.fix.adapter.FixMessageAdapter;
import com.lambda.investing.fix.adapter.FixOrderParameters;
import com.lambda.investing.fix.adapter.FixQuoteParameters;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.builder.AbstractLogonEncoder;
import uk.co.real_logic.artio.builder.AbstractLogoutEncoder;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.library.SessionConfiguration;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.session.SessionCustomisationStrategy;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static uk.co.real_logic.artio.util.MessageTypeEncoding.packMessageType;

public class FixBrokerConnector implements SessionHandler {
    public static final long NOT_CONNECTED = -1000;
    public static final long SEND_ERROR = -1001;

    public static final long EXECUTION_REPORT = packMessageType("8");
    public static final long ORDER_CANCEL_REJECT = packMessageType("9");
    public static final long MARKET_DATA_SNAPSHOT = packMessageType("W");
    public static final long MARKET_DATA_INCREMENTAL = packMessageType("X");
    public static final long MARKET_DATA_REQUEST_REJECT = packMessageType("Y");
    public static final long BUSINESS_MESSAGE_REJECT = packMessageType("j");
    public static final long QUOTE_REQUEST = packMessageType("R");
    public static final long QUOTE_STATUS_REPORT = packMessageType("AI");

    private static final int POLL_FRAGMENT_LIMIT = 20;
    private static final Map<String, FixBrokerConnector> INSTANCES = new ConcurrentHashMap<>();

    private final Logger logger = LogManager.getLogger(FixBrokerConnector.class);
    private final FixConnectionConfiguration configuration;
    private final FixVersion fixVersion;
    private final FixMessageAdapter adapter;
    private final List<FixApplicationListener> listeners = new CopyOnWriteArrayList<>();
    private final Object lifecycleLock = new Object();
    private final Object sendLock = new Object();

    private ArchivingMediaDriver mediaDriver;
    private FixEngine engine;
    private FixLibrary library;
    private Reply<Session> pendingLogon;
    private volatile Session session;
    private volatile boolean running;
    private volatile long nextConnectionAttemptMs;
    private Thread pollerThread;

    public static FixBrokerConnector getInstance(FixConnectionConfiguration configuration) {
        String key = configuration.getHost() + ":" + configuration.getPort() + ":"
                + configuration.getSenderCompId() + ":" + configuration.getTargetCompId() + ":"
                + configuration.getFixVersion();
        return INSTANCES.computeIfAbsent(key, ignored -> new FixBrokerConnector(configuration));
    }

    public FixBrokerConnector(FixConnectionConfiguration configuration) {
        this.configuration = configuration;
        this.fixVersion = configuration.getFixVersion();
        this.adapter = fixVersion.createAdapter();
    }

    public FixConnectionConfiguration getConfiguration() {
        return configuration;
    }

    public FixVersion getFixVersion() {
        return fixVersion;
    }

    public boolean isLoggedOn() {
        Session current = session;
        return current != null && current.isActive();
    }

    public void register(FixApplicationListener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
            if (isLoggedOn()) {
                listener.onLogon(this);
            }
        }
    }

    public void deregister(FixApplicationListener listener) {
        listeners.remove(listener);
    }

    public void start() {
        synchronized (lifecycleLock) {
            if (running) {
                return;
            }
            String aeronDir = configuration.getAeronDir();
            if (aeronDir == null || aeronDir.isEmpty()) {
                aeronDir = new File(System.getProperty("java.io.tmpdir"),
                        "aeron-fix-" + configuration.getSenderCompId() + "-" + configuration.getTargetCompId())
                        .getAbsolutePath();
            }
            try {
                if (configuration.isEmbeddedMediaDriver()) {
                    MediaDriver.Context driverContext = new MediaDriver.Context()
                            .aeronDirectoryName(aeronDir)
                            .threadingMode(ThreadingMode.SHARED)
                            .dirDeleteOnStart(false)
                            .dirDeleteOnShutdown(false);
                    Archive.Context archiveContext = new Archive.Context()
                            .aeronDirectoryName(aeronDir)
                            .archiveDir(new File(configuration.getLogDir(), "archive"))
                            .controlChannel(configuration.getArchiveControlChannel())
                            .replicationChannel(configuration.getArchiveReplicationChannel())
                            .deleteArchiveOnStart(configuration.isDeleteLogDirOnStart())
                            .threadingMode(ArchiveThreadingMode.SHARED);
                    mediaDriver = ArchivingMediaDriver.launch(driverContext, archiveContext);
                }

                EngineConfiguration engineConfiguration = new EngineConfiguration();
                engineConfiguration.libraryAeronChannel(configuration.getLibraryAeronChannel());
                engineConfiguration.logFileDir(configuration.getLogDir());
                engineConfiguration.deleteLogFileDirOnStart(configuration.isDeleteLogDirOnStart());
                engineConfiguration.acceptorfixDictionary(adapter.fixDictionary());
                engineConfiguration.aeronContext().aeronDirectoryName(aeronDir);
                engineConfiguration.aeronArchiveContext()
                        .aeronDirectoryName(aeronDir)
                        .controlRequestChannel(configuration.getArchiveControlChannel())
                        .controlResponseChannel(configuration.getArchiveControlResponseChannel());
                engine = FixEngine.launch(engineConfiguration);

                LibraryConfiguration libraryConfiguration = new LibraryConfiguration()
                        .libraryAeronChannels(Collections.singletonList(configuration.getLibraryAeronChannel()))
                        .sessionAcquireHandler(this::onSessionAcquired)
                        .sessionCustomisationStrategy(new LogonCustomisation())
                        .defaultHeartbeatIntervalInS(configuration.getHeartbeatSeconds());
                libraryConfiguration.aeronContext().aeronDirectoryName(aeronDir);
                library = FixLibrary.connect(libraryConfiguration);
                running = true;
                pollerThread = new Thread(this::pollLoop, "FixBrokerConnector-" + configuration.getSenderCompId());
                pollerThread.setDaemon(true);
                pollerThread.start();
            } catch (RuntimeException e) {
                closeInfrastructure();
                throw e;
            }
        }
    }

    public void stop() {
        running = false;
        Thread poller = pollerThread;
        if (poller != null) {
            poller.interrupt();
            try {
                poller.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lifecycleLock) {
            Session current = session;
            if (current != null && current.isActive()) {
                current.startLogout();
            }
            session = null;
            closeInfrastructure();
        }
    }

    private void closeInfrastructure() {
        CloseHelper.quietClose(library);
        CloseHelper.quietClose(engine);
        CloseHelper.quietClose(mediaDriver);
        library = null;
        engine = null;
        mediaDriver = null;
        pendingLogon = null;
        pollerThread = null;
    }

    private void pollLoop() {
        IdleStrategy idleStrategy = new BackoffIdleStrategy(100, 10, 1_000, 1_000_000);
        while (running) {
            int work = 0;
            try {
                FixLibrary currentLibrary = library;
                if (currentLibrary == null) {
                    break;
                }
                work = currentLibrary.poll(POLL_FRAGMENT_LIMIT);
                work += manageConnection(System.currentTimeMillis());
            } catch (Exception e) {
                logger.error("Error on FIX poller", e);
            }
            idleStrategy.idle(work);
        }
    }

    private int manageConnection(long nowMs) {
        Reply<Session> reply = pendingLogon;
        if (reply != null) {
            if (reply.isExecuting()) {
                return 0;
            }
            pendingLogon = null;
            if (reply.hasCompleted()) {
                session = reply.resultIfPresent();
                logger.info("FIX {} session logged on {} -> {}", fixVersion,
                        configuration.getSenderCompId(), configuration.getTargetCompId());
                for (FixApplicationListener listener : listeners) {
                    try {
                        listener.onLogon(this);
                    } catch (RuntimeException e) {
                        logger.error("FIX logon listener failed", e);
                    }
                }
            } else {
                logger.error("FIX logon failed: state={}, error={}", reply.state(), reply.error());
                nextConnectionAttemptMs = nowMs + configuration.getReconnectMs();
            }
            return 1;
        }
        if (session == null && nowMs >= nextConnectionAttemptMs && library != null && library.isConnected()) {
            pendingLogon = library.initiate(SessionConfiguration.builder()
                    .address(configuration.getHost(), configuration.getPort())
                    .senderCompId(configuration.getSenderCompId())
                    .targetCompId(configuration.getTargetCompId())
                    .senderSubId(configuration.getSenderSubId())
                    .targetSubId(configuration.getTargetSubId())
                    .resetSeqNum(configuration.isResetSeqNumOnLogon())
                    .timeoutInMs(configuration.getLogonTimeoutMs())
                    .fixDictionary(adapter.fixDictionary())
                    .build());
            return 1;
        }
        return 0;
    }

    private SessionHandler onSessionAcquired(Session acquiredSession, SessionAcquiredInfo info) {
        session = acquiredSession;
        return this;
    }

    public long sendNewOrderSingle(FixOrderParameters order) {
        synchronized (sendLock) {
            return sendLocked(adapter.newOrderSingle(order));
        }
    }

    public long sendOrderCancelRequest(FixOrderParameters order) {
        synchronized (sendLock) {
            return sendLocked(adapter.orderCancelRequest(order));
        }
    }

    public long sendOrderCancelReplaceRequest(FixOrderParameters order) {
        synchronized (sendLock) {
            return sendLocked(adapter.orderCancelReplaceRequest(order));
        }
    }

    public long sendMarketDataRequest(FixMarketDataRequestParameters request) {
        synchronized (sendLock) {
            return sendLocked(adapter.marketDataRequest(request));
        }
    }

    public long sendQuote(FixQuoteParameters quote) {
        synchronized (sendLock) {
            return sendLocked(adapter.quote(quote));
        }
    }

    public long sendQuoteCancel(FixQuoteParameters quote) {
        synchronized (sendLock) {
            return sendLocked(adapter.quoteCancel(quote));
        }
    }

    private long sendLocked(uk.co.real_logic.artio.builder.Encoder encoder) {
        Session current = session;
        if (current == null || !current.isActive()) {
            return NOT_CONNECTED;
        }
        try {
            return current.trySend(encoder);
        } catch (RuntimeException e) {
            logger.error("Unable to encode FIX message type {}", encoder.messageType(), e);
            return SEND_ERROR;
        }
    }

    @Override
    public Action onMessage(DirectBuffer buffer, int offset, int length, int libraryId, Session messageSession,
                           int sequenceIndex, long messageType, long timestampNs, long timestampMs,
                           OnMessageInfo messageInfo) {
        for (FixApplicationListener listener : listeners) {
            try {
                listener.onMessage(this, messageType, buffer, offset, length, timestampMs);
            } catch (RuntimeException e) {
                logger.error("FIX message listener failed for type {}", messageType, e);
            }
        }
        return Action.CONTINUE;
    }

    @Override
    public void onTimeout(int libraryId, Session timedOutSession) {
        logger.warn("FIX session timed out");
    }

    @Override
    public void onSlowStatus(int libraryId, Session slowSession, boolean isSlow) {
        if (isSlow) {
            logger.warn("FIX session is a slow consumer");
        }
    }

    @Override
    public Action onDisconnect(int libraryId, Session disconnectedSession, DisconnectReason reason) {
        session = null;
        nextConnectionAttemptMs = System.currentTimeMillis() + configuration.getReconnectMs();
        logger.warn("FIX session disconnected: {}", reason);
        for (FixApplicationListener listener : listeners) {
            try {
                listener.onDisconnect(this);
            } catch (RuntimeException e) {
                logger.error("FIX disconnect listener failed", e);
            }
        }
        return Action.CONTINUE;
    }

    @Override
    public void onSessionStart(Session startedSession) {
        session = startedSession;
    }

    private final class LogonCustomisation implements SessionCustomisationStrategy {
        @Override
        public void configureLogon(AbstractLogonEncoder logon, long sessionId) {
            adapter.configureLogon(logon, configuration);
        }

        @Override
        public void configureLogout(AbstractLogoutEncoder logout, long sessionId) {
        }
    }
}
