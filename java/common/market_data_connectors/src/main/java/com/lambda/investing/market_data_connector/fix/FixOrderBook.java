package com.lambda.investing.market_data_connector.fix;

import com.lambda.investing.model.market_data.Depth;

public final class FixOrderBook {
    public static final char ENTRY_BID = '0';
    public static final char ENTRY_ASK = '1';
    public static final char ENTRY_TRADE = '2';
    public static final char ACTION_NEW = '0';
    public static final char ACTION_CHANGE = '1';
    public static final char ACTION_DELETE = '2';

    private final String instrumentPk;
    private final double[] bidPrices;
    private final double[] bidSizes;
    private final double[] askPrices;
    private final double[] askSizes;
    private int bidLevels;
    private int askLevels;

    public FixOrderBook(String instrumentPk, int depth) {
        if (depth <= 0) {
            throw new IllegalArgumentException("depth must be positive");
        }
        this.instrumentPk = instrumentPk;
        bidPrices = new double[depth];
        bidSizes = new double[depth];
        askPrices = new double[depth];
        askSizes = new double[depth];
    }

    public void clear() {
        bidLevels = 0;
        askLevels = 0;
    }

    public boolean update(char entryType, char action, double price, double size, int positionNo) {
        if (entryType == ENTRY_TRADE) {
            return false;
        }
        boolean bid = entryType == ENTRY_BID;
        if (!bid && entryType != ENTRY_ASK) {
            throw new IllegalArgumentException("Unsupported MDEntryType " + entryType);
        }
        if (action != ACTION_NEW && action != ACTION_CHANGE && action != ACTION_DELETE) {
            throw new IllegalArgumentException("Unsupported MDUpdateAction " + action);
        }
        double[] prices = bid ? bidPrices : askPrices;
        double[] sizes = bid ? bidSizes : askSizes;
        int levels = bid ? bidLevels : askLevels;
        int index = positionNo > 0 ? positionNo - 1 : findPrice(prices, levels, price);

        if (action == ACTION_DELETE || (action != ACTION_DELETE && Double.isFinite(size) && size == 0)) {
            if (index < 0 || index >= levels) {
                return false;
            }
            remove(prices, sizes, index, levels);
            setLevelCount(bid, levels - 1);
            return true;
        }
        if (!Double.isFinite(size) || size < 0) {
            throw new IllegalArgumentException("Order book size is missing or invalid");
        }
        if (!Double.isFinite(price)) {
            if (action != ACTION_CHANGE || index < 0 || index >= levels) {
                throw new IllegalArgumentException("Order book price is missing");
            }
            price = prices[index];
        }
        if (action == ACTION_CHANGE && index >= 0 && index < levels) {
            remove(prices, sizes, index, levels);
            levels--;
            setLevelCount(bid, levels);
        } else {
            index = findPrice(prices, levels, price);
            if (index >= 0) {
                prices[index] = price;
                sizes[index] = size;
                return true;
            }
        }
        int insertion = insertionPoint(prices, levels, price, bid);
        int capacity = prices.length;
        if (insertion >= capacity) {
            return false;
        }
        int newLevels = Math.min(levels + 1, capacity);
        for (int i = newLevels - 1; i > insertion; i--) {
            prices[i] = prices[i - 1];
            sizes[i] = sizes[i - 1];
        }
        prices[insertion] = price;
        sizes[insertion] = size;
        setLevelCount(bid, newLevels);
        return true;
    }

    private static int findPrice(double[] prices, int levels, double price) {
        if (!Double.isFinite(price)) {
            return -1;
        }
        for (int i = 0; i < levels; i++) {
            if (Double.compare(prices[i], price) == 0) {
                return i;
            }
        }
        return -1;
    }

    private static int insertionPoint(double[] prices, int levels, double price, boolean bid) {
        int index = 0;
        while (index < levels && (bid ? prices[index] >= price : prices[index] <= price)) {
            index++;
        }
        return index;
    }

    private static void remove(double[] prices, double[] sizes, int index, int levels) {
        for (int i = index; i < levels - 1; i++) {
            prices[i] = prices[i + 1];
            sizes[i] = sizes[i + 1];
        }
    }

    private void setLevelCount(boolean bid, int levels) {
        if (bid) {
            bidLevels = levels;
        } else {
            askLevels = levels;
        }
    }

    public void copyTo(Depth depth, long timestamp) {
        double[] bids = new double[bidLevels];
        double[] bidQuantities = new double[bidLevels];
        double[] asks = new double[askLevels];
        double[] askQuantities = new double[askLevels];
        System.arraycopy(bidPrices, 0, bids, 0, bidLevels);
        System.arraycopy(bidSizes, 0, bidQuantities, 0, bidLevels);
        System.arraycopy(askPrices, 0, asks, 0, askLevels);
        System.arraycopy(askSizes, 0, askQuantities, 0, askLevels);
        depth.setInstrument(instrumentPk);
        depth.setTimestamp(timestamp);
        depth.setBids(bids);
        depth.setBidsQuantities(bidQuantities);
        depth.setAsks(asks);
        depth.setAsksQuantities(askQuantities);
        depth.setLevelsFromData();
    }

    public int getBidLevels() {
        return bidLevels;
    }

    public int getAskLevels() {
        return askLevels;
    }

    public String getInstrumentPk() {
        return instrumentPk;
    }

    public double getBidPrice(int index) {
        return bidPrices[index];
    }

    public double getBidQuantity(int index) {
        return bidSizes[index];
    }

    public double getAskPrice(int index) {
        return askPrices[index];
    }

    public double getAskQuantity(int index) {
        return askSizes[index];
    }
}
