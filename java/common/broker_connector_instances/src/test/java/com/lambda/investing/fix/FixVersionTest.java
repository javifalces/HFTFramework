package com.lambda.investing.fix;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class FixVersionTest {

    @Test
    public void parsesSupportedFixVersionsAndAliases() {
        assertEquals(FixVersion.FIX42, FixVersion.fromProperty("FIX.4.2"));
        assertEquals(FixVersion.FIX44, FixVersion.fromProperty("44"));
        assertEquals(FixVersion.FIX50SP2, FixVersion.fromProperty("FIXT.1.1"));
    }

    @Test
    public void rejectsUnsupportedFixVersion() {
        assertThrows(IllegalArgumentException.class, () -> FixVersion.fromProperty("FIX.4.3"));
    }
}
