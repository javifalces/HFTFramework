package com.lambda.investing.market_data_connector.fix;

import com.lambda.investing.model.market_data.Depth;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FixOrderBookTest {

    @Test
    public void insertsAndSortsLevelsWithinConfiguredDepth() {
        FixOrderBook book = new FixOrderBook("instrument", 2);

        assertTrue(book.update(FixOrderBook.ENTRY_BID, FixOrderBook.ACTION_NEW, 99, 2, 0));
        assertTrue(book.update(FixOrderBook.ENTRY_BID, FixOrderBook.ACTION_NEW, 100, 1, 0));
        assertFalse(book.update(FixOrderBook.ENTRY_BID, FixOrderBook.ACTION_NEW, 98, 3, 0));
        assertTrue(book.update(FixOrderBook.ENTRY_ASK, FixOrderBook.ACTION_NEW, 101, 4, 0));

        assertEquals(2, book.getBidLevels());
        assertEquals(100, book.getBidPrice(0), 0);
        assertEquals(99, book.getBidPrice(1), 0);
        assertEquals(101, book.getAskPrice(0), 0);
        assertEquals(1, book.getBidQuantity(0), 0);
    }

    @Test
    public void changesAndDeletesLevelsByPosition() {
        FixOrderBook book = new FixOrderBook("instrument", 3);
        book.update(FixOrderBook.ENTRY_ASK, FixOrderBook.ACTION_NEW, 101, 2, 0);
        book.update(FixOrderBook.ENTRY_ASK, FixOrderBook.ACTION_NEW, 102, 3, 0);

        assertTrue(book.update(FixOrderBook.ENTRY_ASK, FixOrderBook.ACTION_CHANGE, 100, 5, 2));
        assertEquals(100, book.getAskPrice(0), 0);
        assertEquals(5, book.getAskQuantity(0), 0);
        assertTrue(book.update(FixOrderBook.ENTRY_ASK, FixOrderBook.ACTION_DELETE, Double.NaN, Double.NaN, 2));
        assertEquals(1, book.getAskLevels());
        assertEquals(100, book.getAskPrice(0), 0);
    }

    @Test
    public void ignoresDeleteForUnknownPrice() {
        FixOrderBook book = new FixOrderBook("instrument", 1);
        assertFalse(book.update(FixOrderBook.ENTRY_BID, FixOrderBook.ACTION_DELETE, 99, Double.NaN, 0));
        assertEquals(0, book.getBidLevels());
    }

    @Test
    public void clearProducesAnInvalidDepthSnapshot() {
        FixOrderBook book = new FixOrderBook("instrument", 1);
        book.update(FixOrderBook.ENTRY_BID, FixOrderBook.ACTION_NEW, 99, 2, 0);
        book.update(FixOrderBook.ENTRY_ASK, FixOrderBook.ACTION_NEW, 101, 2, 0);
        Depth depth = Depth.getInstancePool();
        try {
            book.copyTo(depth, 1);
            assertTrue(depth.isDepthValid());
            book.clear();
            book.copyTo(depth, 2);
            assertFalse(depth.isDepthValid());
        } finally {
            depth.delete();
        }
    }
}
