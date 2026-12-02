/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.HostText;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The text forms of the vector, corpus and index arguments: numbers separated by
 * commas, spaces or brackets, corpus rows separated by semicolons or by
 * {@code ],[}. Every failure is a failed call.
 */
final class Parse {

    /** The most elements one vector may hold. */
    static final int MAX_ELEMENTS = 1024 * 1024;
    /** The most values a corpus may hold: what one Java array can. */
    private static final int MAX_CORPUS_VALUES = Integer.MAX_VALUE - 8;

    private Parse() {}

    private static boolean space(byte c)
    {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    private static boolean between(byte c)
    {
        return space(c) || c == ',' || c == '[' || c == ']';
    }

    /** The text from {@code p} to a zero byte, at most {@code max} bytes. */
    private static String near(byte[] s, int p, int limit, int max)
    {
        int n = 0;
        while (p + n < limit && n < max && s[p + n] != 0) {
            n++;
        }
        return new String(s, p, n, StandardCharsets.UTF_8);
    }

    static double[] vector(byte[] text) throws Udf.Failed
    {
        return vector(text, 0, text.length);
    }

    /** One vector from the bytes between {@code from} and {@code to}; at least one element. */
    static double[] vector(byte[] s, int from, int to) throws Udf.Failed
    {
        final Row row = new Row();
        row.read(s, from, to);
        return row.length == row.values.length ? row.values : Arrays.copyOf(row.values, row.length);
    }

    /** The numbers of one vector, in an array that can be used again for the next. */
    private static final class Row {
        double[] values = new double[16];
        int length;

        void read(byte[] s, int from, int to) throws Udf.Failed
        {
            int n = 0;
            int p = from;
            while (p < to && s[p] != 0) {
                Cancel.check();
                while (p < to && between(s[p])) {
                    p++;
                }
                if (p >= to || s[p] == 0) {
                    break;
                }
                final HostText.Number number = HostText.strtod(s, p, to);
                if (number.end() == p) {
                    throw new Udf.Failed("fractalsql: invalid number near '" + near(s, p, to, 20) + "'");
                }
                if (number.outOfRange()) {
                    throw new Udf.Failed("fractalsql: value out of range");
                }
                if (!Double.isFinite(number.value())) {
                    throw new Udf.Failed("fractalsql: non-finite vector element");
                }
                if (n == MAX_ELEMENTS) {
                    throw new Udf.Failed("fractalsql: vector exceeds " + MAX_ELEMENTS + " elements");
                }
                if (n == values.length) {
                    values = Arrays.copyOf(values, n * 2);
                }
                values[n++] = number.value();
                p = number.end();
            }
            if (n == 0) {
                throw new Udf.Failed("fractalsql: vector must have at least one element");
            }
            length = n;
        }
    }

    /** Corpus rows one after another. */
    record Corpus(double[] values, int rows, int dim) {}

    /**
     * A corpus. A {@code dim} of 0 takes the first row's; otherwise every row must
     * have it. Text holding no numbers is a corpus of no rows.
     */
    static Corpus corpus(byte[] s, int dim) throws Udf.Failed
    {
        int length = s.length;
        boolean bracketed = false;
        int i = 0;
        while (i < length && space(s[i])) {
            i++;
        }
        if (i < length && s[i] == '[') {
            int j = i + 1;
            while (j < length && space(s[j])) {
                j++;
            }
            if (j < length && s[j] == '[') {
                bracketed = true;
                i++;
                while (length > i && space(s[length - 1])) {
                    length--;
                }
                if (length > i && s[length - 1] == ']') {
                    length--;
                }
            }
        }
        int probe = i;
        while (probe < length && (space(s[probe]) || s[probe] == '[' || s[probe] == ']')) {
            probe++;
        }
        if (probe >= length) {
            return new Corpus(new double[0], 0, dim);
        }
        // Counted first, so that the values go into an array of their final size.
        final int expected = rowsIn(s, i, length, bracketed);
        final Row row = new Row();
        double[] store = new double[0];
        int used = 0;
        int rows = 0;
        int start = i;
        for (; i <= length; i++) {
            if (!separator(s, i, start, length, bracketed)) {
                continue;
            }
            Cancel.check();
            final int from = rowStart(s, start, i);
            final int end = rowEnd(s, start, i);
            if (from < end) {
                row.read(s, from, end);
                if (dim == 0) {
                    dim = row.length;
                }
                if (row.length != dim) {
                    throw new Udf.Failed("fractalsql: corpus row " + rows + " has dim " + row.length
                            + ", expected " + dim);
                }
                if ((long) used + dim > store.length) {
                    if ((long) used + dim > MAX_CORPUS_VALUES) {
                        throw new Udf.Failed("fractalsql: corpus is too large to index");
                    }
                    // Every value takes two bytes of text, which bounds what a wrong count could ask for.
                    final long all = Math.min((long) expected * dim, (length - from) / 2L + dim);
                    final long need = Math.max((long) used + dim, used == 0 ? all : 2L * store.length);
                    store = Arrays.copyOf(store, (int) Math.min(need, MAX_CORPUS_VALUES));
                }
                System.arraycopy(row.values, 0, store, used, dim);
                used += dim;
                rows++;
            }
            start = i < length && s[i] == '[' ? i : i + 1;
        }
        return new Corpus(used == store.length ? store : Arrays.copyOf(store, used), rows, dim);
    }

    private static boolean separator(byte[] s, int i, int start, int length, boolean bracketed)
    {
        return i == length || s[i] == ';' || bracketed && s[i] == '[' && i > start;
    }

    /** Where a row's numbers begin, past its opening brackets. */
    private static int rowStart(byte[] s, int start, int end)
    {
        int from = start;
        final int to = rowEnd(s, start, end);
        while (from < to && (space(s[from]) || s[from] == '[')) {
            from++;
        }
        return from;
    }

    /** Where a row's numbers end, before its closing brackets and commas. */
    private static int rowEnd(byte[] s, int start, int end)
    {
        while (end > start && (space(s[end - 1]) || s[end - 1] == ']' || s[end - 1] == ',')) {
            end--;
        }
        return end;
    }

    /** How many rows with something in them a corpus holds. */
    private static int rowsIn(byte[] s, int from, int length, boolean bracketed)
    {
        int rows = 0;
        int start = from;
        for (int i = from; i <= length; i++) {
            if (!separator(s, i, start, length, bracketed)) {
                continue;
            }
            if (rowStart(s, start, i) < rowEnd(s, start, i)) {
                rows++;
            }
            start = i < length && s[i] == '[' ? i : i + 1;
        }
        return rows;
    }

    /** Non-negative integers, such as the vertex numbers of edges and faces. */
    static long[] indexes(byte[] s) throws Udf.Failed
    {
        long[] v = new long[16];
        int n = 0;
        int p = 0;
        final int to = s.length;
        while (p < to && s[p] != 0) {
            Cancel.check();
            while (p < to && between(s[p])) {
                p++;
            }
            if (p >= to || s[p] == 0) {
                break;
            }
            if (s[p] == '-') {
                throw new Udf.Failed("fractalsql: index must be non-negative near '" + near(s, p, to, 20) + "'");
            }
            final Integer64 number = strtoll(s, p, to);
            if (number.end == p) {
                throw new Udf.Failed("fractalsql: invalid index near '" + near(s, p, to, 20) + "'");
            }
            if (number.outOfRange || number.value < 0) {
                throw new Udf.Failed("fractalsql: index out of range near '" + near(s, p, to, 20) + "'");
            }
            if (n == v.length) {
                v = Arrays.copyOf(v, n * 2);
            }
            v[n++] = number.value;
            p = number.end;
        }
        return Arrays.copyOf(v, n);
    }

    /** What {@link #strtoll} read: the value, where it stopped, and whether it overflowed. */
    record Integer64(long value, int end, boolean outOfRange) {}

    /** Reads a base 10 integer as C's {@code strtoll} does; text ends at {@code limit} or a zero byte. */
    static Integer64 strtoll(byte[] s, int from, int limit)
    {
        int i = from;
        while (i < limit && (s[i] == ' ' || s[i] >= '\t' && s[i] <= '\r')) {
            i++;
        }
        final boolean negative = i < limit && s[i] == '-';
        if (negative || i < limit && s[i] == '+') {
            i++;
        }
        // Collected as a negative number, whose range is the wider one.
        long v = 0;
        boolean overflow = false;
        boolean any = false;
        for (; i < limit && s[i] >= '0' && s[i] <= '9'; i++) {
            final int d = s[i] - '0';
            any = true;
            if (v < (Long.MIN_VALUE + d) / 10) {
                overflow = true;
            } else {
                v = v * 10 - d;
            }
        }
        if (!any) {
            return new Integer64(0, from, false);
        }
        if (!negative && v == Long.MIN_VALUE) {
            overflow = true;
        }
        if (overflow) {
            return new Integer64(negative ? Long.MIN_VALUE : Long.MAX_VALUE, i, true);
        }
        return new Integer64(negative ? v : -v, i, false);
    }
}
