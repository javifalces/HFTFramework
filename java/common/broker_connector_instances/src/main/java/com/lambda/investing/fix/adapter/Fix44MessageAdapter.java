package com.lambda.investing.fix.adapter;

import com.lambda.investing.fix.codecs.fix44.FixDictionaryImpl;
import uk.co.real_logic.artio.dictionary.FixDictionary;

public class Fix44MessageAdapter extends Fix42MessageAdapter {
    @Override
    public Class<? extends FixDictionary> fixDictionary() {
        return FixDictionaryImpl.class;
    }
}
