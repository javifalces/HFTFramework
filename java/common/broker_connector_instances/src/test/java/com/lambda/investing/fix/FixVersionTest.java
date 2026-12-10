package com.lambda.investing.fix;

import com.lambda.investing.fix.adapter.FixOrderParameters;
import com.lambda.investing.fix.adapter.FixQuoteParameters;
import org.junit.Test;
import uk.co.real_logic.artio.util.MessageTypeEncoding;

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
    public void selectsVersionSpecificGeneratedDictionaries() throws Exception {
        assertEquals("FIX.4.2", dictionaryBeginString(FixVersion.FIX42));
        assertEquals("FIX.4.4", dictionaryBeginString(FixVersion.FIX44));
        assertEquals("FIXT.1.1", dictionaryBeginString(FixVersion.FIX50SP2));
    }

    @Test
    public void createsAnOrderEncoderForEverySupportedVersion() {
        FixOrderParameters order = new FixOrderParameters();
        order.clOrdId = "client-1";
        order.symbol = "EURUSD";
        order.side = '1';
        order.ordType = '1';
        order.quantity = 1;
        order.transactTimeMs = 1;

        for (FixVersion version : FixVersion.values()) {
            assertEquals(MessageTypeEncoding.packMessageType("D"),
                    version.createAdapter().newOrderSingle(order).messageType());
        }
    }

    @Test
    public void createsQuoteEncodersForEverySupportedVersion() {
        FixQuoteParameters quote = new FixQuoteParameters();
        quote.quoteReqId = "rfq-1";
        quote.quoteId = "rfq-1";
        quote.symbol = "EURUSD";
        quote.offerPx = 1.1;
        quote.offerSize = 1000;

        for (FixVersion version : FixVersion.values()) {
            assertEquals(MessageTypeEncoding.packMessageType("S"), version.createAdapter().quote(quote).messageType());
            assertEquals(MessageTypeEncoding.packMessageType("Z"),
                    version.createAdapter().quoteCancel(quote).messageType());
        }
    }

    @Test
    public void rejectsUnsupportedFixVersion() {
        assertThrows(IllegalArgumentException.class, () -> FixVersion.fromProperty("FIX.4.3"));
    }

    private static String dictionaryBeginString(FixVersion version) throws Exception {
        return version.getFixDictionary().getDeclaredConstructor().newInstance().beginString();
    }
}
