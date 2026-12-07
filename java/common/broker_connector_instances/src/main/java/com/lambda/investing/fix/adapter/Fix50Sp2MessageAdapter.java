package com.lambda.investing.fix.adapter;

import com.lambda.investing.fix.FixVersion;
import com.lambda.investing.fix.codecs.fix50sp2.FixDictionaryImpl;
import com.lambda.investing.fix.codecs.fix50sp2.builder.LogonEncoder;
import uk.co.real_logic.artio.builder.AbstractLogonEncoder;
import uk.co.real_logic.artio.dictionary.FixDictionary;

public class Fix50Sp2MessageAdapter extends Fix42MessageAdapter {
    @Override
    public Class<? extends FixDictionary> fixDictionary() {
        return FixDictionaryImpl.class;
    }

    @Override
    public void configureLogon(AbstractLogonEncoder logon, com.lambda.investing.fix.FixConnectionConfiguration configuration) {
        super.configureLogon(logon, configuration);
        if (logon instanceof LogonEncoder) {
            ((LogonEncoder) logon).defaultApplVerID(FixVersion.FIX50SP2.getDefaultApplVerId());
        }
    }
}
