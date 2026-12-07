package com.lambda.investing.fix;

import com.lambda.investing.fix.adapter.Fix42MessageAdapter;
import com.lambda.investing.fix.adapter.Fix44FixDictionary;
import com.lambda.investing.fix.adapter.Fix44MessageAdapter;
import com.lambda.investing.fix.adapter.Fix44MessageAdapter;
import com.lambda.investing.fix.adapter.Fix50Sp2MessageAdapter;
import com.lambda.investing.fix.adapter.FixMessageAdapter;
import uk.co.real_logic.artio.dictionary.FixDictionary;

import java.util.Locale;
import java.util.function.Supplier;

public enum FixVersion {
    FIX42("FIX.4.2", null, com.lambda.investing.fix.codecs.fix42.FixDictionaryImpl.class,
            Fix42MessageAdapter::new),
    FIX44("FIX.4.4", null, Fix44FixDictionary.class, Fix44MessageAdapter::new),
    FIX50SP2("FIXT.1.1", "9", com.lambda.investing.fix.codecs.fix50sp2.FixDictionaryImpl.class,
            Fix50Sp2MessageAdapter::new);

    private final String beginString;
    private final String defaultApplVerId;
    private final Class<? extends FixDictionary> dictionaryClass;
    private final Supplier<FixMessageAdapter> adapterFactory;

    FixVersion(String beginString, String defaultApplVerId, Class<? extends FixDictionary> dictionaryClass,
               Supplier<FixMessageAdapter> adapterFactory) {
        this.beginString = beginString;
        this.defaultApplVerId = defaultApplVerId;
        this.dictionaryClass = dictionaryClass;
        this.adapterFactory = adapterFactory;
    }

    public String getBeginString() {
        return beginString;
    }

    public String getDefaultApplVerId() {
        return defaultApplVerId;
    }

    public Class<? extends FixDictionary> getFixDictionary() {
        return dictionaryClass;
    }

    public FixMessageAdapter createAdapter() {
        return adapterFactory.get();
    }

    public static FixVersion fromProperty(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("fix.version is empty; use FIX42, FIX44, or FIX50SP2");
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT).replace(".", "").replace("_", "").replace("-", "");
        switch (normalized) {
            case "FIX42":
            case "42":
                return FIX42;
            case "FIX44":
            case "44":
                return FIX44;
            case "FIX50SP2":
            case "50SP2":
            case "FIXT11":
            case "FIX50":
                return FIX50SP2;
            default:
                throw new IllegalArgumentException("Unsupported fix.version '" + value
                        + "'; use FIX42, FIX44, or FIX50SP2");
        }
    }
}
