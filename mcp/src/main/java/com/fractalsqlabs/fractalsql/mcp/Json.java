/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * JSON values and their text form. A value is {@code null}, {@link Boolean}, {@link Long}, {@link BigInteger} (an
 * unsigned integer too large for a long), {@link Double}, {@link String}, {@link Arr} or {@link Obj}.
 *
 * <p>The written form is stable: object keys in code point order, no spaces (or a fixed indent), and each number in one
 * spelling. The tool table's hash is taken over it.
 */
final class Json {

    /** Deeper documents are refused before they are parsed. */
    static final int MAX_DEPTH = 128;

    private Json() {}

    /** Keys in the order of their UTF-8 bytes, which is code point order. */
    private static final Comparator<String> BY_CODE_POINT = (a, b) -> {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            final int x = a.codePointAt(i);
            final int y = b.codePointAt(j);
            if (x != y) {
                return Integer.compare(x, y);
            }
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    };

    static final class Obj extends TreeMap<String, Object> {
        private static final long serialVersionUID = 1L;

        Obj()
        {
            super(BY_CODE_POINT);
        }

        Obj with(String key, Object value)
        {
            put(key, wrap(value));
            return this;
        }

        /** True when the key is present with a value other than null. */
        boolean has(String key)
        {
            return get(key) != null;
        }
    }

    static final class Arr extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        Arr with(Object value)
        {
            add(wrap(value));
            return this;
        }
    }

    static Obj obj()
    {
        return new Obj();
    }

    static Arr arr(Object... values)
    {
        final Arr a = new Arr();
        for (Object v : values) {
            a.with(v);
        }
        return a;
    }

    private static Object wrap(Object v)
    {
        if (v instanceof Integer) {
            return (long) (Integer) v;
        }
        if (v instanceof List<?> && !(v instanceof Arr)) {
            final Arr a = new Arr();
            for (Object e : (List<?>) v) {
                a.with(e);
            }
            return a;
        }
        return v;
    }

    /** A parse failure. */
    static final class Malformed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Malformed(String message)
        {
            super(message, null, false, false);
        }
    }

    static boolean nestsTooDeep(String s)
    {
        int depth = 0;
        boolean inString = false;
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '[' || c == '{') {
                if (++depth > MAX_DEPTH) {
                    return true;
                }
            } else if ((c == ']' || c == '}') && depth > 0) {
                depth--;
            }
        }
        return false;
    }

    /** Parses UTF-8 bytes; invalid UTF-8 is refused. */
    static Object parse(byte[] utf8)
    {
        try {
            return parse(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(utf8)).toString());
        } catch (CharacterCodingException e) {
            throw new Malformed("invalid UTF-8");
        }
    }

    static Object parse(String text)
    {
        final Parser p = new Parser(text);
        if (!text.isEmpty() && text.charAt(0) == '﻿') {
            p.at = 1;
        }
        p.space();
        final Object value = p.value(0);
        p.space();
        if (p.at != text.length()) {
            throw new Malformed("text after the document");
        }
        return value;
    }

    private static final class Parser {
        // The recursion is bounded well above what any caller accepts, so a hostile document cannot exhaust the stack.
        private static final int LIMIT = 2000;
        private final String s;
        private int at;

        Parser(String s)
        {
            this.s = s;
        }

        void space()
        {
            while (at < s.length()) {
                final char c = s.charAt(at);
                if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                    return;
                }
                at++;
            }
        }

        private char peek()
        {
            if (at >= s.length()) {
                throw new Malformed("unexpected end");
            }
            return s.charAt(at);
        }

        private void expect(char c)
        {
            if (peek() != c) {
                throw new Malformed("expected " + c);
            }
            at++;
        }

        Object value(int depth)
        {
            if (depth > LIMIT) {
                throw new Malformed("nesting too deep");
            }
            final char c = peek();
            if (c == '{') {
                at++;
                final Obj o = new Obj();
                space();
                if (peek() == '}') {
                    at++;
                    return o;
                }
                while (true) {
                    space();
                    final String key = string();
                    space();
                    expect(':');
                    space();
                    o.put(key, value(depth + 1));
                    space();
                    if (peek() == ',') {
                        at++;
                        continue;
                    }
                    expect('}');
                    return o;
                }
            }
            if (c == '[') {
                at++;
                final Arr a = new Arr();
                space();
                if (peek() == ']') {
                    at++;
                    return a;
                }
                while (true) {
                    space();
                    a.add(value(depth + 1));
                    space();
                    if (peek() == ',') {
                        at++;
                        continue;
                    }
                    expect(']');
                    return a;
                }
            }
            if (c == '"') {
                return string();
            }
            if (s.startsWith("true", at)) {
                at += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", at)) {
                at += 5;
                return Boolean.FALSE;
            }
            if (s.startsWith("null", at)) {
                at += 4;
                return null;
            }
            return number();
        }

        private int digits()
        {
            int n = 0;
            while (at < s.length() && s.charAt(at) >= '0' && s.charAt(at) <= '9') {
                at++;
                n++;
            }
            return n;
        }

        private Object number()
        {
            final int from = at;
            boolean integral = true;
            if (peek() == '-') {
                at++;
            }
            if (peek() == '0') {
                at++;
            } else if (digits() == 0) {
                throw new Malformed("not a value");
            }
            if (at < s.length() && s.charAt(at) == '.') {
                at++;
                integral = false;
                if (digits() == 0) {
                    throw new Malformed("no digits after the point");
                }
            }
            if (at < s.length() && (s.charAt(at) == 'e' || s.charAt(at) == 'E')) {
                at++;
                integral = false;
                if (at < s.length() && (s.charAt(at) == '+' || s.charAt(at) == '-')) {
                    at++;
                }
                if (digits() == 0) {
                    throw new Malformed("no exponent digits");
                }
            }
            final String text = s.substring(from, at);
            if (integral && text.length() <= 40) {
                final BigInteger v = new BigInteger(text);
                if (v.bitLength() < 64) {
                    return v.longValue();
                }
                if (v.signum() > 0 && v.bitLength() == 64) {
                    return v;
                }
            }
            final double d = Double.parseDouble(text);
            if (Double.isInfinite(d)) {
                throw new Malformed("number out of range");
            }
            return d;
        }

        private int hex4()
        {
            if (at + 4 > s.length()) {
                throw new Malformed("short escape");
            }
            int v = 0;
            for (int i = 0; i < 4; i++) {
                final char c = s.charAt(at++);
                final int d = c < 128 ? Character.digit(c, 16) : -1;
                if (d < 0) {
                    throw new Malformed("bad escape");
                }
                v = v * 16 + d;
            }
            return v;
        }

        private String string()
        {
            expect('"');
            final StringBuilder b = new StringBuilder();
            while (true) {
                final char c = peek();
                at++;
                if (c == '"') {
                    return b.toString();
                }
                if (c < 0x20) {
                    throw new Malformed("control character in a string");
                }
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                final char e = peek();
                at++;
                switch (e) {
                    case '"', '\\', '/' -> b.append(e);
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        final int u = hex4();
                        if (u >= 0xDC00 && u <= 0xDFFF) {
                            throw new Malformed("unpaired surrogate");
                        }
                        if (u >= 0xD800 && u <= 0xDBFF) {
                            expect('\\');
                            expect('u');
                            final int low = hex4();
                            if (low < 0xDC00 || low > 0xDFFF) {
                                throw new Malformed("unpaired surrogate");
                            }
                            b.append((char) u).append((char) low);
                        } else {
                            b.append((char) u);
                        }
                    }
                    default -> throw new Malformed("unknown escape");
                }
            }
        }
    }

    // -- writing ---------------------------------------------------------

    static String dump(Object v)
    {
        final StringBuilder b = new StringBuilder();
        write(b, v, -1, 0);
        return b.toString();
    }

    static String dump(Object v, int indent)
    {
        final StringBuilder b = new StringBuilder();
        write(b, v, indent, 0);
        return b.toString();
    }

    private static void newline(StringBuilder b, int spaces)
    {
        b.append('\n');
        b.append(" ".repeat(spaces));
    }

    private static void write(StringBuilder b, Object v, int indent, int level)
    {
        if (v == null) {
            b.append("null");
        } else if (v instanceof String) {
            quote(b, (String) v);
        } else if (v instanceof Double) {
            b.append(number((Double) v));
        } else if (v instanceof Obj) {
            final Obj o = (Obj) v;
            b.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : o.entrySet()) {
                if (!first) {
                    b.append(',');
                }
                first = false;
                if (indent >= 0) {
                    newline(b, (level + 1) * indent);
                }
                quote(b, e.getKey());
                b.append(indent >= 0 ? ": " : ":");
                write(b, e.getValue(), indent, level + 1);
            }
            if (indent >= 0 && !first) {
                newline(b, level * indent);
            }
            b.append('}');
        } else if (v instanceof Arr) {
            final Arr a = (Arr) v;
            b.append('[');
            for (int i = 0; i < a.size(); i++) {
                if (i > 0) {
                    b.append(',');
                }
                if (indent >= 0) {
                    newline(b, (level + 1) * indent);
                }
                write(b, a.get(i), indent, level + 1);
            }
            if (indent >= 0 && !a.isEmpty()) {
                newline(b, level * indent);
            }
            b.append(']');
        } else {
            b.append(v);
        }
    }

    private static void quote(StringBuilder b, String s)
    {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        b.append('"');
    }

    // -- numbers ----------------------------------------------------------

    /**
     * The shortest digits that read back as v (finite, not zero): the digits without trailing zeros and the power of
     * ten of the first one.
     */
    static Object[] shortest(double v)
    {
        final BigDecimal exact = new BigDecimal(Math.abs(v));
        for (int precision = 1; precision <= 17; precision++) {
            final BigDecimal r = exact.round(new MathContext(precision, RoundingMode.HALF_EVEN));
            if (precision == 17 || r.doubleValue() == Math.abs(v)) {
                final String digits = r.unscaledValue().toString();
                int end = digits.length();
                while (end > 1 && digits.charAt(end - 1) == '0') {
                    end--;
                }
                return new Object[] {digits.substring(0, end), digits.length() - 1 - r.scale()};
            }
        }
        throw new IllegalStateException("unreachable");
    }

    private static String exponent(int e)
    {
        return (e < 0 ? "-" : "+") + (Math.abs(e) < 10 ? "0" : "") + Math.abs(e);
    }

    /** A real number in a JSON document: always with a point or an exponent, so it reads back as a real. */
    static String number(double v)
    {
        if (!Double.isFinite(v)) {
            return "null";
        }
        final String sign = Double.doubleToRawLongBits(v) < 0 ? "-" : "";
        if (v == 0) {
            return sign + "0.0";
        }
        final Object[] s = shortest(v);
        final String d = (String) s[0];
        final int k = d.length();
        final int n = (Integer) s[1] + 1;   // the position of the decimal point
        if (k <= n && n <= 15) {
            return sign + d + "0".repeat(n - k) + ".0";
        }
        if (0 < n && n <= 15) {
            return sign + d.substring(0, n) + "." + d.substring(n);
        }
        if (-4 < n && n <= 0) {
            return sign + "0." + "0".repeat(-n) + d;
        }
        return sign + (k == 1 ? d : d.charAt(0) + "." + d.substring(1)) + "e" + exponent(n - 1);
    }

    /** The shorter of the plain and the exponent spelling of a finite number, as a vector's text carries it. */
    static String compact(double v)
    {
        final String sign = Double.doubleToRawLongBits(v) < 0 ? "-" : "";
        if (v == 0) {
            return sign + "0";
        }
        final Object[] s = shortest(v);
        final String d = (String) s[0];
        final int e = (Integer) s[1];
        final String scientific = (d.length() == 1 ? d : d.charAt(0) + "." + d.substring(1)) + "e" + exponent(e);
        final String plain;
        if (e >= d.length() - 1) {
            plain = new BigDecimal(Math.abs(v)).toBigInteger().toString();   // every digit of a whole number
        } else if (e >= 0) {
            plain = d.substring(0, e + 1) + "." + d.substring(e + 1);
        } else {
            plain = "0." + "0".repeat(-e - 1) + d;
        }
        return sign + (plain.length() <= scientific.length() ? plain : scientific);
    }

    /** {@code printf("%.<precision>g", v)}. */
    static String general(double v, int precision)
    {
        final String sign = Double.doubleToRawLongBits(v) < 0 ? "-" : "";
        if (!Double.isFinite(v)) {
            return sign + (Double.isNaN(v) ? "nan" : "inf");
        }
        if (v == 0) {
            return sign + "0";
        }
        final BigDecimal r = new BigDecimal(Math.abs(v)).round(new MathContext(precision, RoundingMode.HALF_EVEN));
        String d = r.unscaledValue().toString();
        final int e = d.length() - 1 - r.scale();
        int end = d.length();
        while (end > 1 && d.charAt(end - 1) == '0') {
            end--;
        }
        d = d.substring(0, end);
        if (e < -4 || e >= precision) {
            return sign + (d.length() == 1 ? d : d.charAt(0) + "." + d.substring(1)) + "e" + exponent(e);
        }
        if (e < 0) {
            return sign + "0." + "0".repeat(-e - 1) + d;
        }
        if (e >= d.length() - 1) {
            return sign + d + "0".repeat(e - d.length() + 1);
        }
        return sign + d.substring(0, e + 1) + "." + d.substring(e + 1);
    }

    // -- reading values -----------------------------------------------------

    static boolean isNumber(Object v)
    {
        return v instanceof Long || v instanceof Double || v instanceof BigInteger;
    }

    static boolean isInteger(Object v)
    {
        return v instanceof Long || v instanceof BigInteger;
    }
}
