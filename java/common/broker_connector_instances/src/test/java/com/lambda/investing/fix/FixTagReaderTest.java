package com.lambda.investing.fix;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FixTagReaderTest {

    @Test
    public void readsTagsAndValuesFromFixMessage() {
        FixTagReader reader = new FixTagReader().wrap(
                "35=8\u000111=client-1\u000139=1\u000138=12.5\u0001".getBytes());

        assertTrue(reader.next());
        assertEquals(FixTags.MSG_TYPE, reader.tag());
        assertEquals('8', reader.charValue());
        assertTrue(reader.next());
        assertEquals(FixTags.CL_ORD_ID, reader.tag());
        assertEquals("client-1", reader.valueAsString());
        assertEquals(1, reader.getInt(FixTags.ORD_STATUS));
        assertEquals(12.5, reader.getDouble(FixTags.ORDER_QTY), 0);
    }

    @Test
    public void stopsAtMalformedTag() {
        FixTagReader reader = new FixTagReader().wrap("35=8\u0001x=bad\u000139=1\u0001".getBytes());

        assertTrue(reader.next());
        assertFalse(reader.next());
        assertFalse(reader.find(FixTags.ORD_STATUS));
    }
}
