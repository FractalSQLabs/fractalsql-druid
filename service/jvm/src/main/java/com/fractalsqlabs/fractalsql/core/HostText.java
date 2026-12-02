/* SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.core;

/**
 * The engine's number reader, for a host that parses text before handing it over.
 *
 * <p>It lives in the engine's package so that the daemon and the engine read a
 * number the same way, down to the last bit and the same range errors.
 */
public final class HostText {

    /**
     * What {@link #strtod} read.
     *
     * @param value      the number
     * @param end        the index after the last character used; the start if nothing was a number
     * @param outOfRange the value overflowed or underflowed
     */
    public record Number(double value, int end, boolean outOfRange) {
    }

    private HostText() {
    }

    /**
     * Reads the longest number at {@code from}, as C's {@code strtod} does. Text ends
     * at {@code limit} or at a zero byte.
     */
    public static Number strtod(byte[] text, int from, int limit) {
        CNumber.Parsed parsed = CNumber.parse(text, from, limit);
        return new Number(parsed.value, parsed.end, parsed.outOfRange);
    }
}
