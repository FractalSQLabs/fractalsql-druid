/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import static com.fractalsqlabs.fractalsql.daemon.Udf.INT;
import static com.fractalsqlabs.fractalsql.daemon.Udf.REAL;
import static com.fractalsqlabs.fractalsql.daemon.Udf.STRING;

import com.fractalsqlabs.fractalsql.core.CoreContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.ToIntBiFunction;

/**
 * The functions of the enterprise tier. Without the enterprise library the
 * ledger calls fail, and the audit and multimodal portfolio calls answer NULL so
 * that a caller can use them where they exist and carry on where they do not.
 */
final class EnterpriseFunctions {

    private static final int MAX_CORPUS_BYTES = 256 * 1024 * 1024;
    private static final int MAX_AUDIT_BYTES = 64 * 1024 * 1024;
    private static final int MAX_LABEL_BYTES = 256;
    private static final int MAX_ATTRIBUTION = 1023;
    private static final int MAX_ANSWER_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ASSETS = 8192;

    private EnterpriseFunctions() {}

    static void register(Functions f)
    {
        f.add("fractal_ledger_flush", st -> mutate(st, "fractal_ledger_flush", Enterprise.Api::flush, false));
        f.add("fractal_ledger_compact", st -> mutate(st, "fractal_ledger_compact", Enterprise.Api::compact, false));
        f.add("fractal_ledger_reset_soft",
                st -> mutate(st, "fractal_ledger_reset_soft", Enterprise.Api::resetSoft, true));
        f.add("fractal_ledger_reset_hard",
                st -> mutate(st, "fractal_ledger_reset_hard", Enterprise.Api::resetHard, true));
        f.add("fractal_ledger_load", EnterpriseFunctions::load);
        f.add("fractal_lock_destructive", EnterpriseFunctions::lock);
        f.add("fractal_ledger_truth_count",
                st -> count(st, "fractal_ledger_truth_count", Enterprise.Api::truthCount));
        f.add("fractal_ledger_shadow_count",
                st -> count(st, "fractal_ledger_shadow_count", Enterprise.Api::shadowCount));
        f.add("fractal_ledger_verify", EnterpriseFunctions::verify);
        f.add("fractal_audit_log", EnterpriseFunctions::auditLog);
        f.add("fractal_audit_unpack", EnterpriseFunctions::auditUnpack);
        f.add("fractal_optimize_portfolio_multimodal", EnterpriseFunctions::multimodal);
        f.add("fractal_optimize_portfolio_multimodal_ex", EnterpriseFunctions::multimodalEx);
        f.add("fractal_optimize_portfolio_multimodal_pareto", EnterpriseFunctions::pareto);
    }

    /** A function of one session id. */
    private static void sessionStatement(Udf.Statement st, String function) throws Udf.Refused
    {
        st.arguments(1, function + "(session_id)");
        st.kinds(INT);
        st.maybeNull = true;
    }

    private static Enterprise.Api loaded() throws Udf.Failed
    {
        final Enterprise.Api api = Enterprise.api();
        if (api == null) {
            throw new Udf.Failed();
        }
        return api;
    }

    /* A latched session is refused before the library is looked for, so every edition refuses it the same way. */
    private static void unlocked(long session) throws Udf.Failed
    {
        if (Sessions.destructiveLocked(session)) {
            throw new Udf.Failed();
        }
    }

    private static Udf.Body mutate(Udf.Statement st, String function,
            BiConsumer<Enterprise.Api, CoreContext> operation, boolean startsOver) throws Udf.Refused
    {
        sessionStatement(st, function);
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final long session = row.integer(0);
            unlocked(session);
            final Enterprise.Api api = loaded();
            SessionFunctions.onSession(session, context -> {
                operation.accept(api, context);
                return null;
            });
            if (startsOver) {
                LedgerFile.INSTANCE.clearHead();
            }
            return Udf.Value.integer(0);
        };
    }

    /** Loading replaces the session's ledger, so it honours the destructive latch as well. */
    private static Udf.Body load(Udf.Statement st) throws Udf.Refused
    {
        sessionStatement(st, "fractal_ledger_load");
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final long session = row.integer(0);
            unlocked(session);
            final Enterprise.Api api = loaded();
            if (!LedgerFile.INSTANCE.latestIsSound(1)) {
                throw new Udf.Failed("fractalsql: the latest ledger record failed its check");
            }
            return SessionFunctions.onSession(session, context -> {
                api.load(context);
                return Udf.Value.integer(0);
            });
        };
    }

    private static Udf.Body lock(Udf.Statement st) throws Udf.Refused
    {
        sessionStatement(st, "fractal_lock_destructive");
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            Sessions.lockDestructive(row.integer(0));
            return Udf.Value.integer(1);
        };
    }

    private static Udf.Body count(Udf.Statement st, String function,
            ToIntBiFunction<Enterprise.Api, CoreContext> operation) throws Udf.Refused
    {
        sessionStatement(st, function);
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final Enterprise.Api api = loaded();
            return SessionFunctions.onSession(row.integer(0),
                    context -> Udf.Value.integer(operation.applyAsInt(api, context)));
        };
    }

    /**
     * fractal_ledger_verify(session_id [, kind]). It reads the file alone and needs
     * no library; the ledger is the daemon's, so the session id is not used.
     */
    private static Udf.Body verify(Udf.Statement st) throws Udf.Refused
    {
        if (st.count < 1 || st.count > 2) {
            throw new Udf.Refused("fractal_ledger_verify(session_id [, kind]): expected 1 or 2 arguments, got "
                    + st.count);
        }
        st.kinds(INT, INT);
        st.maybeNull = false;
        st.maxLength = 512;
        return row -> {
            final int kind = row.count() == 2 && !row.isNull(1) ? (int) row.integer(1) : 1;
            return Udf.Value.of(LedgerFile.INSTANCE.verify(kind));
        };
    }

    /** Whether the bytes are one well bracketed JSON value; keys and colons are not placed strictly. */
    private static boolean wellFormed(byte[] s)
    {
        final int empty = 0;
        final int value = 1;
        final int separator = 2;
        final byte[] open = new byte[64];
        final int[] state = new int[65];
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        boolean seen = false;
        for (int i = 0; i < s.length; i++) {
            final int c = s[i] & 0xff;
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                } else if (c < 0x20) {
                    return false;
                }
                continue;
            }
            if (c == '"') {
                if (state[depth] == value) {
                    return false;
                }
                inString = true;
                state[depth] = value;
                seen = true;
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                continue;
            }
            if (c == '[' || c == '{') {
                if (state[depth] == value || depth >= open.length) {
                    return false;
                }
                open[depth++] = (byte) c;
                state[depth] = empty;
                seen = true;
                continue;
            }
            if (c == ']' || c == '}') {
                if (depth == 0 || state[depth] == separator || open[depth - 1] != (c == ']' ? '[' : '{')) {
                    return false;
                }
                state[--depth] = value;
                continue;
            }
            if (c == ',' || c == ':') {
                if (depth == 0 || state[depth] != value) {
                    return false;
                }
                state[depth] = separator;
                continue;
            }
            if (state[depth] == value) {
                return false;
            }
            if (c == 't' || c == 'f' || c == 'n') {
                final String literal = c == 't' ? "true" : c == 'f' ? "false" : "null";
                if (s.length - i < literal.length()
                        || !new String(s, i, literal.length(), StandardCharsets.ISO_8859_1).equals(literal)) {
                    return false;
                }
                i += literal.length() - 1;
            } else {
                int j = i;
                if (s[j] == '-') {
                    j++;
                }
                int digits = digits(s, j);
                if (digits == j) {
                    return false;
                }
                j = digits;
                if (j < s.length && s[j] == '.') {
                    digits = digits(s, ++j);
                    if (digits == j) {
                        return false;
                    }
                    j = digits;
                }
                if (j < s.length && (s[j] == 'e' || s[j] == 'E')) {
                    j++;
                    if (j < s.length && (s[j] == '+' || s[j] == '-')) {
                        j++;
                    }
                    digits = digits(s, j);
                    if (digits == j) {
                        return false;
                    }
                    j = digits;
                }
                i = j - 1;
            }
            state[depth] = value;
            seen = true;
        }
        return seen && !inString && depth == 0 && state[0] == value;
    }

    private static int digits(byte[] s, int i)
    {
        while (i < s.length && s[i] >= '0' && s[i] <= '9') {
            i++;
        }
        return i;
    }

    private static boolean contains(byte[] haystack, byte[] needle)
    {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static byte[] escaped(byte[] text)
    {
        final ByteArrayOutputStream out = new ByteArrayOutputStream(text.length);
        for (byte b : text) {
            AuditRedaction.escape(out, b & 0xff);
        }
        return out.toByteArray();
    }

    private static boolean blank(byte c)
    {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    private static void text(ByteArrayOutputStream out, String s)
    {
        out.writeBytes(s.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * fractal_audit_log(entry_type, payload_json [, session_id [, actor]]) appends
     * a record to the decision audit chain. The daemon cannot tell who the caller
     * is, so the record says which session, if one was given, and the actor the
     * caller names; {@code FRACTALSQL_AUDIT_REQUIRE_ACTOR=1} refuses a call that
     * gives no session.
     */
    private static Udf.Body auditLog(Udf.Statement st) throws Udf.Refused
    {
        if (st.count < 2 || st.count > 4) {
            throw new Udf.Refused("fractal_audit_log(entry_type, payload_json[, session_id[, actor]]): expected "
                    + "2 to 4 arguments, got " + st.count);
        }
        st.kinds(STRING, STRING, INT, STRING);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0) || Enterprise.api() == null) {
                return Udf.Value.NULL;
            }
            final byte[] type = row.bytes(0);
            final byte[] payload = row.isNull(1) ? "null".getBytes(StandardCharsets.US_ASCII) : row.bytes(1);
            final boolean attested = !row.isNull(2);
            final long session = attested ? row.integer(2) : 0;
            if (attested) {
                unlocked(session);
            } else {
                final String required = System.getenv("FRACTALSQL_AUDIT_REQUIRE_ACTOR");
                if (required != null && !required.isEmpty() && required.charAt(0) != '0') {
                    throw new Udf.Failed();
                }
            }
            // The record is checked here, since anyone can call this and the chain vouches only for bytes.
            if (type.length > MAX_LABEL_BYTES || payload.length > MAX_AUDIT_BYTES || !wellFormed(payload)
                    || contains(payload, "\"_actor\"".getBytes(StandardCharsets.US_ASCII))) {
                throw new Udf.Failed();
            }
            final ByteArrayOutputStream attribution = new ByteArrayOutputStream();
            text(attribution, "{\"session\":" + session + ",\"attested\":" + attested);
            if (!row.isNull(3)) {
                if (row.bytes(3).length > MAX_LABEL_BYTES) {
                    throw new Udf.Failed();
                }
                text(attribution, ",\"actor\":\"");
                attribution.writeBytes(escaped(row.bytes(3)));
                attribution.write('"');
            }
            attribution.write('}');
            if (attribution.size() > MAX_ATTRIBUTION) {
                throw new Udf.Failed();
            }
            // The attribution goes inside an object payload; anything else is wrapped to hold it.
            int from = 0;
            int to = payload.length;
            while (from < to && blank(payload[from])) {
                from++;
            }
            while (to > from && blank(payload[to - 1])) {
                to--;
            }
            final boolean object = from < to && payload[from] == '{' && payload[to - 1] == '}';
            boolean emptyObject = false;
            if (object) {
                int q = from + 1;
                while (q < to - 1 && blank(payload[q])) {
                    q++;
                }
                emptyObject = q == to - 1;
            }
            final ByteArrayOutputStream record = new ByteArrayOutputStream(payload.length + 1536);
            text(record, "{\"type\":\"");
            record.writeBytes(escaped(type));
            text(record, "\",\"entry\":");
            if (object && !emptyObject) {
                record.write(payload, from, to - 1 - from);
                text(record, ",\"_actor\":");
            } else if (object) {
                text(record, "{\"_actor\":");
            } else {
                text(record, "{\"value\":");
                record.write(payload, from, to - from);
                text(record, ",\"_actor\":");
            }
            record.writeBytes(attribution.toByteArray());
            text(record, "}}");
            try {
                Enterprise.writeAudit(record.toByteArray());
            } catch (IOException e) {
                throw new Udf.Failed("fractalsql: the audit record was not written: " + e.getMessage());
            }
            return Udf.Value.integer(0);
        };
    }

    /** fractal_audit_unpack(blob): a ledger blob as JSON; an empty argument means the latest one written. */
    private static Udf.Body auditUnpack(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_audit_unpack(blob)");
        st.kinds(STRING);
        st.maybeNull = true;
        st.maxLength = MAX_ANSWER_BYTES;
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final Enterprise.Api api = loaded();
            byte[] blob = row.bytes(0);
            if (blob.length == 0) {
                try {
                    blob = LedgerFile.INSTANCE.readEntry(1);
                } catch (IOException e) {
                    return Udf.Value.NULL;
                }
            }
            final byte[] json = api.auditUnpack(blob);
            if (json.length > MAX_ANSWER_BYTES) {
                throw new Udf.Failed();
            }
            return Udf.Value.of(json);
        };
    }

    /** The inputs the three portfolio functions share. */
    private record Problem(double[] returns, double[] covariance, int k, int restarts, long seed) {}

    private static void portfolioStatement(Udf.Statement st)
    {
        st.maybeNull = true;
        st.maxLength = MAX_ANSWER_BYTES;
    }

    private static void sized(Udf.Row row) throws Udf.Failed
    {
        if (row.bytes(0).length > MAX_CORPUS_BYTES || row.bytes(1).length > MAX_CORPUS_BYTES) {
            throw new Udf.Failed();
        }
    }

    private static Problem problem(Udf.Row row, long restarts, long seed) throws Udf.Failed
    {
        final double[] returns = Parse.vector(row.bytes(0));
        final double[] covariance = Parse.vector(row.bytes(1));
        final long k = row.integer(2);
        final int n = returns.length;
        if (n > MAX_ASSETS || covariance.length != (long) n * n || k <= 0 || k > n) {
            throw new Udf.Failed();
        }
        return new Problem(returns, covariance, (int) k, (int) restarts, seed);
    }

    private static void within(long restarts) throws Udf.Failed
    {
        if (restarts < 1 || restarts > 64) {
            throw new Udf.Failed();
        }
    }

    /** gaussian is false, levy true. */
    private static boolean levy(byte[] mode) throws Udf.Failed
    {
        if (mode == null) {
            return false;
        }
        final String name = new String(mode, StandardCharsets.ISO_8859_1);
        if (name.equals("gaussian")) {
            return false;
        }
        if (name.equals("levy")) {
            return true;
        }
        throw new Udf.Failed();
    }

    /** The library, when it has the multimodal portfolio; else null. */
    private static Enterprise.Api portfolios()
    {
        final Enterprise.Api api = Enterprise.api();
        return api != null && api.hasPortfolio() ? api : null;
    }

    /** The first {@code most} portfolios: the library is not trusted to stay within what was asked. */
    private static List<Object> atMost(List<Object> found, int most)
    {
        return found.size() > most ? found.subList(0, most) : found;
    }

    private static String g(double v)
    {
        return CFormat.general(v, 10);
    }

    private static void weights(StringBuilder out, Object portfolio) throws Udf.Failed
    {
        final double[] w = (double[]) Enterprise.component(portfolio, "weights");
        out.append(",\"weights\":[");
        for (int i = 0; i < w.length; i++) {
            out.append(i > 0 ? "," : "").append(g(w[i]));
            if (out.length() > MAX_ANSWER_BYTES) {
                throw new Udf.Failed();
            }
        }
        out.append("]}");
    }

    /** Records the decision with the very document the caller gets, so the two cannot differ. */
    private static void audit(String type, Problem p, String settings, String result)
    {
        final ByteBuffer inputs = ByteBuffer.allocate((p.returns.length + p.covariance.length) * 8)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (double v : p.returns) {
            inputs.putDouble(v);
        }
        for (double v : p.covariance) {
            inputs.putDouble(v);
        }
        final String hash;
        try {
            hash = CFormat.hex(MessageDigest.getInstance("SHA-256").digest(inputs.array()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        Enterprise.auditBestEffort(("{\"type\":\"" + type + "\",\"entry\":{\"seed\":" + p.seed + ",\"n_assets\":"
                + p.returns.length + ",\"k\":" + p.k + ",\"n_restarts\":" + p.restarts + "," + settings
                + ",\"inputs_hash\":\"" + hash + "\",\"result\":" + result + "}}")
                .getBytes(StandardCharsets.US_ASCII));
    }

    private static Udf.Value diverse(Enterprise.Api api, Problem p, double overlap, double quality,
            boolean opposition, boolean levy) throws Udf.Failed
    {
        final List<Object> found = atMost(api.multimodal(p.returns, p.covariance, p.k, p.restarts, overlap, quality,
                p.seed, opposition, levy), p.restarts);
        final StringBuilder out = new StringBuilder("{\"n_found\":").append(found.size())
                .append(",\"candidates\":[");
        for (int c = 0; c < found.size(); c++) {
            out.append(c > 0 ? "," : "").append("{\"sharpe\":")
                    .append(g((double) Enterprise.component(found.get(c), "sharpe")));
            weights(out, found.get(c));
        }
        final String result = out.append("]}").toString();
        audit("portfolio_optimize_multimodal", p,
                "\"overlap_threshold\":" + g(overlap) + ",\"quality_frac\":" + g(quality), result);
        return Udf.Value.of(result);
    }

    private static boolean anyNull(Udf.Row row, int arguments)
    {
        for (int i = 0; i < arguments; i++) {
            if (row.isNull(i)) {
                return true;
            }
        }
        return false;
    }

    private static void fractions(double overlap, double quality) throws Udf.Failed
    {
        if (!(overlap >= 0.0 && overlap <= 1.0) || !(quality > 0.0 && quality <= 1.0)) {
            throw new Udf.Failed();
        }
    }

    private static Udf.Body multimodal(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(7, "fractal_optimize_portfolio_multimodal(mu_csv, cov_csv, k, n_restarts, "
                + "overlap_threshold, quality_frac, seed)");
        st.kinds(STRING, STRING, INT, INT, REAL, REAL, INT);
        portfolioStatement(st);
        return row -> {
            if (anyNull(row, 7)) {
                return Udf.Value.NULL;
            }
            final Enterprise.Api api = portfolios();
            if (api == null) {
                return Udf.Value.NULL;
            }
            sized(row);
            final long restarts = row.integer(3);
            final double overlap = row.real(4);
            final double quality = row.real(5);
            // A negative number is not a seed.
            final long seed = Math.max(0, row.integer(6));
            within(restarts);
            fractions(overlap, quality);
            return diverse(api, problem(row, restarts, seed), overlap, quality, false, false);
        };
    }

    private static Udf.Body multimodalEx(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(9, "fractal_optimize_portfolio_multimodal_ex(mu_csv, cov_csv, k, n_restarts, "
                + "overlap_threshold, quality_frac, seed, use_obl, diffusion_mode)");
        st.kinds(STRING, STRING, INT, INT, REAL, REAL, INT, INT, STRING);
        portfolioStatement(st);
        return row -> {
            if (anyNull(row, 8)) {
                return Udf.Value.NULL;
            }
            final Enterprise.Api api = portfolios();
            if (api == null) {
                return Udf.Value.NULL;
            }
            sized(row);
            final long restarts = row.integer(3);
            final double overlap = row.real(4);
            final double quality = row.real(5);
            final long seed = Math.max(0, row.integer(6));
            final boolean opposition = row.integer(7) != 0;
            final boolean levy = levy(row.bytes(8));
            within(restarts);
            fractions(overlap, quality);
            return diverse(api, problem(row, restarts, seed), overlap, quality, opposition, levy);
        };
    }

    private static Udf.Body pareto(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(8, "fractal_optimize_portfolio_multimodal_pareto(mu_csv, cov_csv, k, n_restarts, "
                + "max_front, seed, use_obl, diffusion_mode)");
        st.kinds(STRING, STRING, INT, INT, INT, INT, INT, STRING);
        portfolioStatement(st);
        return row -> {
            if (anyNull(row, 7)) {
                return Udf.Value.NULL;
            }
            final Enterprise.Api api = portfolios();
            if (api == null) {
                return Udf.Value.NULL;
            }
            sized(row);
            final long restarts = row.integer(3);
            final long maxFront = row.integer(4);
            final long seed = Math.max(0, row.integer(5));
            final boolean opposition = row.integer(6) != 0;
            final boolean levy = levy(row.bytes(7));
            within(restarts);
            if (maxFront < 1 || maxFront > restarts) {
                throw new Udf.Failed();
            }
            final Problem p = problem(row, restarts, seed);
            final List<Object> front = atMost(api.pareto(p.returns, p.covariance, p.k, p.restarts, (int) maxFront,
                    p.seed, opposition, levy), (int) maxFront);
            final StringBuilder out = new StringBuilder("{\"n_found\":").append(front.size())
                    .append(",\"candidates\":[");
            for (int c = 0; c < front.size(); c++) {
                final double expected = (double) Enterprise.component(front.get(c), "expected");
                final double risk = (double) Enterprise.component(front.get(c), "risk");
                out.append(c > 0 ? "," : "").append("{\"return\":").append(g(expected)).append(",\"risk\":")
                        .append(g(risk)).append(",\"sharpe\":").append(g(risk != 0.0 ? expected / risk : 0.0));
                weights(out, front.get(c));
            }
            final String result = out.append("]}").toString();
            audit("portfolio_optimize_multimodal_pareto", p, "\"max_front\":" + maxFront, result);
            return Udf.Value.of(result);
        };
    }
}
