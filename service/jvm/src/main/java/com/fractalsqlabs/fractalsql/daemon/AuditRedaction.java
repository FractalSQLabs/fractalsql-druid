/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Set;

/**
 * What the audit chain keeps of free text. The chain records what agents were
 * asked and what they produced, which can quote customer data, so an operator
 * can keep a fingerprint instead ({@code FSQL_AUDIT_REDACT}):
 *
 * <ul>
 * <li>{@code none}, the default, or any other value: the text as it is
 * <li>{@code hash}: {@code sha256:<hex> len=<bytes>}
 * <li>{@code truncate}: the first 64 bytes
 * </ul>
 *
 * <p>Only the stored copy changes, never what a caller is given back. The values
 * under the keys that carry text or row data are replaced, at any depth;
 * everything else of the document stays as written.
 */
final class AuditRedaction {

    private static final Set<String> SENSITIVE = Set.of(
            "question", "questions", "generated_sql", "sql", "analysis",
            "reason", "rationale", "explanation", "answer", "result",
            "results", "result_json", "rows", "row", "value", "text",
            "note", "notes", "summary", "content", "prompt", "context",
            "objective", "payload", "data");
    private static final int KEPT = 64;
    private static final int MAX_NESTING = 512;

    private enum Mode { NONE, HASH, TRUNCATE }

    private final Mode mode;
    private final byte[] s;
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private int depth;

    private AuditRedaction(Mode mode, byte[] document)
    {
        this.mode = mode;
        this.s = document;
    }

    private static Mode configured()
    {
        final String v = System.getenv("FSQL_AUDIT_REDACT");
        if (v == null) {
            return Mode.NONE;
        }
        // A mistyped value keeps the text rather than silently dropping it.
        return v.equalsIgnoreCase("hash") ? Mode.HASH : v.equalsIgnoreCase("truncate") ? Mode.TRUNCATE : Mode.NONE;
    }

    /** The copy of an audit record to store. A record that cannot be walked is stored as it is. */
    static byte[] apply(byte[] record)
    {
        final Mode mode = configured();
        if (mode == Mode.NONE) {
            return record;
        }
        final AuditRedaction r = new AuditRedaction(mode, record);
        return r.document() ? r.out.toByteArray() : record;
    }

    /* The text is read as if it ended with a zero byte. */
    private int at(int i)
    {
        return i < s.length ? s[i] & 0xff : 0;
    }

    private int skip(int p)
    {
        while (at(p) == ' ' || at(p) == '\t' || at(p) == '\n' || at(p) == '\r') {
            p++;
        }
        return p;
    }

    /** The position after the closing quote of the string at {@code p}, or -1. */
    private int string(int p)
    {
        if (at(p) != '"') {
            return -1;
        }
        p++;
        while (at(p) != 0) {
            if (at(p) == '\\') {
                if (at(p + 1) == 0) {
                    return -1;
                }
                p += 2;
                continue;
            }
            if (at(p) == '"') {
                return p + 1;
            }
            p++;
        }
        return -1;
    }

    private boolean starts(int p, String word)
    {
        for (int i = 0; i < word.length(); i++) {
            if (at(p + i) != word.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** The position after the value that starts at {@code p}, or -1 when it is malformed. */
    private int end(int p)
    {
        if (at(p) == '"') {
            return string(p);
        }
        if (at(p) == '{' || at(p) == '[') {
            final int open = at(p);
            final int close = open == '{' ? '}' : ']';
            int level = 0;
            while (at(p) != 0) {
                if (at(p) == '"') {
                    p = string(p);
                    if (p < 0) {
                        return -1;
                    }
                    continue;
                }
                if (at(p) == open) {
                    level++;
                } else if (at(p) == close && --level == 0) {
                    return p + 1;
                }
                p++;
            }
            return -1;
        }
        if (starts(p, "true") || starts(p, "null")) {
            return p + 4;
        }
        if (starts(p, "false")) {
            return p + 5;
        }
        if (at(p) == '-' || at(p) >= '0' && at(p) <= '9') {
            while (at(p) != 0 && ("+-.eE".indexOf(at(p)) >= 0 || at(p) >= '0' && at(p) <= '9')) {
                p++;
            }
            return p;
        }
        return -1;
    }

    private boolean document()
    {
        final int p = skip(0);
        if (at(p) == '{' || at(p) == '[') {
            return container(p);
        }
        final int e = end(p);
        if (e < 0) {
            return false;
        }
        out.write(s, p, e - p);
        return true;
    }

    private boolean container(int p)
    {
        if (++depth > MAX_NESTING) {
            return false;
        }
        final int open = at(p);
        final int close = open == '{' ? '}' : ']';
        out.write(open);
        p = skip(p + 1);
        if (at(p) == close) {
            out.write(close);
            depth--;
            return true;
        }
        for (;;) {
            p = skip(p);
            boolean sensitive = false;
            if (open == '{') {
                final int after = string(p);
                if (after < 0) {
                    return false;
                }
                sensitive = SENSITIVE.contains(new String(s, p + 1, after - p - 2, StandardCharsets.ISO_8859_1));
                out.write(s, p, after - p);
                p = skip(after);
                if (at(p) != ':') {
                    return false;
                }
                out.write(':');
                p++;
            }
            final int from = skip(p);
            final int to = end(from);
            if (to < 0) {
                return false;
            }
            final int first = at(from);
            if (sensitive && first == '"') {
                redacted(unescape(from + 1, to - 1), from + 1, to - 1);
            } else if (sensitive && (first == '{' || first == '[')) {
                redacted(null, from, to);
            } else if (first == '{' || first == '[') {
                if (!container(from)) {
                    return false;
                }
            } else {
                out.write(s, from, to - from);
            }
            p = skip(to);
            if (at(p) == ',') {
                out.write(',');
                p++;
                continue;
            }
            if (at(p) == close) {
                out.write(close);
                depth--;
                return true;
            }
            return false;
        }
    }

    private static int hex(int c)
    {
        return c < 128 ? Character.digit((char) c, 16) : -1;
    }

    private int four(int p)
    {
        int v = 0;
        for (int k = 0; k < 4; k++) {
            final int d = hex(at(p + k));
            if (d < 0) {
                return -1;
            }
            v = v << 4 | d;
        }
        return v;
    }

    /** The bytes a string's content stands for, up to the first zero; null when it is malformed. */
    private byte[] unescape(int from, int to)
    {
        final ByteArrayOutputStream text = new ByteArrayOutputStream();
        for (int i = from; i < to;) {
            final int c = at(i);
            if (c != '\\') {
                text.write(c);
                i++;
                continue;
            }
            if (i + 1 >= to) {
                return null;
            }
            final int e = at(i + 1);
            i += 2;
            switch (e) {
                case '"', '\\', '/' -> text.write(e);
                case 'b' -> text.write('\b');
                case 'f' -> text.write('\f');
                case 'n' -> text.write('\n');
                case 'r' -> text.write('\r');
                case 't' -> text.write('\t');
                case 'u' -> {
                    if (i + 4 > to) {
                        return null;
                    }
                    int point = four(i);
                    if (point < 0) {
                        return null;
                    }
                    i += 4;
                    if (point >= 0xD800 && point <= 0xDBFF && i + 6 <= to && at(i) == '\\' && at(i + 1) == 'u') {
                        final int low = four(i + 2);
                        if (low >= 0xDC00 && low <= 0xDFFF) {
                            point = 0x10000 + (point - 0xD800 << 10) + (low - 0xDC00);
                            i += 6;
                        }
                    }
                    if (point < 0x80) {
                        text.write(point);
                    } else if (point < 0x800) {
                        text.write(0xC0 | point >> 6);
                        text.write(0x80 | point & 0x3F);
                    } else if (point < 0x10000) {
                        text.write(0xE0 | point >> 12);
                        text.write(0x80 | point >> 6 & 0x3F);
                        text.write(0x80 | point & 0x3F);
                    } else {
                        text.write(0xF0 | point >> 18);
                        text.write(0x80 | point >> 12 & 0x3F);
                        text.write(0x80 | point >> 6 & 0x3F);
                        text.write(0x80 | point & 0x3F);
                    }
                }
                default -> {
                    return null;
                }
            }
        }
        final byte[] b = text.toByteArray();
        int n = 0;
        while (n < b.length && b[n] != 0) {
            n++;
        }
        return Arrays.copyOf(b, n);
    }

    /** Writes, as a string, the redacted form of the decoded text, or of the value as written. */
    private void redacted(byte[] decoded, int from, int to)
    {
        final byte[] text = decoded != null ? decoded : Arrays.copyOfRange(s, from, to);
        byte[] kept;
        if (mode == Mode.TRUNCATE) {
            kept = Arrays.copyOf(text, Math.min(text.length, KEPT));
        } else {
            try {
                kept = ("sha256:" + CFormat.hex(MessageDigest.getInstance("SHA-256").digest(text)) + " len="
                        + text.length).getBytes(StandardCharsets.US_ASCII);
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        quoted(out, kept);
    }

    /** Appends bytes as a JSON string, stopping at the first zero. */
    private static void quoted(ByteArrayOutputStream out, byte[] text)
    {
        out.write('"');
        for (int i = 0; i < text.length && text[i] != 0; i++) {
            escape(out, text[i] & 0xff);
        }
        out.write('"');
    }

    /** One byte of a JSON string's content. */
    static void escape(ByteArrayOutputStream out, int c)
    {
        final int letter = switch (c) {
            case '"', '\\' -> c;
            case '\b' -> 'b';
            case '\f' -> 'f';
            case '\n' -> 'n';
            case '\r' -> 'r';
            case '\t' -> 't';
            default -> 0;
        };
        if (letter != 0) {
            out.write('\\');
            out.write(letter);
        } else if (c < 0x20) {
            out.writeBytes(String.format("\\u%04x", c).getBytes(StandardCharsets.US_ASCII));
        } else {
            out.write(c);
        }
    }
}
