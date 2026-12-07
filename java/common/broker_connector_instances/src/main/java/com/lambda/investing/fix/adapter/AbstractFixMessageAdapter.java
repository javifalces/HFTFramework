package com.lambda.investing.fix.adapter;

import com.lambda.investing.fix.FixConnectionConfiguration;
import uk.co.real_logic.artio.builder.AbstractLogonEncoder;
import uk.co.real_logic.artio.fields.DecimalFloat;
import uk.co.real_logic.artio.fields.ReadOnlyDecimalFloat;
import uk.co.real_logic.artio.fields.UtcTimestampEncoder;

public abstract class AbstractFixMessageAdapter implements FixMessageAdapter {
    private final DecimalFloat decimalFloat = new DecimalFloat();
    private final UtcTimestampEncoder timestampEncoder = new UtcTimestampEncoder();
    protected int timestampLength;

    protected ReadOnlyDecimalFloat decimal(double value) {
        if (!Double.isFinite(value) || !decimalFloat.fromDouble(value)) {
            throw new IllegalArgumentException("Invalid FIX decimal " + value);
        }
        return decimalFloat;
    }

    protected byte[] timestamp(long epochMillis) {
        timestampLength = timestampEncoder.encode(epochMillis > 0 ? epochMillis : System.currentTimeMillis());
        return timestampEncoder.buffer();
    }

    protected static void requireSet(String value, String name) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(name + " is required");
        }
    }

    @Override
    public void configureLogon(AbstractLogonEncoder logon, FixConnectionConfiguration configuration) {
        logon.heartBtInt(configuration.getHeartbeatSeconds());
        logon.resetSeqNumFlag(configuration.isResetSeqNumOnLogon());
        if (configuration.hasCredentials()) {
            if (logon.supportsUsername()) {
                logon.username(configuration.getUsername());
            }
            if (configuration.getPassword() != null && logon.supportsPassword()) {
                logon.password(configuration.getPassword());
            }
        }
    }
}
