/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import static com.fractalsqlabs.fractalsql.daemon.CognitionFunctions.MAX_INPUT_BYTES;
import static com.fractalsqlabs.fractalsql.daemon.CognitionFunctions.MAX_RESPONSE_BYTES;
import static com.fractalsqlabs.fractalsql.daemon.Udf.INT;
import static com.fractalsqlabs.fractalsql.daemon.Udf.STRING;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The text-to-SQL steps the daemon performs: asking the model for a statement,
 * asking it to review one, and checking one against the allow-list. Running a
 * statement, and reading the catalog, stay with the caller and its privileges.
 */
final class TextSqlFunctions {

    private static final int MAX_SQL_BYTES = 256 * 1024;
    private static final int TAG_CAPACITY = 64;

    private TextSqlFunctions() {}

    static void register(Functions f)
    {
        f.add("fractal_t2s_config", TextSqlFunctions::config);
        f.add("fractal_t2s_generate", TextSqlFunctions::generate);
        f.add("fractal_t2s_review", TextSqlFunctions::review);
        f.add("fractal_t2s_check_allowlist", TextSqlFunctions::allowlist);
    }

    private static void answers(Udf.Statement st, long longest)
    {
        st.maybeNull = true;
        st.maxLength = longest;
    }

    /** fractal_t2s_config([session_id]) */
    private static Udf.Body config(Udf.Statement st) throws Udf.Refused
    {
        if (st.count != 0 && st.count != 1) {
            throw new Udf.Refused("fractal_t2s_config([session_id]): expected 0 or 1 arguments, got " + st.count);
        }
        st.kinds(INT);
        answers(st, 256);
        return row -> {
            final Settings s = Settings.current();
            long attempts = s.maxAttempts();
            boolean review = s.useReview();
            if (!row.isNull(0)) {
                final long session = row.integer(0);
                final String own = ConfigOverlay.lookup(session, ConfigKeys.T2S_MAX_ATTEMPTS);
                if (own != null) {
                    final byte[] b = own.getBytes(StandardCharsets.UTF_8);
                    final Parse.Integer64 n = Parse.strtoll(b, 0, b.length);
                    if (n.end() == b.length && n.value() >= 1) {
                        attempts = n.value();
                    }
                }
                final String ownReview = ConfigOverlay.lookup(session, ConfigKeys.T2S_USE_REVIEW);
                if (ownReview != null) {
                    review = switch (ownReview) {
                        case "1", "true", "on", "yes" -> true;
                        default -> false;
                    };
                }
            }
            return Udf.Value.of("{\"max_attempts\":" + attempts + ",\"allowed_statements\":\""
                    + s.allowedStatements() + "\",\"use_review\":" + review + "}");
        };
    }

    private static void sized(byte[] value, int limit) throws Udf.Failed
    {
        if (value != null && value.length > limit) {
            throw new Udf.Failed();
        }
    }

    /** fractal_t2s_generate(session_id, prompt, context_text, system_tag) */
    private static Udf.Body generate(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(4, "fractal_t2s_generate(session_id, prompt, context_text, system_tag)");
        st.kinds(INT, STRING, STRING, STRING);
        answers(st, MAX_RESPONSE_BYTES);
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            sized(row.bytes(1), MAX_INPUT_BYTES);
            sized(row.bytes(2), MAX_INPUT_BYTES);
            final byte[] context = row.isNull(2) ? new byte[] {'{', '}'} : row.bytes(2);
            sized(row.bytes(3), TAG_CAPACITY - 1);
            try {
                final byte[] sql = ModelTier.GENERATE.ask(row.integer(0), row.text(3), row.bytes(1), context);
                if (sql.length > MAX_RESPONSE_BYTES) {
                    throw new Udf.Failed("fractal_t2s_generate: response " + sql.length
                            + " bytes exceeds FRACTAL_MAX_AI_RESPONSE_BYTES");
                }
                return Udf.Value.of(sql);
            } catch (ModelTier.Failure e) {
                throw new Udf.Failed(e.getMessage());
            }
        };
    }

    private static byte[] reviewPrompt(byte[] question, byte[] sql)
    {
        final ByteArrayOutputStream out = new ByteArrayOutputStream(question.length + sql.length + 160);
        out.writeBytes("Original request: ".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(question);
        out.writeBytes("\n\nCandidate SQL:\n".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(sql);
        out.writeBytes(("\n\nDoes this candidate correctly and completely answer the request? "
                + "Answer PASS or FAIL on the first line, then explain briefly.")
                .getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    /**
     * Whether the answer's first word is "pass". An answer that merely begins with
     * those letters is a critique: taking a critique for a pass would let a bad
     * statement through, while the opposite mistake only costs a retry.
     */
    private static boolean passes(byte[] answer)
    {
        int i = 0;
        while (i < answer.length && (answer[i] == ' ' || answer[i] >= '\t' && answer[i] <= '\r')) {
            i++;
        }
        if (answer.length - i < 4
                || !new String(answer, i, 4, StandardCharsets.ISO_8859_1).equalsIgnoreCase("pass")) {
            return false;
        }
        if (answer.length - i == 4) {
            return true;
        }
        final int next = answer[i + 4];
        return !(next >= 'a' && next <= 'z' || next >= 'A' && next <= 'Z' || next >= '0' && next <= '9'
                || next == '_');
    }

    /** fractal_t2s_review(session_id, question, candidate_sql): NULL for a pass, else the critique. */
    private static Udf.Body review(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(3, "fractal_t2s_review(session_id, question, candidate_sql)");
        st.kinds(INT, STRING, STRING);
        answers(st, MAX_RESPONSE_BYTES);
        return row -> {
            if (row.isNull(0) || row.isNull(1) || row.isNull(2)) {
                return Udf.Value.NULL;
            }
            sized(row.bytes(1), MAX_INPUT_BYTES);
            sized(row.bytes(2), MAX_SQL_BYTES);
            try {
                final byte[] answer = ModelTier.REVIEW.ask(row.integer(0), null,
                        reviewPrompt(row.bytes(1), row.bytes(2)), new byte[] {'{', '}'});
                if (answer.length > MAX_RESPONSE_BYTES) {
                    throw new Udf.Failed("fractal_t2s_review: response " + answer.length
                            + " bytes exceeds FRACTAL_MAX_AI_RESPONSE_BYTES");
                }
                return passes(answer) ? Udf.Value.NULL : Udf.Value.of(answer);
            } catch (ModelTier.Failure e) {
                throw new Udf.Failed(e.getMessage());
            }
        };
    }

    /** fractal_t2s_check_allowlist(sql): NULL when the statement may run, else why not. */
    private static Udf.Body allowlist(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_t2s_check_allowlist(sql)");
        st.kinds(STRING);
        answers(st, 1024);
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            sized(row.bytes(0), MAX_SQL_BYTES);
            final String refused = SqlGate.refusal(row.bytes(0),
                    !Settings.current().allowedStatements().equals("select_insert_update"));
            return refused == null ? Udf.Value.NULL : Udf.Value.of(refused);
        };
    }
}
