/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.HostText;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The flat object the index requests are written as: string, number and literal
 * values only. The text ends at its first zero byte.
 */
final class FlatJson {

    private final byte[] s;
    private final int end;

    FlatJson(byte[] request)
    {
        s = request;
        int n = 0;
        while (n < request.length && request[n] != 0) {
            n++;
        }
        end = n;
    }

    private static boolean space(byte c)
    {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    /** The closing quote of a string whose first byte is at {@code p}, or the end of the text. */
    private int close(int p)
    {
        while (p < end) {
            if (s[p] == '\\' && p + 1 < end) {
                p += 2;
                continue;
            }
            if (s[p] == '"') {
                break;
            }
            p++;
        }
        return p;
    }

    /**
     * The text of a key's value as it is written, without the quotes of a string;
     * null when the key is not there.
     */
    byte[] raw(String key)
    {
        final byte[] k = key.getBytes(StandardCharsets.US_ASCII);
        int p = 0;
        while (p < end) {
            if (s[p] != '"') {
                p++;
                continue;
            }
            int before = p;
            while (before > 0 && space(s[before - 1])) {
                before--;
            }
            final boolean keyPosition = before > 0 && (s[before - 1] == '{' || s[before - 1] == ',');
            final int after = p + 1 + k.length;
            if (keyPosition && after < end && s[after] == '"'
                    && Arrays.equals(s, p + 1, after, k, 0, k.length)) {
                int v = after + 1;
                while (v < end && space(s[v])) {
                    v++;
                }
                if (v >= end || s[v] != ':') {
                    return null;
                }
                v++;
                while (v < end && space(s[v])) {
                    v++;
                }
                if (v < end && s[v] == '"') {
                    return Arrays.copyOfRange(s, v + 1, close(v + 1));
                }
                int from = v;
                while (v < end && s[v] != ',' && s[v] != '}' && s[v] != ']') {
                    v++;
                }
                while (from < v && (s[from] == ' ' || s[from] == '\t')) {
                    from++;
                }
                int to = v;
                while (to > from && space(s[to - 1])) {
                    to--;
                }
                return Arrays.copyOfRange(s, from, to);
            }
            final int quote = close(p + 1);
            if (quote >= end) {
                return null;
            }
            p = quote + 1;
        }
        return null;
    }

    /** A string value with its escapes resolved, cut to {@code capacity - 1} bytes; null when absent. */
    String string(String key, int capacity)
    {
        final byte[] v = raw(key);
        if (v == null) {
            return null;
        }
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < v.length && out.size() + 1 < capacity; i++) {
            int c = v[i];
            if (c == '\\' && i + 1 < v.length) {
                final byte e = v[++i];
                switch (e) {
                    case 'n' -> c = '\n';
                    case 't' -> c = '\t';
                    case 'r' -> c = '\r';
                    case 'b' -> c = '\b';
                    case 'f' -> c = '\f';
                    case 'u' -> {
                        int code = 0;
                        boolean ok = true;
                        for (int n = 0; n < 4 && i + 1 < v.length; n++) {
                            final int d = Character.digit((char) (v[++i] & 0xff), 16);
                            if (d < 0 || (v[i] & 0x80) != 0) {
                                ok = false;
                                break;
                            }
                            code = code * 16 + d;
                        }
                        if (!ok || code >= 0x800) {
                            c = '?';
                        } else if (code < 0x80) {
                            c = code;
                        } else if (out.size() + 2 < capacity) {
                            out.write(0xC0 | code >> 6);
                            out.write(0x80 | code & 0x3F);
                            continue;
                        } else {
                            c = 0xC0 | code >> 6;
                        }
                    }
                    default -> c = e;
                }
            }
            out.write(c);
        }
        final byte[] b = out.toByteArray();
        int n = 0;
        while (n < b.length && b[n] != 0) {
            n++;
        }
        return new String(b, 0, n, StandardCharsets.UTF_8);
    }

    double number(String key, double fallback)
    {
        final byte[] v = raw(key);
        if (v == null || v.length == 0 || v.length >= 64) {
            return fallback;
        }
        final HostText.Number n = HostText.strtod(v, 0, v.length);
        return n.end() == 0 ? fallback : n.value();
    }

    long whole(String key, long fallback)
    {
        final byte[] v = raw(key);
        if (v == null || v.length == 0 || v.length >= 64) {
            return fallback;
        }
        final Parse.Integer64 n = Parse.strtoll(v, 0, v.length);
        return n.end() == 0 ? fallback : n.value();
    }
}
