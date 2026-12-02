/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Druid as the tools see it. Each session has a connection of its own. A call written as one SQL function goes to Druid's
 * SQL API, or to the extension's endpoint when the function lives there.
 *
 * <p>A bound value or a result is {@code null}, a {@link Long}, a {@link Double}, a {@link String} or a {@code byte[]}.
 */
final class Db {

    static final class Config {
        String druidUrl = "";
        String serviceUrl = "";
        String user = "";
        String password = "";
        String token = "";
        int timeoutMs = 300_000;
        boolean insecureTls;
        boolean agentPartial = true;
        boolean lockDestructive;
    }

    private static final class Route {
        final String path;
        final String[] names;

        Route(String path, String... names)
        {
            this.path = path;
            this.names = names;
        }
    }

    private static final Map<String, Route> ROUTES = new HashMap<>();

    private static void route(String function, String path, String... names)
    {
        ROUTES.put(function, new Route(path, names));
    }

    private static void agentRoute(String function, String... names)
    {
        route(function, "/fractalsql/agent/" + function.replaceFirst("^fractal_(agent_)?", ""), names);
    }

    static {
        agentRoute("fractal_agent_anomaly_triage", "log_table", "metric_col", "time_col", "filter_col", "filter_val",
                "baseline_window");
        agentRoute("fractal_agent_regime_triage", "series", "win", "drift_threshold", "context");
        agentRoute("fractal_agent_track_anomaly", "track_table", "emb_col", "baseline_vec", "current_vec",
                "heading_series", "k", "id_col");
        agentRoute("fractal_agent_detour_classify", "vehicle_table", "emb_col", "baseline_vec", "current_vec",
                "gps_trace", "k", "id_col", "boxcount_dim");
        agentRoute("fractal_agent_network_coverage_alert", "point_cloud", "drift_series", "boxcount_dim", "drift_win",
                "drift_threshold", "context");
        agentRoute("fractal_agent_allocate", "mu", "cov", "cardinality", "context");
        agentRoute("fractal_agent_rebalance_sibling", "mu", "cov", "cardinality", "alloc_table", "alloc_emb_col",
                "baseline_vec", "seed", "k", "id_col", "context");
        agentRoute("fractal_agent_diverse_portfolios", "mu", "cov", "cardinality", "n_restarts", "overlap_threshold",
                "quality_frac", "seed", "context", "objective_mode");
        agentRoute("fractal_agent_route_task", "task_emb", "cap_table", "cap_emb_col", "cap_id_col", "budget",
                "cost_per_route");
        agentRoute("fractal_agent_schedule_workload", "task_vec", "node_table", "node_emb_col", "node_id_col",
                "iterations", "population", "k", "context");
        agentRoute("fractal_agent_outlier_intercept", "state_vec", "history_table", "emb_col", "threshold", "metric");
        agentRoute("fractal_agent_patient_deterioration_triage", "patient_table", "vec_col", "query_vec",
                "baseline_vec", "current_vec", "cohort_doc_ids", "k", "id_col");
        agentRoute("fractal_agent_data_analyst", "question", "table_names", "max_retries", "context", "auto_execute");
        route("fractal_sql_agent", "/fractalsql/agent/sql_agent", "question", "table_names", "max_retries",
                "auto_execute");
        agentRoute("fractal_agent_recall_hybrid", "mem_table", "vec_col", "query_vec", "filter_col", "filter_val", "k",
                "id_col", "content_col");
        agentRoute("fractal_agent_recommend_diverse", "catalog_table", "emb_col", "query_vec", "k", "id_col");
        agentRoute("fractal_agent_feedback_audit", "catalog_table", "emb_col", "query_vec", "warmup_table",
                "warmup_vec_col", "warmup_count", "k");
        route("fractal_search_agent", "/fractalsql/agent/search_agent", "query", "table_name", "vector_col",
                "pop_size", "iterations", "meta_filter");
        route("fractal_chunk_text", "/fractalsql/chunk", "text", "chunk_size", "chunk_overlap", "chunk_mode");
        route("fractal_rag_agent", "/fractalsql/agent/rag_agent", "query", "table_name", "vector_col", "meta_filter");
        agentRoute("fractal_agent_plan_explore", "initial_state", "strategy_table", "vector_col", "max_branches");
        agentRoute("fractal_agent_trajectory_predict", "table_name", "vector_col", "baseline_id", "forecast_steps");
        agentRoute("fractal_agent_detect_loop", "agent_id", "state_log", "dim", "n_bits", "seed", "hamming_threshold");
        route("fractal_search_telemetry", "/fractalsql/search/telemetry", "table", "column", "query", "k");
        route("fractal_search_trajectory", "/fractalsql/search/trajectory", "table", "column", "baseline", "current", "k");
        route("fractal_hybrid_clinical_search", "/fractalsql/search/hybrid", "table", "column", "query", "docIds", "k");
        route("fractal_cross_modal_search", "/fractalsql/search/cross-modal", "table", "column", "morph", "clinical",
                "alpha", "k");
        route("fractal_search_explore_table", "/fractalsql/search/explore", "datasource", "vectorColumn", "idColumn",
                "query", "k", "params");
        route("fractal_text_to_sql", "/fractalsql/text-to-sql", "question", "tables");
        route("fractal_optimize_portfolio_multimodal", "/fractalsql/portfolio", "mu", "cov", "k", "n_restarts",
                "overlap_threshold", "quality_frac", "seed");
        route("fractal_optimize_portfolio_multimodal_ex", "/fractalsql/portfolio", "mu", "cov", "k", "n_restarts",
                "overlap_threshold", "quality_frac", "seed", "use_obl", "diffusion_mode");
        route("fractal_optimize_portfolio_multimodal_pareto", "/fractalsql/portfolio", "mu", "cov", "k", "n_restarts",
                "max_front", "seed", "use_obl", "diffusion_mode");
        route("fractal_schema_context", "/fractalsql/schema-context");
    }

    /* What the extension says when a function is closed to queries, and the form of the calls it can be said of. */
    private static final String CLOSED_TO_QUERIES = "is not available in queries on a cluster with authorization";
    private static final Pattern ONE_CALL =
            Pattern.compile("(?i)SELECT (fractal_[a-z0-9_]+)\\((?:\\?(?:, \\?)*)?\\)");

    private static final Set<String> VECTOR_RESULTS = Set.of(
            "fractal_vector", "fractal_vector_from_text", "fractal_vector_add", "fractal_vector_sub",
            "fractal_vector_scale", "fractal_vector_normalize", "fractal_vector_from_float8_array",
            "fractal_embed", "fractal_vector_quantize_binary");

    private final Config config;
    private final String versionExpected;
    private final Map<String, Connection> connections = new LinkedHashMap<>();
    private final ThreadLocal<String> session = ThreadLocal.withInitial(() -> "stdio");
    private final AtomicLong lastFallbackWarning = new AtomicLong();

    Db(Config config, String versionExpected)
    {
        this.config = config;
        this.versionExpected = versionExpected;
    }

    /** The session whose connection this thread's calls use. */
    void select(String key)
    {
        session.set(key);
    }

    void close(String key)
    {
        synchronized (connections) {
            connections.remove(key);
        }
    }

    boolean alive()
    {
        try {
            call("SELECT 1");
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    Object call(String sql, Object... binds)
    {
        return connection(session.get()).call(sql, binds);
    }

    private Connection connection(String key)
    {
        synchronized (connections) {
            final Connection c = connections.get(key);
            if (c != null) {
                return c;
            }
        }
        final Connection fresh = new Connection(key);
        fresh.connect();
        synchronized (connections) {
            final Connection other = connections.putIfAbsent(key, fresh);
            if (other != null) {
                return other;
            }
        }
        for (String w : fresh.warnings) {
            Support.event("session_startup_warning", Json.obj().with("session", key).with("note", w));
        }
        return fresh;
    }

    private static String lower(String s)
    {
        return s.toLowerCase(Locale.ROOT);
    }

    /** The function of a statement that is a single "SELECT name(...)", or the empty string. */
    private static String leadingFunction(String sql)
    {
        int i = 0;
        while (i < sql.length() && " \t\r\n".indexOf(sql.charAt(i)) >= 0) {
            i++;
        }
        if (!sql.regionMatches(true, i, "select", 0, 6)) {
            return "";
        }
        i += 6;
        while (i < sql.length() && " \t\r\n".indexOf(sql.charAt(i)) >= 0) {
            i++;
        }
        int j = i;
        while (j < sql.length() && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) {
            j++;
        }
        return j == i || j >= sql.length() || sql.charAt(j) != '(' ? "" : lower(sql.substring(i, j));
    }

    private static Object asText(Object v)
    {
        if (v instanceof byte[]) {
            final String t = Vectors.unpack((byte[]) v);
            return t == null ? "" : t;
        }
        return v;
    }

    private static Json.Obj parameter(Object v)
    {
        final String type = v instanceof Long ? "BIGINT" : v instanceof Double ? "DOUBLE" : "VARCHAR";
        return Json.obj().with("type", type).with("value", asText(v));
    }

    private static Object cell(Object c)
    {
        if (c == null || c instanceof String || c instanceof Long) {
            return c;
        }
        if (c instanceof Boolean) {
            return (Boolean) c ? 1L : 0L;
        }
        if (c instanceof BigInteger) {
            return ((BigInteger) c).longValue();
        }
        if (c instanceof Double) {
            return Double.isFinite((Double) c) ? c : null;
        }
        return Json.dump(c);
    }

    private static double numberOf(Object v)
    {
        return v instanceof Long || v instanceof Double ? ((Number) v).doubleValue() : Double.NaN;
    }

    private static final class Adapted {
        String sql;
        Object[] binds;
        String trimKey = "";
        long trimTo = -1;
    }

    private static long wholeOf(Object v, String what)
    {
        final double n = numberOf(v);
        if (!Double.isFinite(n) || n < -9.0e18 || n > 9.0e18) {
            throw Support.schema(what + " must be a number");
        }
        return (long) n;
    }

    private static void fixedDefault(String what, Object v, double fixed)
    {
        final double n = numberOf(v);
        if (!Double.isNaN(n) && n != fixed) {
            throw Support.schema(what + " is fixed at " + (long) fixed + " on this engine");
        }
    }

    private static String select(String function, int arguments)
    {
        return "SELECT " + function + "(" + String.join(", ", java.util.Collections.nCopies(arguments, "?")) + ")";
    }

    /* The functions that take fewer arguments on Druid than the tool offers. */
    private static Adapted adapt(String fn, Object[] b)
    {
        final Adapted a = new Adapted();
        if (fn.equals("fractal_tda_persistence_diagram") && b.length == 5) {
            fixedDefault("max_h0_bars", b[4], 64);
            a.binds = Arrays.copyOf(b, 4);
        } else if (fn.equals("fractal_state_fingerprint") && b.length == 3) {
            fixedDefault("seed", b[2], 0);
            a.binds = Arrays.copyOf(b, 2);
        } else if (fn.equals("fractal_periodogram") && b.length == 2) {
            a.binds = Arrays.copyOf(b, 1);
            a.trimKey = "freqs";
            a.trimTo = wholeOf(b[1], "freqs");
        } else if (fn.equals("fractal_change_point_detect") && b.length == 4) {
            a.binds = Arrays.copyOf(b, 3);
            a.trimKey = "indices";
            a.trimTo = wholeOf(b[3], "indices");
        } else if (fn.equals("fractal_spectrogram_entropy") && b.length == 4) {
            a.binds = Arrays.copyOf(b, 3);
            a.trimKey = "entropy";
            a.trimTo = wholeOf(b[3], "entropy");
        } else if (fn.equals("fractal_optimize_portfolio") && b.length == 6) {
            fixedDefault("seed", b[3], 0);
            a.binds = new Object[] {b[0], b[1], b[2], b[4], "levy".equals(b[5]) ? 1L : 0L};
            a.sql = select("fractal_optimize_portfolio_ex", 5);
            return a;
        } else if (fn.equals("fractal_feedback_report") && b.length == 2) {
            a.binds = new Object[] {b[0], b[1], 0L};
        } else {
            return null;
        }
        a.sql = select(fn, a.binds.length);
        return a;
    }

    private static byte[] fromHex(String hex)
    {
        final byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i + 1 < hex.length(); i += 2) {
            final int high = Character.digit(hex.charAt(i), 16);
            final int low = Character.digit(hex.charAt(i + 1), 16);
            if (high < 0) {
                throw new IllegalStateException("the engine's fingerprint is not hexadecimal");
            }
            out[i / 2] = (byte) (low < 0 ? high : high * 16 + low);
        }
        return out;
    }

    private final class Connection {
        private final String key;
        private Http1.Url sqlUrl;
        private Http1.Url serviceUrl;
        private String authorization = "";
        final List<String> warnings = new ArrayList<>();

        Connection(String key)
        {
            this.key = key;
        }

        void connect()
        {
            sqlUrl = Http1.parse(config.druidUrl);
            serviceUrl = Http1.parse(config.serviceUrl.isEmpty() ? config.druidUrl : config.serviceUrl);
            if (!config.token.isEmpty()) {
                authorization = "Bearer " + config.token;
            } else if (!config.user.isEmpty()) {
                authorization = "Basic " + Base64.getEncoder()
                        .encodeToString((config.user + ":" + config.password).getBytes(StandardCharsets.UTF_8));
            }
            call("SELECT 1");
            if (config.lockDestructive) {
                try {
                    run("SELECT FRACTAL_LOCK_DESTRUCTIVE()");
                } catch (RuntimeException e) {
                    warnings.add("FSQL_MCP_READ_ONLY: the daemon's destructive latch was not applied (server-side "
                            + "refusal still active): " + e.getMessage());
                    Support.event("startup_warning", Json.obj().with("note", warnings.get(warnings.size() - 1)));
                }
            }
            try {
                final List<Object[]> rows = run("SELECT FRACTAL_VERSION()");
                if (!rows.isEmpty() && rows.get(0).length > 0 && rows.get(0)[0] instanceof String
                        && !rows.get(0)[0].equals(versionExpected)) {
                    warnings.add("version skew: the extension reports " + rows.get(0)[0] + ", plugin built against "
                            + versionExpected);
                    Support.event("startup_warning", Json.obj().with("note", warnings.get(warnings.size() - 1))
                            .with("action", "warn-not-fail: the SQL surface is stable across the compat matrix"));
                }
            } catch (RuntimeException e) {
                // the version is only advice
            }
        }

        synchronized Object call(String sql, Object... binds)
        {
            final String fn = leadingFunction(sql);
            if (fn.equals("fractal_set_actor")) {
                return null;
            }
            if ((fn.equals("fractal_config_set") && binds.length == 2)
                    || (fn.equals("fractal_config_get") && binds.length == 1)) {
                final Object[] withSession = Arrays.copyOf(binds, binds.length + 1);
                withSession[binds.length] = key;
                return first(run(select(fn, withSession.length), withSession));
            }
            if (fn.equals("fractal_search_explore")) {
                return routed("fractal_search_explore_table", binds);
            }
            if (fn.startsWith("fractal_vectorizer_")) {
                return vectorizer(fn, binds);
            }
            if (fn.startsWith("fractal_index_") || fn.equals("fractal_search")) {
                return index(fn, binds);
            }
            if (ROUTES.containsKey(fn)) {
                return routed(fn, binds);
            }
            if (fn.equals("fractal_ledger_verify")) {
                final double kind = binds.length == 0 ? 1.0 : numberOf(binds[0]);
                if (kind != 1.0) {
                    final Http1.Response r = service("POST", "/fractalsql/ledger",
                            Json.obj().with("action", "verify").with("kind", (long) kind), "the ledger call");
                    try {
                        final Object j = Json.parse(r.body);
                        if (j instanceof Json.Obj && ((Json.Obj) j).get("verify") instanceof String) {
                            return ((Json.Obj) j).get("verify");
                        }
                    } catch (Json.Malformed e) {
                        // answered as it came
                    }
                    return r.text();
                }
                return first(run("SELECT fractal_ledger_verify()"));
            }
            final Adapted adapted = adapt(fn, binds);
            if (adapted != null) {
                return trimmed(fn, adapted, first(run(adapted.sql, adapted.binds)));
            }
            final Object v = first(run(sql, binds));
            if (fn.equals("fractal_state_fingerprint") && v instanceof String) {
                return fromHex((String) v);
            }
            if (VECTOR_RESULTS.contains(fn) && v instanceof String) {
                final float[] parsed = Vectors.parseText((String) v);
                if (parsed != null) {
                    return Vectors.pack(parsed);
                }
            }
            return v;
        }

        private Object trimmed(String fn, Adapted a, Object v)
        {
            if (!a.trimKey.isEmpty() && a.trimTo > 0 && v instanceof String) {
                try {
                    final Object doc = Json.parse((String) v);
                    for (String k : new String[] {"freqs", "power", "indices", "entropy"}) {
                        if (doc instanceof Json.Obj && ((Json.Obj) doc).get(k) instanceof Json.Arr
                                && ((Json.Arr) ((Json.Obj) doc).get(k)).size() > a.trimTo
                                && (a.trimKey.equals(k) || (a.trimKey.equals("freqs") && k.equals("power")))) {
                            final Json.Arr shorter = new Json.Arr();
                            shorter.addAll(((Json.Arr) ((Json.Obj) doc).get(k)).subList(0, (int) a.trimTo));
                            ((Json.Obj) doc).put(k, shorter);
                        }
                    }
                    return Json.dump(doc);
                } catch (Json.Malformed e) {
                    // answered as it came
                }
            }
            return fn.equals("fractal_state_fingerprint") && v instanceof String ? fromHex((String) v) : v;
        }

        private Object first(List<Object[]> rows)
        {
            return rows.isEmpty() || rows.get(0).length == 0 ? null : rows.get(0)[0];
        }

        private List<Object[]> run(String sql, Object... binds)
        {
            final Json.Obj body = Json.obj().with("query", sql).with("resultFormat", "array").with("header", false)
                    .with("context", Json.obj().with("sqlTimeZone", "UTC"));
            if (binds.length > 0) {
                final Json.Arr parameters = new Json.Arr();
                for (Object b : binds) {
                    parameters.add(parameter(b));
                }
                body.put("parameters", parameters);
            }
            final Http1.Response r = Http1.request(sqlUrl, "POST", "/druid/v2/sql",
                    Json.dump(body).getBytes(StandardCharsets.UTF_8), authorization, config.timeoutMs, config.insecureTls);
            if (r.status != 200) {
                final Support.ToolError refused = failure(r, "the Druid SQL call");
                final Matcher call = ONE_CALL.matcher(sql);
                if (refused.getMessage().contains(CLOSED_TO_QUERIES) && call.matches()) {
                    final List<Object[]> answer = new ArrayList<>();
                    answer.add(new Object[] {permitted(call.group(1), binds)});
                    return answer;
                }
                throw refused;
            }
            final Object rows;
            try {
                rows = Json.parse(r.body);
            } catch (Json.Malformed e) {
                throw Support.connectivity("Druid returned a result that is not JSON");
            }
            final List<Object[]> out = new ArrayList<>();
            if (rows instanceof Json.Arr) {
                for (Object row : (Json.Arr) rows) {
                    final List<Object> cells = new ArrayList<>();
                    if (row instanceof Json.Arr) {
                        ((Json.Arr) row).forEach(c -> cells.add(cell(c)));
                    } else if (row instanceof Json.Obj) {
                        ((Json.Obj) row).values().forEach(c -> cells.add(cell(c)));
                    } else if (row != null) {
                        cells.add(cell(row));
                    }
                    out.add(cells.toArray());
                }
            }
            return out;
        }

        /* A function asked of the extension's endpoint, which checks this user's permission before it calls it. */
        private Object permitted(String function, Object[] binds)
        {
            final Json.Arr args = new Json.Arr();
            for (Object b : binds) {
                args.add(asText(b));
            }
            final Http1.Response r = service("POST", "/fractalsql/call",
                    Json.obj().with("function", function.toLowerCase(Locale.ROOT)).with("args", args),
                    "the extension call");
            try {
                final Object j = Json.parse(r.body);
                if (j instanceof Json.Obj && ((Json.Obj) j).containsKey("result")) {
                    return cell(((Json.Obj) j).get("result"));
                }
            } catch (Json.Malformed e) {
                // reported below
            }
            throw Support.connectivity("the extension returned a result that is not understood");
        }

        private Support.ToolError failure(Http1.Response r, String what)
        {
            String message = what + " failed (HTTP " + r.status + ")";
            try {
                final Object j = Json.parse(r.body);
                if (j instanceof Json.Obj) {
                    final Json.Obj o = (Json.Obj) j;
                    if (o.containsKey("errorMessage")) {
                        if (!(o.get("errorMessage") instanceof String)) {
                            throw new Json.Malformed("not a message");
                        }
                        message = (String) o.get("errorMessage");
                    } else if (o.get("error") instanceof String) {
                        message = (String) o.get("error");
                    } else if (o.get("message") instanceof String) {
                        message = (String) o.get("message");
                    }
                }
            } catch (Json.Malformed e) {
                if (r.body.length > 0 && r.body.length < 400) {
                    message += ": " + r.text();
                }
            }
            final boolean connectivity = r.status == 401 || r.status == 403 || r.status >= 502;
            return new Support.ToolError(connectivity ? Support.ErrorClass.CONNECTIVITY : Support.ErrorClass.ENGINE,
                    Support.sanitizeSecrets(message));
        }

        /* A request to one of the extension's endpoints. */
        private Http1.Response service(String method, String path, Json.Obj body, String what)
        {
            final Http1.Response r = Http1.request(serviceUrl, method, path,
                    body == null ? new byte[0] : Json.dump(body).getBytes(StandardCharsets.UTF_8), authorization,
                    config.timeoutMs, config.insecureTls);
            if (r.status != 200) {
                warnServiceFallback(r.status);
                throw failure(r, what);
            }
            return r;
        }

        private void warnServiceFallback(int status)
        {
            if ((status != 404 && status != 405)
                    || !(config.serviceUrl.isEmpty() || config.serviceUrl.equals(config.druidUrl))) {
                return;
            }
            final long now = System.nanoTime() / 1_000_000_000L;
            final long before = lastFallbackWarning.get();
            final long stamp = now == 0 ? 1 : now;
            if ((before != 0 && stamp - before < 3600) || !lastFallbackWarning.compareAndSet(before, stamp)) {
                return;
            }
            Support.warn("WARN: an extension call to " + config.druidUrl + " returned " + status
                    + "; DRUID_URL may be a router that does not serve /fractalsql. Set DRUID_FRACTALSQL_URL "
                    + "to a broker (for example http://localhost:8082)");
        }

        private Object routed(String fn, Object[] binds)
        {
            final Route route = ROUTES.get(fn);
            final Json.Obj body = Json.obj();
            for (int i = 0; i < binds.length && i < route.names.length; i++) {
                if (binds[i] != null) {
                    body.with(route.names[i], asText(binds[i]));
                }
            }
            if (fn.equals("fractal_hybrid_clinical_search") && body.get("docIds") instanceof String) {
                try {
                    body.put("docIds", Json.parse((String) body.get("docIds")));
                } catch (Json.Malformed e) {
                    // sent as it came
                }
            }
            if ((fn.equals("fractal_agent_data_analyst") || fn.equals("fractal_sql_agent"))
                    && body.get("auto_execute") instanceof Number) {
                body.put("auto_execute", ((Number) body.get("auto_execute")).longValue() != 0);
            }
            if (fn.startsWith("fractal_optimize_portfolio_multimodal")) {
                body.with("mode", fn.endsWith("_ex") ? "ex" : fn.endsWith("_pareto") ? "pareto" : "multimodal");
            }
            final boolean get = fn.equals("fractal_schema_context");
            body.with("partial", config.agentPartial);
            return service(get ? "GET" : "POST", route.path, get ? null : body, "the extension call").text();
        }

        private Object vectorizer(String fn, Object[] binds)
        {
            final Json.Obj body = Json.obj();
            if (fn.equals("fractal_vectorizer_create")) {
                body.with("action", "create").with("source_table", asText(binds[0]))
                        .with("source_column", asText(binds[1])).with("embedding_column", asText(binds[2]));
                if (binds.length > 3 && binds[3] instanceof String) {
                    try {
                        final Object options = Json.parse((String) binds[3]);
                        if (options instanceof Json.Obj) {
                            final Json.Obj o = (Json.Obj) options;
                            if (o.containsKey("id_col")) {
                                body.put("id_column", o.remove("id_col"));
                            }
                            body.put("options", o);
                        }
                    } catch (Json.Malformed e) {
                        // no options
                    }
                }
                if (!body.containsKey("id_column")) {
                    body.with("id_column", "id");
                }
            } else if (fn.equals("fractal_vectorizer_list")) {
                body.with("action", "list");
            } else if (fn.equals("fractal_vectorizer_process_queue")) {
                body.with("action", "process_queue").with("batch_size", asText(binds[0]));
            } else {
                body.with("action", fn.substring("fractal_vectorizer_".length())).with("id", asText(binds[0]));
            }
            return service("POST", "/fractalsql/vectorizer", body, "the vectorizer call").text();
        }

        private Object index(String fn, Object[] binds)
        {
            final Json.Obj body = Json.obj();
            final int optionsAt;
            if (fn.equals("fractal_search")) {
                body.with("action", "search").with("table", asText(binds[0])).with("column", asText(binds[1]))
                        .with("query", asText(binds[2])).with("k", asText(binds[3]));
                optionsAt = 4;
            } else if (fn.equals("fractal_index_create") || fn.equals("fractal_index_ensure")) {
                body.with("action", fn.substring("fractal_index_".length())).with("table", asText(binds[0]))
                        .with("column", asText(binds[1]));
                optionsAt = 2;
            } else if (fn.equals("fractal_index_rebuild")) {
                body.with("action", "rebuild").with("name", asText(binds[0]));
                optionsAt = 1;
            } else if (fn.equals("fractal_index_candidates")) {
                body.with("action", "candidates").with("table", asText(binds[0])).with("column", asText(binds[1]))
                        .with("query", asText(binds[2]));
                optionsAt = 3;
            } else {
                body.with("action", fn.substring("fractal_index_".length()));
                if (binds.length > 0) {
                    body.with("name", asText(binds[0]));
                }
                optionsAt = Integer.MAX_VALUE;
            }
            if (binds.length > optionsAt && binds[optionsAt] instanceof String) {
                body.with("options", binds[optionsAt]);
            }
            return service("POST", "/fractalsql/index", body, "the index call").text();
        }
    }
}
