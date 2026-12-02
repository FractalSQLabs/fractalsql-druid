/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.HostText;

import java.nio.charset.StandardCharsets;
import java.util.OptionalLong;

/**
 * Reads the keys of a function's {@code params} object. Only a key of the object
 * itself counts: text inside a string, and keys of nested objects, are passed
 * over. A value that cannot be used leaves the default in place.
 */
final class ParamsJson {

    private final byte[] s;

    private ParamsJson(byte[] s)
    {
        this.s = s;
    }

    /** The document; a missing one is empty. */
    static ParamsJson of(byte[] document)
    {
        return new ParamsJson(document == null ? new byte[] {'{', '}'} : document);
    }

    private static boolean space(byte c)
    {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    private static boolean digit(byte c)
    {
        return c >= '0' && c <= '9';
    }

    /** Where the value of {@code key} starts, or -1. */
    private int find(String key)
    {
        final byte[] k = key.getBytes(StandardCharsets.UTF_8);
        final int n = s.length;
        int depth = 0;
        int i = 0;
        while (i < n) {
            if (s[i] == '"') {
                final int start = i + 1;
                int j = start;
                while (j < n) {
                    if (s[j] == '\\') {
                        j += 2;
                        continue;
                    }
                    if (s[j] == '"') {
                        break;
                    }
                    j++;
                }
                if (j >= n) {
                    return -1;
                }
                int after = j + 1;
                while (after < n && space(s[after])) {
                    after++;
                }
                if (after < n && s[after] == ':' && depth <= 1) {
                    if (java.util.Arrays.equals(s, start, j, k, 0, k.length)) {
                        after++;
                        while (after < n && space(s[after])) {
                            after++;
                        }
                        return after;
                    }
                    i = after + 1;
                    continue;
                }
                i = j + 1;
                continue;
            }
            if (s[i] == '{' || s[i] == '[') {
                depth++;
            } else if (s[i] == '}' || s[i] == ']') {
                depth--;
            }
            i++;
        }
        return -1;
    }

    /** The end of a number that starts at {@code pos}, or {@code pos} when there is none. */
    private int numberEnd(int pos)
    {
        final int n = s.length;
        int j = pos;
        if (j < n && (s[j] == '-' || s[j] == '+')) {
            j++;
        }
        final int first = j;
        while (j < n && digit(s[j])) {
            j++;
        }
        if (j == first) {
            return pos;
        }
        final int whole = j;
        if (j < n && s[j] == '.') {
            j++;
            final int fraction = j;
            while (j < n && digit(s[j])) {
                j++;
            }
            if (j == fraction) {
                return whole;
            }
        }
        if (j < n && (s[j] == 'e' || s[j] == 'E')) {
            int e = j + 1;
            if (e < n && (s[e] == '-' || s[e] == '+')) {
                e++;
            }
            final int exponent = e;
            while (e < n && digit(s[e])) {
                e++;
            }
            if (e > exponent) {
                j = e;
            }
        }
        return j;
    }

    private boolean delimited(int pos)
    {
        if (pos >= s.length) {
            return true;
        }
        final byte c = s[pos];
        return space(c) || c == ',' || c == '}' || c == ']';
    }

    boolean has(String key)
    {
        return find(key) >= 0;
    }

    int intValue(String key, int fallback)
    {
        final int pos = find(key);
        if (pos < 0) {
            return fallback;
        }
        final int end = numberEnd(pos);
        if (end == pos || !delimited(end) || end - pos >= 32) {
            return fallback;
        }
        final Parse.Integer64 v = Parse.strtoll(s, pos, end);
        if (v.outOfRange() || v.value() > Integer.MAX_VALUE || v.value() < Integer.MIN_VALUE) {
            return fallback;
        }
        return (int) v.value();
    }

    /** An unsigned 64 bit value, when the key holds one. */
    OptionalLong unsigned(String key)
    {
        final int pos = find(key);
        if (pos < 0) {
            return OptionalLong.empty();
        }
        int j = pos;
        while (j < s.length && digit(s[j])) {
            j++;
        }
        if (j == pos || !delimited(j) || j - pos >= 32) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseUnsignedLong(new String(s, pos, j - pos, StandardCharsets.US_ASCII)));
        } catch (NumberFormatException tooLarge) {
            return OptionalLong.empty();
        }
    }

    long unsigned(String key, long fallback)
    {
        return unsigned(key).orElse(fallback);
    }

    double doubleValue(String key, double fallback)
    {
        final int pos = find(key);
        if (pos < 0) {
            return fallback;
        }
        final int end = numberEnd(pos);
        if (end == pos || !delimited(end) || end - pos >= 64) {
            return fallback;
        }
        final HostText.Number v = HostText.strtod(s, pos, end);
        if (v.outOfRange() || !Double.isFinite(v.value())) {
            return fallback;
        }
        return v.value();
    }

    private boolean startsAt(int pos, String word)
    {
        if (pos + word.length() > s.length) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            if (s[pos + i] != word.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    boolean booleanValue(String key, boolean fallback)
    {
        final int pos = find(key);
        if (pos < 0) {
            return fallback;
        }
        if (startsAt(pos, "true")) {
            return true;
        }
        if (startsAt(pos, "false")) {
            return false;
        }
        return fallback;
    }

    /**
     * A quoted value of at most {@code capacity - 1} bytes, or null. Escapes are not
     * decoded: the values read this way are short fixed words.
     */
    String stringValue(String key, int capacity)
    {
        int pos = find(key);
        if (pos < 0 || pos >= s.length || s[pos] != '"') {
            return null;
        }
        pos++;
        int n = 0;
        while (pos + n < s.length && s[pos + n] != '"' && s[pos + n] != 0 && n < capacity - 1) {
            n++;
        }
        return new String(s, pos, n, StandardCharsets.UTF_8);
    }
}
