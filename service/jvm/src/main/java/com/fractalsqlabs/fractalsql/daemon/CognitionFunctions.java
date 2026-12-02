/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import static com.fractalsqlabs.fractalsql.daemon.Udf.INT;
import static com.fractalsqlabs.fractalsql.daemon.Udf.STRING;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** {@code fractal_reason} and {@code fractal_embed}. */
final class CognitionFunctions {

    static final int MAX_INPUT_BYTES = 4 * 1024 * 1024;
    static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_EMBEDDING = 16384;
    private static final int PARTIAL_DETAIL_MAX = 512;
    private static final byte[] NO_CONTEXT = {'{', '}'};

    private CognitionFunctions() {}

    static void register(Functions f)
    {
        f.add("fractal_reason", CognitionFunctions::reason);
        f.add("fractal_embed", CognitionFunctions::embed);
    }

    private static void escape(ByteArrayOutputStream out, byte[] s, int n)
    {
        for (int i = 0; i < n; i++) {
            final int c = s[i] & 0xff;
            if (c == '"' || c == '\\') {
                out.write('\\');
                out.write(c);
            } else if (c < 0x20) {
                out.writeBytes(String.format("\\u%04x", c).getBytes(StandardCharsets.US_ASCII));
            } else {
                out.write(c);
            }
        }
    }

    /**
     * What a session that asked to keep partial results gets when the model call
     * fails: a document naming the failure, which the caller's procedure shows
     * beside the data it did compute. Other sessions get a failed call.
     */
    private static Udf.Value partialOrFail(long session, String message) throws Udf.Failed
    {
        Log.warn(message);
        if (!Sessions.partialFail(session)) {
            throw new Udf.Failed();
        }
        byte[] detail = message.getBytes(StandardCharsets.UTF_8);
        // A message is held to one short buffer, cut wherever it ends.
        if (detail.length > Udf.MESSAGE_SIZE - 1) {
            detail = Arrays.copyOf(detail, Udf.MESSAGE_SIZE - 1);
        }
        final boolean cut = detail.length > PARTIAL_DETAIL_MAX;
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("{\"reasoning_step_failed\":\"".getBytes(StandardCharsets.US_ASCII));
        escape(out, detail, cut ? PARTIAL_DETAIL_MAX : detail.length);
        if (cut) {
            out.writeBytes("...[truncated]".getBytes(StandardCharsets.US_ASCII));
        }
        out.write('"');
        out.write('}');
        return Udf.Value.of(out.toByteArray());
    }

    private static void answers(Udf.Statement st)
    {
        st.maybeNull = true;
        st.maxLength = MAX_RESPONSE_BYTES;
    }

    /** fractal_reason(session_id, query [, context]) */
    private static Udf.Body reason(Udf.Statement st) throws Udf.Refused
    {
        if (st.count != 2 && st.count != 3) {
            throw new Udf.Refused("fractal_reason(session_id, query [, context]): expected 2 or 3 arguments, got "
                    + st.count);
        }
        st.kinds(INT, STRING, STRING);
        answers(st);
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            byte[] context = NO_CONTEXT;
            if (row.bytes(1).length > MAX_INPUT_BYTES) {
                throw new Udf.Failed();
            }
            if (!row.isNull(2)) {
                if (row.bytes(2).length > MAX_INPUT_BYTES) {
                    throw new Udf.Failed();
                }
                context = row.bytes(2);
            }
            final long session = row.integer(0);
            final byte[] answer;
            try {
                answer = ModelTier.REASON.ask(session, null, row.bytes(1), context);
            } catch (ModelTier.Failure e) {
                // A missing setting is the operator's to fix and is never turned into a partial result.
                if (!e.endpoint) {
                    throw new Udf.Failed(e.getMessage());
                }
                return partialOrFail(session, e.getMessage());
            }
            if (answer.length > MAX_RESPONSE_BYTES) {
                return partialOrFail(session, "fractal_reason: response of " + answer.length
                        + " bytes exceeds the " + MAX_RESPONSE_BYTES + "-byte cap");
            }
            return Udf.Value.of(answer);
        };
    }

    /** fractal_embed(session_id, input), answering with a vector. */
    private static Udf.Body embed(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_embed(session_id, input)");
        st.kinds(INT, STRING);
        answers(st);
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            if (row.bytes(1).length > MAX_INPUT_BYTES) {
                throw new Udf.Failed();
            }
            final byte[] answer;
            try {
                answer = ModelTier.EMBED.ask(row.integer(0), null, row.bytes(1), NO_CONTEXT);
            } catch (ModelTier.Failure e) {
                throw new Udf.Failed(e.getMessage());
            }
            if (answer.length > MAX_RESPONSE_BYTES) {
                throw new Udf.Failed("fractal_embed: response of " + answer.length + " bytes exceeds the "
                        + MAX_RESPONSE_BYTES + "-byte cap");
            }
            final double[] values = Parse.vector(answer);
            if (values.length > MAX_EMBEDDING) {
                throw new Udf.Failed();
            }
            final StringBuilder out = new StringBuilder(values.length * 12 + 2).append('[');
            for (int i = 0; i < values.length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(CFormat.general((float) values[i], 9));
            }
            return Udf.Value.of(out.append(']').toString());
        };
    }
}
