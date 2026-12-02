/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

/** Vectors and byte strings: between the client's JSON, the database's text and the packed form. */
final class Vectors {

    private Vectors() {}

    private static final int MAX_DIM = 0xffff;
    private static final Pattern DECIMAL = Pattern.compile("([0-9]+(\\.[0-9]*)?|\\.[0-9]+)([eE][+-]?[0-9]+)?");
    private static final Pattern HEXADECIMAL =
            Pattern.compile("0[xX]([0-9a-fA-F]+(\\.[0-9a-fA-F]*)?|\\.[0-9a-fA-F]+)([pP][+-]?[0-9]+)?");

    private static boolean space(char c)
    {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    /** A finite number written the way C reads one, taking the whole string; null otherwise. */
    private static Double strictNumber(String s)
    {
        int i = 0;
        while (i < s.length() && space(s.charAt(i))) {
            i++;
        }
        boolean negative = false;
        if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
            negative = s.charAt(i++) == '-';
        }
        final String body = s.substring(i);
        final boolean hex = HEXADECIMAL.matcher(body).matches();
        if (!hex && !DECIMAL.matcher(body).matches()) {
            return null;
        }
        final double v = Double.parseDouble(hex && body.indexOf('p') < 0 && body.indexOf('P') < 0 ? body + "p0" : body);
        final String mantissa = hex ? body.substring(2).split("[pP]")[0] : body.split("[eE]")[0];
        final boolean zero = mantissa.chars().allMatch(c -> c == '0' || c == '.');
        if (!Double.isFinite(v) || (!zero && v < Double.MIN_NORMAL)) {
            return null;
        }
        return negative ? -v : v;
    }

    /** An array of numbers, or of strings holding numbers, as comma-separated text. */
    static String text(Object value, String name)
    {
        if (value == null) {
            throw Support.schema(name + " must not be null");
        }
        if (!(value instanceof Json.Arr)) {
            throw Support.schema(name + " must be a JSON array of numbers");
        }
        if (((Json.Arr) value).isEmpty()) {
            throw Support.schema(name + " must not be an empty array");
        }
        final StringBuilder out = new StringBuilder();
        final StringBuilder bad = new StringBuilder();
        int refused = 0;
        for (Object raw : (Json.Arr) value) {
            final Object element = raw instanceof String ? strictNumber((String) raw) : raw;
            if (!Json.isNumber(element) || !Double.isFinite(((Number) element).doubleValue())) {
                if (refused++ < 3) {
                    bad.append(bad.length() > 0 ? ", " : "").append(Json.dump(raw));
                }
                continue;
            }
            if (out.length() > 0) {
                out.append(',');
            }
            out.append(Json.compact(((Number) element).doubleValue()));
        }
        if (refused > 0) {
            throw Support.schema(name + " contains non-numeric element(s): " + bad);
        }
        return out.toString();
    }

    static String integers(Object value, String name)
    {
        if (!(value instanceof Json.Arr)) {
            throw Support.schema(name + " must be a JSON array of integers");
        }
        for (Object e : (Json.Arr) value) {
            if (!Json.isInteger(e)) {
                throw Support.schema(name + " elements must be integers (no lenient coercion here)");
            }
        }
        return Json.dump(value);
    }

    static String strings(Object value, String name)
    {
        if (!(value instanceof Json.Arr)) {
            throw Support.schema(name + " must be a JSON array of strings");
        }
        for (Object e : (Json.Arr) value) {
            if (!(e instanceof String)) {
                throw Support.schema(name + " elements must be strings");
            }
        }
        return Json.dump(value);
    }

    /** The numbers of a packed vector, rounded to 14 places. */
    static Json.Arr numbers(byte[] data)
    {
        if (data.length < 4) {
            throw new Support.ToolError(Support.ErrorClass.SERVER, "fractal_vector BLOB shorter than its own header");
        }
        final ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        final int dim = Short.toUnsignedInt(b.getShort(0));
        if (data.length < 4 + 4 * dim) {
            throw new Support.ToolError(Support.ErrorClass.SERVER,
                    "fractal_vector BLOB shorter than its declared dimension");
        }
        final Json.Arr out = new Json.Arr();
        for (int i = 0; i < dim; i++) {
            final double scaled = (double) b.getFloat(4 + 4 * i) * 1e14;
            double whole = Math.floor(Math.abs(scaled));
            if (Math.abs(scaled) - whole >= 0.5) {
                whole += 1;
            }
            out.add(Math.copySign(whole, scaled) / 1e14);
        }
        return out;
    }

    /** An even run of hexadecimal digits as bytes. Each pair is read as C reads it, so a leading space or sign passes. */
    static byte[] bytes(String hex, String name)
    {
        final byte[] raw = hex.getBytes(StandardCharsets.UTF_8);
        if (raw.length % 2 != 0) {
            throw Support.schema(name + " must be an even-length hex string");
        }
        final byte[] out = new byte[raw.length / 2];
        for (int i = 0; i + 1 < raw.length; i += 2) {
            final char high = (char) (raw[i] & 0xff);
            final int low = Character.digit((char) (raw[i + 1] & 0xff), 16);
            final int first = Character.digit(high, 16);
            if (low < 0 || (raw[i + 1] & 0x80) != 0 || (first < 0 && !space(high) && high != '+' && high != '-')) {
                throw Support.schema(name + " contains a non-hex character");
            }
            out[i / 2] = (byte) (first >= 0 ? first * 16 + low : high == '-' ? -low : low);
        }
        return out;
    }

    /** The numbers of a vector written as text ("[1, 2]" or "1,2"), or null when it is not one. */
    static float[] parseText(String s)
    {
        int i = 0;
        final int n = s.length();
        while (i < n && space(s.charAt(i))) {
            i++;
        }
        if (i >= n) {
            return null;
        }
        if (s.charAt(i) == '[') {
            i++;
        }
        final java.util.List<Float> out = new java.util.ArrayList<>();
        final Pattern number = Pattern.compile("[+-]?(?i:inf(inity)?|nan|0x[0-9a-f]*\\.?[0-9a-f]+(p[+-]?[0-9]+)?"
                + "|([0-9]+(\\.[0-9]*)?|\\.[0-9]+)(e[+-]?[0-9]+)?)");
        final java.util.regex.Matcher m = number.matcher(s);
        while (i < n) {
            while (i < n && (space(s.charAt(i)) || s.charAt(i) == ',')) {
                i++;
            }
            if (i >= n || s.charAt(i) == ']') {
                break;
            }
            m.region(i, n);
            if (!m.lookingAt()) {
                return null;
            }
            final String t = m.group().toLowerCase(Locale.ROOT);
            final boolean negative = t.startsWith("-");
            final String body = t.replaceFirst("^[+-]", "");
            double v;
            if (body.startsWith("inf")) {
                v = Double.POSITIVE_INFINITY;
            } else if (body.equals("nan")) {
                v = Double.NaN;
            } else {
                v = Double.parseDouble(body.startsWith("0x") && body.indexOf('p') < 0 ? body + "p0" : body);
            }
            out.add((float) (negative ? -v : v));
            i = m.end();
        }
        final float[] result = new float[out.size()];
        for (int k = 0; k < result.length; k++) {
            result[k] = out.get(k);
        }
        return result;
    }

    static byte[] pack(float[] v)
    {
        if (v.length > MAX_DIM) {
            throw Support.schema("a vector of " + v.length + " dimensions is over the " + MAX_DIM
                    + " the vector format holds");
        }
        final ByteBuffer b = ByteBuffer.allocate(4 + 4 * v.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) v.length).putShort((short) 0);
        for (float f : v) {
            b.putFloat(f);
        }
        return b.array();
    }

    /** A packed vector as text, or null when the bytes are not one. */
    static String unpack(byte[] data)
    {
        if (data.length < 4) {
            return null;
        }
        final ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        final int dim = Short.toUnsignedInt(b.getShort(0));
        if (data.length != 4 + 4 * dim) {
            return null;
        }
        final StringBuilder s = new StringBuilder("[");
        for (int i = 0; i < dim; i++) {
            if (i > 0) {
                s.append(',');
            }
            s.append(Json.general(b.getFloat(4 + 4 * i), 9));
        }
        return s.append(']').toString();
    }
}
