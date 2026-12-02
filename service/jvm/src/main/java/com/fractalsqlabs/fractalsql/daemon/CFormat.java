/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * Numbers written as C's {@code printf} writes them. Results are part of the
 * daemon's answers, so they have to be the same text on every implementation;
 * Java's own formatter rounds and spells exponents differently.
 */
public final class CFormat {

    private CFormat() {}

    private static String special(double v)
    {
        final String sign = Double.doubleToRawLongBits(v) < 0 ? "-" : "";
        return sign + (Double.isNaN(v) ? "nan" : "inf");
    }

    /** {@code printf("%.<decimals>f", v)}. */
    static String fixed(double v, int decimals)
    {
        if (!Double.isFinite(v)) {
            return special(v);
        }
        final String magnitude = new BigDecimal(Math.abs(v)).setScale(decimals, RoundingMode.HALF_EVEN)
                .toPlainString();
        return Double.doubleToRawLongBits(v) < 0 ? "-" + magnitude : magnitude;
    }

    /** {@code printf("%.10f", v)}, the precision of most documents. */
    static String f10(double v)
    {
        return fixed(v, 10);
    }

    /** {@code printf("%.<precision>g", v)}. */
    public static String general(double v, int precision)
    {
        if (!Double.isFinite(v)) {
            return special(v);
        }
        final int p = precision == 0 ? 1 : precision;
        final String sign = Double.doubleToRawLongBits(v) < 0 ? "-" : "";
        if (v == 0.0) {
            return sign + "0";
        }
        final BigDecimal rounded = new BigDecimal(Math.abs(v)).round(new MathContext(p, RoundingMode.HALF_EVEN));
        final int exponent = rounded.precision() - rounded.scale() - 1;
        if (exponent >= -4 && exponent < p) {
            return sign + trim(rounded.setScale(Math.max(p - 1 - exponent, 0), RoundingMode.HALF_EVEN)
                    .toPlainString());
        }
        final String digits = rounded.unscaledValue().toString();
        final String mantissa = digits.length() > 1
                ? trim(digits.charAt(0) + "." + digits.substring(1))
                : digits;
        final int abs = Math.abs(exponent);
        return sign + mantissa + (exponent < 0 ? "e-" : "e+") + (abs < 10 ? "0" : "") + abs;
    }

    /** Drops the trailing zeros of a fraction, and the point when nothing is left of it. */
    private static String trim(String s)
    {
        if (s.indexOf('.') < 0) {
            return s;
        }
        int end = s.length();
        while (s.charAt(end - 1) == '0') {
            end--;
        }
        if (s.charAt(end - 1) == '.') {
            end--;
        }
        return s.substring(0, end);
    }

    /** {@code printf("%02x")} over every byte. */
    static String hex(byte[] bytes)
    {
        return java.util.HexFormat.of().formatHex(bytes);
    }
}
