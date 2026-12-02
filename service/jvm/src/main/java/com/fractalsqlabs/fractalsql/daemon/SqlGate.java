/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

/**
 * Decides, from the text alone, whether generated Druid SQL may run: exactly one
 * statement of an allowed kind, calling nothing that changes state or reaches
 * outside the cluster.
 *
 * <p>Druid SQL is parsed by Apache Calcite: {@code --} and {@code //} start a
 * line comment with no space needed after them, {@code #} does not; a string is
 * single-quoted with a quote inside it doubled, and a double-quoted token is an
 * identifier. The scan errs toward refusing.
 */
final class SqlGate {

    private static final int MAX_NESTING = 32;
    private static final int NAME_MAX = 63;

    /** Calls a generated statement may not make, matched by the start of the name. */
    private static final String[] DENIED = {
        "fractal_audit_log", "fractal_ledger_", "fractal_lock_destructive",
        "fractal_store_", "fractal_diversify_", "fractal_feedback_report",
        "fractal_isolate_background", "fractal_sql_agent", "fractal_agent_",
        "fractal_vectorizer_", "fractal_daemon_config_set", "fractal_config_set", "fractal_config_reset",
        "fractal_index_create", "fractal_index_rebuild", "fractal_index_drop",
        // TABLE(EXTERN(...)) reads outside data and, as a target, writes outside the cluster.
        "extern",
    };

    private final byte[] s;
    /* The part of the text being looked at, and where in it. */
    private final int end;
    private int pos;

    private SqlGate(byte[] s, int from, int to)
    {
        this.s = s;
        this.pos = from;
        this.end = to;
    }

    private SqlGate(byte[] s)
    {
        this(s, 0, s.length);
    }

    private static boolean space(int c)
    {
        return c == ' ' || c >= '\t' && c <= '\r';
    }

    private static boolean letter(int c)
    {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private static boolean identifier(int c)
    {
        return letter(c) || c >= '0' && c <= '9' || c == '_' || c == '$';
    }

    private static char lower(int c)
    {
        return (char) (c >= 'A' && c <= 'Z' ? c + 32 : c);
    }

    private static boolean quote(int c)
    {
        return c == '\'' || c == '"' || c == '`';
    }

    private boolean at(int i, char c)
    {
        return i < end && s[i] == c;
    }

    private boolean lineCommentAt(int i)
    {
        return i + 1 < end && (s[i] == '-' && s[i + 1] == '-' || s[i] == '/' && s[i + 1] == '/');
    }

    private boolean blockCommentAt(int i)
    {
        return i + 1 < end && s[i] == '/' && s[i + 1] == '*';
    }

    /** The position after the block comment that starts at {@code i}. */
    private int afterBlockComment(int i)
    {
        i += 2;
        while (i + 1 < end && !(s[i] == '*' && s[i + 1] == '/')) {
            i++;
        }
        return i + 1 < end ? i + 2 : end;
    }

    /** The position after the comment at {@code i}, or {@code i} when none starts there. */
    private int afterComment(int i)
    {
        if (blockCommentAt(i)) {
            return afterBlockComment(i);
        }
        if (lineCommentAt(i)) {
            while (i < end && s[i] != '\n') {
                i++;
            }
        }
        return i;
    }

    private void skipBlank()
    {
        boolean moved = true;
        while (moved && pos < end) {
            moved = false;
            while (pos < end && space(s[pos])) {
                pos++;
                moved = true;
            }
            final int after = afterComment(pos);
            if (after != pos) {
                pos = after;
                moved = true;
            }
        }
    }

    private void skipQuoted()
    {
        final byte q = s[pos++];
        while (pos < end) {
            if (s[pos] == q) {
                if (at(pos + 1, (char) q)) {
                    pos += 2;
                    continue;
                }
                pos++;
                return;
            }
            pos++;
        }
    }

    /** Takes a keyword, matched in either case and ending at a word boundary. */
    private boolean take(String keyword)
    {
        final int n = keyword.length();
        if (pos + n > end) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            if (lower(s[pos + i]) != lower(keyword.charAt(i))) {
                return false;
            }
        }
        if (pos + n < end && identifier(s[pos + n])) {
            return false;
        }
        pos += n;
        return true;
    }

    private boolean skipParentheses()
    {
        int depth = 0;
        while (pos < end) {
            final byte c = s[pos];
            if (quote(c)) {
                skipQuoted();
                continue;
            }
            pos++;
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return true;
            }
        }
        return false;
    }

    /* A comment the server would execute, or that another dialect would. */
    static boolean hasExecutableComment(byte[] sql)
    {
        final SqlGate g = new SqlGate(sql);
        while (g.pos < g.end) {
            if (quote(g.s[g.pos])) {
                g.skipQuoted();
                continue;
            }
            if (g.blockCommentAt(g.pos)) {
                final int mark = g.pos + 2;
                if (g.at(mark, '!') || g.at(mark, '+')
                        || (g.at(mark, 'M') || g.at(mark, 'm')) && g.at(mark + 1, '!')) {
                    return true;
                }
                g.pos = g.afterBlockComment(g.pos);
                continue;
            }
            g.pos++;
        }
        return false;
    }

    /** Whether the statement writes an identifier with unicode escapes. */
    static boolean hasEscapedIdentifier(byte[] sql)
    {
        final SqlGate g = new SqlGate(sql);
        while (g.pos < g.end) {
            if ((g.s[g.pos] == 'u' || g.s[g.pos] == 'U') && g.at(g.pos + 1, '&') && g.at(g.pos + 2, '"')) {
                return true;
            }
            if (quote(g.s[g.pos])) {
                g.skipQuoted();
            } else if (g.lineCommentAt(g.pos) || g.blockCommentAt(g.pos)) {
                g.skipBlank();
            } else {
                g.pos++;
            }
        }
        return false;
    }

    /** The statements separated by semicolons that hold more than blanks and comments. */
    static int statements(byte[] sql)
    {
        final SqlGate g = new SqlGate(sql);
        int count = 0;
        boolean content = false;
        while (g.pos < g.end) {
            final byte c = g.s[g.pos];
            if (quote(c)) {
                g.skipQuoted();
                content = true;
            } else if (c == ';') {
                g.pos++;
                if (content) {
                    count++;
                }
                content = false;
            } else if (space(c)) {
                g.pos++;
            } else if (g.lineCommentAt(g.pos) || g.blockCommentAt(g.pos)) {
                g.skipBlank();
            } else {
                content = true;
                g.pos++;
            }
        }
        return content ? count + 1 : count;
    }

    /** The kind of statement, past any WITH clause; null when that clause is malformed. */
    static String kind(byte[] sql)
    {
        return new SqlGate(sql).leading(0);
    }

    private String leading(int depth)
    {
        skipBlank();
        if (pos >= end) {
            return "OTHER";
        }
        if (take("WITH")) {
            skipBlank();
            take("RECURSIVE");
            skipBlank();
            for (;;) {
                if (at(pos, '`')) {
                    skipQuoted();
                } else {
                    while (pos < end && identifier(s[pos])) {
                        pos++;
                    }
                }
                skipBlank();
                // An optional list of column names comes before AS.
                if (at(pos, '(')) {
                    if (!skipParentheses()) {
                        return null;
                    }
                    skipBlank();
                }
                if (!take("AS")) {
                    return null;
                }
                skipBlank();
                if (!at(pos, '(') || !skipParentheses()) {
                    return null;
                }
                skipBlank();
                if (!at(pos, ',')) {
                    break;
                }
                pos++;
                skipBlank();
            }
        }
        // Only a query can be parenthesised, so what is inside decides.
        if (at(pos, '(')) {
            final int inner = pos + 1;
            if (depth >= MAX_NESTING || !skipParentheses()) {
                return null;
            }
            final String kind = new SqlGate(s, inner, pos - 1).leading(depth + 1);
            return kind == null ? null : kind.equals("SELECT") ? "SELECT" : "OTHER";
        }
        for (String keyword : new String[] {"SELECT", "INSERT", "UPDATE", "DELETE", "REPLACE"}) {
            if (take(keyword)) {
                return keyword;
            }
        }
        return "OTHER";
    }

    private static void append(StringBuilder name, char c)
    {
        if (name.length() < NAME_MAX) {
            name.append(c);
        }
    }

    private boolean followedByCall(int i)
    {
        for (;;) {
            while (i < end && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) {
                i++;
            }
            final int after = afterComment(i);
            if (after == i) {
                return at(i, '(');
            }
            i = after;
        }
    }

    private static String denied(CharSequence name)
    {
        final String n = name.toString();
        for (String prefix : DENIED) {
            if (n.startsWith(prefix)) {
                return prefix;
            }
        }
        return null;
    }

    /** The denied function the statement calls, as the list spells it, or null. */
    static String deniedCall(byte[] sql)
    {
        final SqlGate g = new SqlGate(sql);
        int i = 0;
        while (i < g.end) {
            final byte c = g.s[i];
            if (quote(c)) {
                // A quoted identifier before a parenthesis is a call like any other.
                final StringBuilder name = new StringBuilder();
                i++;
                while (i < g.end) {
                    if (g.s[i] == c) {
                        if (g.at(i + 1, (char) c)) {
                            append(name, (char) c);
                            i += 2;
                            continue;
                        }
                        break;
                    }
                    if (c != '\'') {
                        append(name, lower(g.s[i] & 0xff));
                    }
                    i++;
                }
                i++;
                if (c != '\'' && g.followedByCall(i)) {
                    final String found = denied(name);
                    if (found != null) {
                        return found;
                    }
                }
                continue;
            }
            final int after = g.afterComment(i);
            if (after != i) {
                i = after;
                continue;
            }
            if (letter(c) || c == '_') {
                // The server drops comments, so a name split by one is still that name.
                final StringBuilder name = new StringBuilder();
                for (;;) {
                    while (i < g.end && identifier(g.s[i])) {
                        append(name, lower(g.s[i]));
                        i++;
                    }
                    final int next = g.afterComment(i);
                    if (next == i) {
                        break;
                    }
                    i = next;
                }
                if (g.followedByCall(i)) {
                    final String found = denied(name);
                    if (found != null) {
                        return found;
                    }
                }
                continue;
            }
            i++;
        }
        return null;
    }

    /** Whether the statement writes a file with INTO OUTFILE or INTO DUMPFILE, at any depth. */
    static boolean writesFile(byte[] sql)
    {
        final SqlGate g = new SqlGate(sql);
        while (g.pos < g.end) {
            if (quote(g.s[g.pos])) {
                g.skipQuoted();
                continue;
            }
            if (g.lineCommentAt(g.pos) || g.blockCommentAt(g.pos)) {
                g.skipBlank();
                continue;
            }
            if (g.take("INTO")) {
                final int after = g.pos;
                g.skipBlank();
                if (g.take("OUTFILE") || g.take("DUMPFILE")) {
                    return true;
                }
                g.pos = after;
                continue;
            }
            g.pos++;
        }
        return false;
    }

    /** Why the statement may not run, or null when it may. */
    static String refusal(byte[] sql, boolean selectOnly)
    {
        if (hasExecutableComment(sql)) {
            return "versioned (slash-star-bang) and optimizer-hint (slash-star-plus) comments are not allowed: "
                    + "the server executes their contents";
        }
        final int count = statements(sql);
        if (count == 0) {
            return "SQL is empty";
        }
        if (count != 1) {
            return "expected exactly one SQL statement, found " + count
                    + ". fractal_text_to_sql only returns a single statement";
        }
        final String kind = kind(sql);
        if (kind == null) {
            return "SQL does not parse: malformed WITH clause";
        }
        final boolean allowed = kind.equals("SELECT")
                || !selectOnly && (kind.equals("INSERT") || kind.equals("UPDATE"));
        if (!allowed) {
            return "statement type \"" + kind + "\" is not permitted. "
                    + "FRACTALSQL_TEXT_TO_SQL_ALLOWED_STATEMENTS is set to \""
                    + (selectOnly ? "select" : "select_insert_update") + "\"";
        }
        if (hasEscapedIdentifier(sql)) {
            return "unicode-escaped identifiers (U&\"...\") are not allowed: they hide the name of what is called";
        }
        final String called = deniedCall(sql);
        if (called != null) {
            return "statement calls " + called + "(...), a function that changes state or reaches outside the "
                    + "database, which generated SQL may not do";
        }
        if (writesFile(sql)) {
            return "statement embeds INTO OUTFILE/DUMPFILE, which writes to the filesystem and is never "
                    + "permitted regardless of FRACTALSQL_TEXT_TO_SQL_ALLOWED_STATEMENTS";
        }
        return null;
    }
}
