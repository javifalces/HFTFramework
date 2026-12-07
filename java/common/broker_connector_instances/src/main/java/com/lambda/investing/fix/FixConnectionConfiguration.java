package com.lambda.investing.fix;

import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

@Getter
@Setter
@ToString
public class FixConnectionConfiguration {

    private FixVersion fixVersion = FixVersion.FIX44;
    private String host = "localhost";
    private int port = 9880;
    private String senderCompId;
    private String targetCompId;
    private String senderSubId;
    private String targetSubId;
    private String username;
    @ToString.Exclude
    private String password;
    private int heartbeatSeconds = 30;
    private boolean resetSeqNumOnLogon;
    private long logonTimeoutMs = 10_000;
    private long reconnectMs = 5_000;
    private String account;
    private char handlInst = '1';
    private char limitTimeInForce = '0';
    private boolean sendSecurityExchange;
    private String securityIdSource;
    private int marketDataDepth = 10;
    private boolean marketDataIncremental = true;
    private boolean marketDataSubscribeTrades = true;
    private String logDir = "fix_logs";
    private String aeronDir;
    private String libraryAeronChannel = "aeron:ipc";
    private String archiveControlChannel = "aeron:udp?endpoint=localhost:8010";
    private String archiveControlResponseChannel = "aeron:udp?endpoint=localhost:0";
    private String archiveReplicationChannel = "aeron:udp?endpoint=localhost:0";
    private boolean deleteLogDirOnStart;
    private boolean embeddedMediaDriver = true;

    public FixConnectionConfiguration() {
    }

    public FixConnectionConfiguration(String version, String host, int port, String senderCompId, String targetCompId) {
        setVersion(version);
        this.host = host;
        this.port = port;
        this.senderCompId = senderCompId;
        this.targetCompId = targetCompId;
    }

    public void setVersion(String version) {
        this.fixVersion = FixVersion.fromProperty(version);
    }

    public void setHandlInst(String handlInst) {
        if (handlInst != null && !handlInst.isEmpty()) {
            this.handlInst = handlInst.charAt(0);
        }
    }

    public void setLimitTimeInForce(String limitTimeInForce) {
        if (limitTimeInForce != null && !limitTimeInForce.isEmpty()) {
            this.limitTimeInForce = limitTimeInForce.charAt(0);
        }
    }

    public boolean hasCredentials() {
        return username != null && !username.isEmpty();
    }
}
