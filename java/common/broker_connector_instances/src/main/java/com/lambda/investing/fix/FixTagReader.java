package com.lambda.investing.fix;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import java.nio.charset.StandardCharsets;

public final class FixTagReader {

    private static final byte SOH = 1;
    private static final byte EQUALS = '=';
    private static final double[] POWERS_OF_TEN = {1, 10, 100, 1_000, 10_000, 100_000, 1_000_000,
            10_000_000, 100_000_000, 1_000_000_000, 10_000_000_000d, 100_000_000_000d,
            1_000_000_000_000d, 10_000_000_000_000d, 100_000_000_000_000d,
            1_000_000_000_000_000d, 10_000_000_000_000_000d, 100_000_000_000_000_000d,
            1_000_000_000_000_000_000d};
    private final UnsafeBuffer byteArrayBuffer = new UnsafeBuffer(new byte[0]);
    private DirectBuffer buffer;
    private int start;
    private int end;
    private int position;
    private int tag = -1;
    private int valueOffset;
    private int valueLength;

    public FixTagReader wrap(DirectBuffer buffer, int offset, int length) {
        this.buffer = buffer;
        this.start = offset;
        this.position = offset;
        this.end = offset + length;
        this.tag = -1;
        this.valueOffset = offset;
        this.valueLength = 0;
        return this;
    }

    public FixTagReader wrap(byte[] message) {
        byteArrayBuffer.wrap(message);
        return wrap(byteArrayBuffer, 0, message.length);
    }

    public boolean next() {
        if (position >= end) {
            return false;
        }
        int parsedTag = 0;
        int index = position;
        while (index < end && buffer.getByte(index) != EQUALS) {
            byte digit = buffer.getByte(index++);
            if (digit < '0' || digit > '9') {
                position = end;
                return false;
            }
            parsedTag = parsedTag * 10 + digit - '0';
        }
        if (index >= end || index == position) {
            position = end;
            return false;
        }
        int start = ++index;
        while (index < end && buffer.getByte(index) != SOH) {
            index++;
        }
        if (index == end) {
            position = end;
            return false;
        }
        tag = parsedTag;
        valueOffset = start;
        valueLength = index - start;
        position = index + 1;
        return true;
    }

    public boolean find(int tagToFind) {
        position = start;
        tag = -1;
        while (next()) {
            if (tag == tagToFind) {
                return true;
            }
        }
        return false;
    }

    public int tag() {
        return tag;
    }

    public int valueLength() {
        return valueLength;
    }

    public char charValue() {
        return valueLength == 0 ? 0 : (char) buffer.getByte(valueOffset);
    }

    public long longValue() {
        if (valueLength == 0) {
            return 0;
        }
        long result = 0;
        boolean negative = false;
        int index = 0;
        if (buffer.getByte(valueOffset) == '-') {
            negative = true;
            index++;
        }
        for (; index < valueLength; index++) {
            byte digit = buffer.getByte(valueOffset + index);
            if (digit < '0' || digit > '9') {
                break;
            }
            result = result * 10 + digit - '0';
        }
        return negative ? -result : result;
    }

    public int intValue() {
        return (int) longValue();
    }

    public double doubleValue() {
        if (valueLength == 0) {
            return Double.NaN;
        }
        long mantissa = 0;
        int scale = 0;
        boolean decimal = false;
        boolean negative = false;
        int index = 0;
        if (buffer.getByte(valueOffset) == '-') {
            negative = true;
            index++;
        }
        for (; index < valueLength; index++) {
            byte current = buffer.getByte(valueOffset + index);
            if (current == '.' && !decimal) {
                decimal = true;
                continue;
            }
            if (current < '0' || current > '9') {
                return Double.NaN;
            }
            mantissa = mantissa * 10 + current - '0';
            if (decimal) {
                scale++;
            }
        }
        double divisor = scale < POWERS_OF_TEN.length ? POWERS_OF_TEN[scale] : Double.POSITIVE_INFINITY;
        double result = mantissa / divisor;
        return negative ? -result : result;
    }

    public String valueAsString() {
        byte[] value = new byte[valueLength];
        buffer.getBytes(valueOffset, value);
        return new String(value, StandardCharsets.US_ASCII);
    }

    public String getString(int tagToFind) {
        return find(tagToFind) ? valueAsString() : null;
    }

    public char getChar(int tagToFind) {
        return find(tagToFind) ? charValue() : 0;
    }

    public double getDouble(int tagToFind) {
        return find(tagToFind) ? doubleValue() : Double.NaN;
    }

    public long getLong(int tagToFind) {
        return find(tagToFind) ? longValue() : 0;
    }

    public int getInt(int tagToFind) {
        return (int) getLong(tagToFind);
    }
}
