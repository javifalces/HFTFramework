package com.lambda.investing.fix;

import com.lambda.investing.fix.adapter.FixInstrumentFields;
import com.lambda.investing.model.asset.Instrument;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class FixInstrumentMapper {
    private final FixConnectionConfiguration configuration;
    private final Map<String, String> symbolToInstrumentPk = new ConcurrentHashMap<>();
    private final Map<String, String> securityIdToInstrumentPk = new ConcurrentHashMap<>();

    public FixInstrumentMapper(FixConnectionConfiguration configuration) {
        this.configuration = configuration;
    }

    public void register(Instrument instrument) {
        symbolToInstrumentPk.put(instrument.getSymbol(), instrument.getPrimaryKey());
        if (hasSecurityId(instrument)) {
            securityIdToInstrumentPk.put(instrument.getIsin(), instrument.getPrimaryKey());
        }
    }

    public void fill(FixInstrumentFields fields, Instrument instrument) {
        register(instrument);
        fields.resetInstrument();
        fields.symbol = instrument.getSymbol();
        if (hasSecurityId(instrument)) {
            fields.securityId = instrument.getIsin();
            fields.securityIdSource = configuration.getSecurityIdSource();
        }
        if (configuration.isSendSecurityExchange() && instrument.getMarket() != null) {
            fields.securityExchange = instrument.getMarket();
        }
    }

    private boolean hasSecurityId(Instrument instrument) {
        return configuration.getSecurityIdSource() != null && !configuration.getSecurityIdSource().isEmpty()
                && instrument.getIsin() != null && !instrument.getIsin().isEmpty();
    }

    public String getInstrumentPkBySymbol(String symbol) {
        return symbol == null ? null : symbolToInstrumentPk.get(symbol);
    }

    public String getInstrumentPkBySecurityId(String securityId) {
        return securityId == null ? null : securityIdToInstrumentPk.get(securityId);
    }

    public String findInstrumentPk(FixTagReader message) {
        String instrumentPk = getInstrumentPkBySecurityId(message.getString(FixTags.SECURITY_ID));
        return instrumentPk != null ? instrumentPk : getInstrumentPkBySymbol(message.getString(FixTags.SYMBOL));
    }
}
