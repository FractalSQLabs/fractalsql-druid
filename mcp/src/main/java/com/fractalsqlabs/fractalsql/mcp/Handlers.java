/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** What each tool does: it turns its arguments into one or more calls on the database and shapes the answer. */
final class Handlers {

    private Handlers() {}

    interface Body {
        Object call(Args a, String clientKey);
    }

    static final class RowLimits {
        final int ceiling;

        RowLimits(int ceiling)
        {
            this.ceiling = ceiling;
        }
    }

    /** A call's arguments, already checked against the tool's parameters. */
    static final class Args {
        private final Json.Obj values;

        Args(Json.Obj values)
        {
            this.values = values;
        }

        boolean has(String name)
        {
            return values.get(name) != null;
        }

        Object get(String name)
        {
            if (!values.containsKey(name)) {
                throw new IllegalStateException("no argument " + name);
            }
            return values.get(name);
        }

        String str(String name)
        {
            final Object v = get(name);
            if (!(v instanceof String)) {
                throw new IllegalStateException(name + " is not a string");
            }
            return (String) v;
        }

        String str(String name, String otherwise)
        {
            return values.containsKey(name) ? str(name) : otherwise;
        }

        /** The string, or null when it was not given. */
        String optional(String name)
        {
            return has(name) ? str(name) : null;
        }

        long number(String name)
        {
            final Object v = get(name);
            if (v instanceof Number) {
                return ((Number) v).longValue();
            }
            throw new IllegalStateException(name + " is not a number");
        }

        /** A whole number narrowed to 32 bits. */
        long small(String name, int otherwise)
        {
            return values.containsKey(name) ? (long) (int) number(name) : otherwise;
        }

        double real(String name)
        {
            final Object v = get(name);
            if (v instanceof Number) {
                return ((Number) v).doubleValue();
            }
            throw new IllegalStateException(name + " is not a number");
        }

        double real(String name, double otherwise)
        {
            return values.containsKey(name) ? real(name) : otherwise;
        }

        boolean flag(String name, boolean otherwise)
        {
            if (!values.containsKey(name)) {
                return otherwise;
            }
            final Object v = get(name);
            if (!(v instanceof Boolean)) {
                throw new IllegalStateException(name + " is not a boolean");
            }
            return (Boolean) v;
        }

        String vector(String name)
        {
            return Vectors.text(get(name), name);
        }

        String integers(String name)
        {
            return Vectors.integers(get(name), name);
        }

        String strings(String name)
        {
            return Vectors.strings(get(name), name);
        }

        /** The object argument of that name, or an empty one. */
        Json.Obj object(String name)
        {
            final Json.Obj copy = Json.obj();
            if (values.get(name) instanceof Json.Obj) {
                copy.putAll((Json.Obj) values.get(name));
            }
            return copy;
        }
    }

    private static final String SECRET = "***";
    private static final List<String> CONFIG_KEYS = List.of(
            "reasoning_plugin", "reasoning_url", "reasoning_model", "reasoning_allow_plaintext",
            "embed_url", "embed_model", "think", "think_provider", "think_native_url", "think_num_ctx",
            "t2s_max_attempts", "t2s_allowed_statements", "t2s_use_review", "enterprise_lib", "enterprise_ledger_key",
            "enterprise_require_signature", "agent_partial_reasoning_fail");
    private static final String SCOPE = "per-session (THIS MCP session only: the daemon keeps the overlay per session, "
            + "and another MCP client inherits nothing)";
    private static final AtomicBoolean ADMIN_WARNED = new AtomicBoolean();

    private static boolean secretKey(String key)
    {
        return key.equals("reasoning_token") || key.equals("enterprise_ledger_key");
    }

    private static boolean enterpriseKey(String key)
    {
        return key.equals("enterprise_lib") || key.equals("enterprise_require_signature")
                || key.equals("enterprise_ledger_key");
    }

    private static String redacted(String key, String value)
    {
        return secretKey(key) ? SECRET : value;
    }

    private static Map<String, Body> table;

    private static void add(String name, Body body)
    {
        if (table.put(name, body) != null) {
            throw new IllegalStateException("two behaviours for " + name);
        }
    }

    /** A count the caller asks for, held within the row limit. */
    private static final class Bounded {
        final long passed;
        final long requested;

        Bounded(Args a, String key, int otherwise, RowLimits rows)
        {
            long wanted = otherwise;
            if (a.has(key)) {
                if (!Json.isInteger(a.get(key))) {
                    throw Support.schema(key + " must be an integer");
                }
                wanted = (int) a.number(key);
            }
            if (wanted < 1 || wanted >= 1_000_000) {
                throw Support.schema(key + " out of range [1, 1000000)");
            }
            int limit = 100;
            if (a.has("limit")) {
                if (!Json.isInteger(a.get("limit")) || (int) a.number("limit") < 1) {
                    throw Support.schema("limit must be a positive integer");
                }
                limit = (int) a.number("limit");
            }
            requested = wanted;
            passed = Math.min(wanted, Math.min(limit, rows.ceiling));
        }

        Object annotate(Object result)
        {
            if (requested <= passed) {
                return result;
            }
            return Json.obj().with("rows", result).with("truncated", true).with("total_scanned", requested);
        }
    }

    static Object lenient(Object value)
    {
        if (!(value instanceof String)) {
            return Json.obj().with("ok", true);
        }
        final String s = (String) value;
        try {
            if (Json.nestsTooDeep(s)) {
                throw new Json.Malformed("nesting too deep");
            }
            return Json.parse(s);
        } catch (Json.Malformed e) {
            return Json.obj().with("text", s);
        }
    }

    private static Object strict(Object value)
    {
        if (!(value instanceof String)) {
            throw new Support.ToolError(Support.ErrorClass.SERVER, "expected a JSON document, engine returned NULL");
        }
        try {
            if (Json.nestsTooDeep((String) value)) {
                throw new Json.Malformed("nesting too deep");
            }
            return Json.parse((String) value);
        } catch (Json.Malformed e) {
            throw new Support.ToolError(Support.ErrorClass.SERVER,
                    "engine returned non-JSON text where a JSON document was documented");
        }
    }

    static Object scalar(Object value)
    {
        return value instanceof byte[] ? null : value;
    }

    private static Json.Obj wrapped(Object value)
    {
        final Object v = scalar(value);
        return Json.obj().with("value", v instanceof Double && !Double.isFinite((Double) v) ? null : v);
    }

    private static String sql(String function, int arguments)
    {
        final StringBuilder b = new StringBuilder("SELECT ").append(function).append('(');
        for (int i = 0; i < arguments; i++) {
            b.append(i > 0 ? ", ?" : "?");
        }
        return b.append(')').toString();
    }

    static Map<String, Body> all(Db db, RowLimits rows)
    {
        table = new LinkedHashMap<>();
        discovery(db, rows);
        cognition(db);
        agency(db);
        analytics(db);
        enterprise(db);
        vectorizer(db);
        index(db);
        admin(db);
        return table;
    }

    // -- discovery ----------------------------------------------------------

    private static void discovery(Db db, RowLimits rows)
    {
        for (String name : new String[] {"fractal_sfs_converge", "fractal_sfs_converge_debug"}) {
            add(name, (a, c) -> strict(db.call(sql(name, 4), a.vector("query"), a.small("iterations", 30),
                    a.small("population_size", 50), a.small("diffusion_factor", 2))));
        }
        add("fractal_search_explore", (a, c) -> {
            final Bounded n = new Bounded(a, "population_size", 50, rows);
            final Json.Obj params = a.object("params").with("population_size", n.passed);
            return n.annotate(strict(db.call(sql("fractal_search_explore", 6), a.str("table_name"), a.str("vector_col"),
                    a.optional("id_col"), a.vector("query"), n.passed, Json.dump(params))));
        });
        add("fractal_search_telemetry", (a, c) -> {
            final Bounded n = new Bounded(a, "k", 5, rows);
            return n.annotate(strict(db.call(sql("fractal_search_telemetry", 4), a.str("table_name"),
                    a.str("vector_col"), a.vector("query"), n.passed)));
        });
        add("fractal_hybrid_clinical_search", (a, c) -> {
            final Bounded n = new Bounded(a, "k", 5, rows);
            return n.annotate(strict(db.call(sql("fractal_hybrid_clinical_search", 5), a.str("table_name"),
                    a.str("vector_col"), a.vector("query"), a.integers("doc_ids"), n.passed)));
        });
        add("fractal_search_trajectory", (a, c) -> {
            final Bounded n = new Bounded(a, "k", 5, rows);
            return n.annotate(strict(db.call(sql("fractal_search_trajectory", 5), a.str("table_name"),
                    a.str("vector_col"), a.vector("baseline_vector"), a.vector("current_vector"), n.passed)));
        });
        add("fractal_cross_modal_search", (a, c) -> {
            final Bounded n = new Bounded(a, "k", 5, rows);
            return n.annotate(strict(db.call(sql("fractal_cross_modal_search", 6), a.str("table_name"),
                    a.str("vector_col"), a.vector("morphology_vector"), a.vector("clinical_vector"),
                    a.real("alpha_weight"), n.passed)));
        });
        for (String name : new String[] {"fractal_diversify_enable", "fractal_diversify_disable", "fractal_detect_collapse"}) {
            add(name, (a, c) -> lenient(db.call(sql(name, 0))));
        }
        add("fractal_explain_result", (a, c) -> strict(db.call("SELECT fractal_explain_result()")));
        add("fractal_diversify_set_params", (a, c) -> {
            final Json.Obj body = Json.obj();
            for (String k : new String[] {"window_n", "stall_threshold", "repulsion_sigma", "repulsion_weight",
                "max_shadows_considered", "tail_buffer_cap"}) {
                if (a.has(k)) {
                    body.put(k, a.get(k));
                }
            }
            return lenient(db.call(sql("fractal_diversify_set_params", 1), Json.dump(body)));
        });
        add("fractal_feedback_report", (a, c) -> {
            final List<Object> binds = new ArrayList<>();
            binds.add(a.number("result_handle"));
            binds.add(a.str("kind"));
            if (a.has("dwell_ms")) {
                binds.add(a.number("dwell_ms"));
            }
            return lenient(db.call(sql("fractal_feedback_report", binds.size()), binds.toArray()));
        });
        add("fractal_isolate_background",
                (a, c) -> lenient(db.call(sql("fractal_isolate_background", 1), a.number("result_handle"))));
    }

    // -- cognition ------------------------------------------------------------

    private static void cognition(Db db)
    {
        add("fractal_reason",
                (a, c) -> lenient(db.call(sql("fractal_reason", 2), a.str("query"), a.str("context", "{}"))));
        add("fractal_embed", (a, c) -> {
            final Object v = db.call(sql("fractal_embed", 1), a.str("input"));
            if (!(v instanceof byte[])) {
                throw new Support.ToolError(Support.ErrorClass.SERVER, "fractal_embed did not return a BLOB");
            }
            return Vectors.numbers((byte[]) v);
        });
        add("fractal_text_to_sql", (a, c) -> {
            final String tables = a.has("table_names") ? a.strings("table_names") : null;
            return lenient(db.call(sql("fractal_text_to_sql", 2), a.str("question"), tables));
        });
        add("fractal_schema_context", (a, c) -> lenient(db.call("SELECT fractal_schema_context()")));
    }

    // -- agency ----------------------------------------------------------------

    private static Object agent(Db db, String name, Object... binds)
    {
        return strict(db.call(sql(name, binds.length), binds));
    }

    private static Double seedOrNull(Args a)
    {
        return a.has("seed") ? (double) a.number("seed") : null;
    }

    private static void agency(Db db)
    {
        add("fractal_agent_anomaly_triage", (a, c) -> agent(db, "fractal_agent_anomaly_triage", a.str("log_table"),
                a.str("metric_col"), a.str("time_col"), a.str("filter_col"), a.str("filter_val"),
                a.small("baseline_window", 32)));
        add("fractal_agent_regime_triage", (a, c) -> agent(db, "fractal_agent_regime_triage", a.vector("series"),
                a.small("win", 64), a.real("drift_threshold", 0.5), a.str("context", "{}")));
        add("fractal_agent_track_anomaly", (a, c) -> agent(db, "fractal_agent_track_anomaly", a.str("track_table"),
                a.str("emb_col"), a.vector("baseline_vec"), a.vector("current_vec"), a.vector("heading_series"),
                a.small("k", 5), a.str("id_col", "id")));
        add("fractal_agent_detour_classify", (a, c) -> agent(db, "fractal_agent_detour_classify",
                a.str("vehicle_table"), a.str("emb_col"), a.vector("baseline_vec"), a.vector("current_vec"),
                a.vector("gps_trace"), a.small("k", 5), a.str("id_col", "id"), a.small("boxcount_dim", 2)));
        add("fractal_agent_network_coverage_alert", (a, c) -> agent(db, "fractal_agent_network_coverage_alert",
                a.vector("point_cloud"), a.vector("drift_series"), a.small("boxcount_dim", 2), a.small("drift_win", 48),
                a.real("drift_threshold", 0.5), a.str("context", "{}")));
        add("fractal_agent_allocate", (a, c) -> agent(db, "fractal_agent_allocate", a.vector("mu"), a.vector("cov"),
                a.number("cardinality"), a.optional("context")));
        add("fractal_agent_rebalance_sibling", (a, c) -> agent(db, "fractal_agent_rebalance_sibling", a.vector("mu"),
                a.vector("cov"), a.number("cardinality"), a.str("alloc_table"), a.str("alloc_emb_col"),
                a.vector("baseline_vec"), seedOrNull(a), a.small("k", 5), a.str("id_col", "id"), a.str("context", "{}")));
        add("fractal_agent_diverse_portfolios", (a, c) -> agent(db, "fractal_agent_diverse_portfolios",
                a.vector("mu"), a.vector("cov"), a.number("cardinality"), a.small("n_restarts", 8),
                a.real("overlap_threshold", 0.15), a.real("quality_frac", 0.90), seedOrNull(a), a.str("context", "{}"),
                a.str("objective_mode", "sharpe")));
        add("fractal_agent_route_task", (a, c) -> agent(db, "fractal_agent_route_task", a.vector("task_emb"),
                a.str("cap_table"), a.str("cap_emb_col"), a.str("cap_id_col"), a.number("budget"),
                a.small("cost_per_route", 150)));
        add("fractal_agent_schedule_workload", (a, c) -> agent(db, "fractal_agent_schedule_workload",
                a.vector("task_vec"), a.str("node_table"), a.str("node_emb_col"), a.str("node_id_col"),
                a.small("iterations", 30), a.small("population", 50), a.small("k", 5), a.str("context", "{}")));
        add("fractal_agent_outlier_intercept", (a, c) -> agent(db, "fractal_agent_outlier_intercept",
                a.vector("state_vec"), a.str("history_table"), a.str("emb_col"), a.real("threshold"),
                a.str("metric", "cosine")));
        add("fractal_agent_patient_deterioration_triage", (a, c) -> {
            final String cohort = a.has("cohort_doc_ids") ? a.integers("cohort_doc_ids") : null;
            return agent(db, "fractal_agent_patient_deterioration_triage", a.str("patient_table"), a.str("vec_col"),
                    a.vector("query_vec"), a.vector("baseline_vec"), a.vector("current_vec"), cohort, a.small("k", 5),
                    a.str("id_col", "id"));
        });
        add("fractal_agent_data_analyst", (a, c) -> {
            final String tables = a.has("table_names") ? a.strings("table_names") : null;
            if (a.flag("auto_execute", false)) {
                return agent(db, "fractal_agent_data_analyst", a.str("question"), tables, a.small("max_retries", 2),
                        a.str("context", "{}"), 1L);
            }
            // Without the flag the statement is only written and checked.
            final Object r = agent(db, "fractal_sql_agent", a.str("question"), tables, a.small("max_retries", 2), 0L);
            if (r instanceof Json.Obj) {
                ((Json.Obj) r).with("auto_execute", false).with("analysis", null);
            }
            return r;
        });
        add("fractal_agent_recall_hybrid", (a, c) -> agent(db, "fractal_agent_recall_hybrid", a.str("mem_table"),
                a.str("vec_col"), a.vector("query_vec"), a.optional("filter_col"), a.optional("filter_val"),
                a.small("k", 5), a.str("id_col", "id"), a.optional("content_col")));
        add("fractal_agent_recommend_diverse", (a, c) -> agent(db, "fractal_agent_recommend_diverse",
                a.str("catalog_table"), a.str("emb_col"), a.vector("query_vec"), a.small("k", 10),
                a.str("id_col", "id")));
        add("fractal_agent_feedback_audit", (a, c) -> agent(db, "fractal_agent_feedback_audit",
                a.str("catalog_table"), a.str("emb_col"), a.vector("query_vec"), a.str("warmup_table"),
                a.str("warmup_vec_col"), a.small("warmup_count", 8), a.small("k", 3)));
        add("fractal_search_agent", (a, c) -> agent(db, "fractal_search_agent", a.str("query"), a.str("table_name"),
                a.str("vector_col"), a.small("pop_size", 50), a.small("iterations", 15), a.str("meta_filter", "")));
        add("fractal_rag_agent", (a, c) -> agent(db, "fractal_rag_agent", a.str("query"), a.str("table_name"),
                a.str("vector_col"), a.str("meta_filter", "{}")));
        add("fractal_sql_agent", (a, c) -> {
            final String tables = a.has("table_names") ? a.strings("table_names") : null;
            return agent(db, "fractal_sql_agent", a.str("question"), tables, a.small("max_retries", 2),
                    a.flag("auto_execute", false) ? 1L : 0L);
        });
        add("fractal_agent_plan_explore", (a, c) -> agent(db, "fractal_agent_plan_explore", a.str("initial_state"),
                a.str("strategy_table"), a.str("vector_col"), a.number("max_branches")));
        add("fractal_agent_trajectory_predict", (a, c) -> agent(db, "fractal_agent_trajectory_predict",
                a.str("table_name"), a.str("vector_col"), a.number("baseline_id"), a.number("forecast_steps")));
        add("fractal_agent_detect_loop", (a, c) -> agent(db, "fractal_agent_detect_loop", a.str("agent_id"),
                a.vector("state_log"), a.number("dim"), a.small("n_bits", 64), a.real("seed", 42.0),
                a.small("hamming_threshold", 0)));
    }

    // -- analytics -------------------------------------------------------------

    private static double optimizeSeed(Args a)
    {
        return a.has("seed") ? (double) a.number("seed") : 0.0;
    }

    private static void analytics(Db db)
    {
        add("fractal_dimension_dfa", (a, c) -> wrapped(db.call(sql("fractal_dimension_dfa", 1), a.vector("series"))));
        add("fractal_dimension_boxcount", (a, c) -> wrapped(db.call(sql("fractal_dimension_boxcount", 2),
                a.vector("points"), a.number("dim"))));
        add("fractal_dimension_drift", (a, c) -> strict(db.call(sql("fractal_dimension_drift", 2),
                a.vector("series"), a.small("win", 48))));
        add("fractal_change_point_detect", (a, c) -> strict(db.call(sql("fractal_change_point_detect", 4),
                a.vector("series"), a.number("window"), a.real("threshold", 2.0), a.small("max_points", 16))));
        add("fractal_chunk_text", (a, c) -> strict(db.call(sql("fractal_chunk_text", 4), a.str("text"),
                a.number("size"), a.number("overlap"), a.str("mode", "paragraph"))));
        add("fractal_periodogram", (a, c) -> strict(db.call(sql("fractal_periodogram", 2), a.vector("series"),
                a.small("max_peaks", 8))));
        add("fractal_spectrogram_entropy", (a, c) -> Json.obj().with("entropy", strict(db.call(
                sql("fractal_spectrogram_entropy", 4), a.vector("series"), a.small("window", 64), a.small("hop", 32),
                a.small("max_frames", 4096)))));
        add("fractal_tda_persistence_diagram", (a, c) -> strict(db.call(sql("fractal_tda_persistence_diagram", 5),
                a.vector("points"), a.number("dim"), a.small("max_dim", 0), a.real("max_thresh"),
                a.small("max_h0_bars", 64))));
        add("fractal_state_fingerprint", (a, c) -> blobText(db, "fractal_state_fingerprint", a.vector("vector"),
                a.small("n_bits", 128), a.real("seed", 0.0)));
        add("fractal_cycle_detect", (a, c) -> strict(db.call(sql("fractal_cycle_detect", 3),
                a.strings("fingerprints"), a.number("n_bits"), a.small("hamming_threshold", 0))));
        add("fractal_vector_lp_distance", (a, c) -> wrapped(db.call(sql("fractal_vector_lp_distance", 3),
                a.vector("a"), a.vector("b"), a.real("p"))));
        add("fractal_vector_quantize_int8", (a, c) -> strict(db.call(sql("fractal_vector_quantize_int8", 1),
                a.vector("vector"))));
        add("fractal_vector_quantize_binary", (a, c) -> blobText(db, "fractal_vector_quantize_binary", a.vector("vector")));
        add("fractal_vector_hamming_distance", (a, c) -> wrapped(db.call(sql("fractal_vector_hamming_distance", 2),
                Vectors.bytes(a.str("a"), "a"), Vectors.bytes(a.str("b"), "b"))));
        add("fractal_vector", (a, c) -> strict(db.call(sql("fractal_vector", 1), a.number("dim"))));
        add("fractal_vector_from_text", (a, c) -> strict(db.call(sql("fractal_vector_from_text", 1), a.str("vector"))));
        add("fractal_vector_to_json", (a, c) -> strict(db.call(sql("fractal_vector_to_json", 1), a.vector("vector"))));
        for (String name : new String[] {"fractal_vector_dims", "fractal_vector_norm"}) {
            add(name, (a, c) -> wrapped(db.call(sql(name, 1), a.vector("v"))));
        }
        add("fractal_vector_normalize", (a, c) -> strict(db.call(sql("fractal_vector_normalize", 1), a.vector("v"))));
        for (String name : new String[] {"fractal_vector_add", "fractal_vector_sub"}) {
            add(name, (a, c) -> strict(db.call(sql(name, 2), a.vector("a"), a.vector("b"))));
        }
        for (String name : new String[] {"fractal_vector_l2_distance", "fractal_vector_l2_squared",
            "fractal_vector_cosine_distance", "fractal_vector_cosine_similarity",
            "fractal_vector_negative_inner_product"}) {
            add(name, (a, c) -> wrapped(db.call(sql(name, 2), a.vector("a"), a.vector("b"))));
        }
        add("fractal_vector_scale", (a, c) -> strict(db.call(sql("fractal_vector_scale", 2), a.vector("v"), a.real("s"))));
        add("fractal_vascular_network", (a, c) -> strict(db.call(sql("fractal_vascular_network", 3),
                a.vector("node_coords"), a.vector("edges"), a.vector("arc_length"))));
        add("fractal_cortical_folding", (a, c) -> strict(db.call(sql("fractal_cortical_folding", 2),
                a.vector("vertices"), a.vector("faces"))));
        add("fractal_nerve_plexus_metric", (a, c) -> strict(db.call(sql("fractal_nerve_plexus_metric", 3),
                a.vector("node_coords"), a.number("dim"), a.vector("edges"))));
        add("fractal_morphological_complexity", (a, c) -> strict(db.call(sql("fractal_morphological_complexity", 2),
                a.vector("points"), a.number("dim"))));
        add("fractal_optimize_subset", (a, c) -> strict(db.call(sql("fractal_optimize_subset", 6),
                a.vector("item_values"), a.vector("upper_bounds"), a.number("k"),
                a.has("prev_weights") ? a.vector("prev_weights") : null, a.real("turnover_penalty", 0.0),
                optimizeSeed(a))));
        add("fractal_store_morphology", (a, c) -> {
            final Object raw = db.call(sql("fractal_store_morphology", 2), a.number("doc_id"), a.vector("feature_array"));
            return "ok".equals(raw) ? Json.obj().with("status", "ok") : lenient(raw);
        });
        add("fractal_mine_topology_negatives", (a, c) -> strict(db.call(sql("fractal_mine_topology_negatives", 2),
                a.vector("surrogate_vector"), a.has("k") ? a.number("k") : 10L)));
        add("fractal_optimize_portfolio", (a, c) -> strict(db.call(sql("fractal_optimize_portfolio", 6),
                a.vector("mu"), a.vector("cov"), a.number("k"), optimizeSeed(a), a.flag("use_obl", false) ? 1L : 0L,
                a.str("diffusion_mode", "gaussian"))));
        add("fractal_optimize_portfolio_multimodal", (a, c) -> strict(db.call(
                sql("fractal_optimize_portfolio_multimodal", 9), a.vector("mu"), a.vector("cov"), a.number("k"),
                a.small("n_restarts", 8), a.real("overlap_threshold", 0.15), a.real("quality_frac", 0.90),
                optimizeSeed(a), a.flag("use_obl", false) ? 1L : 0L, a.str("diffusion_mode", "gaussian"))));
        add("fractal_optimize_portfolio_multimodal_pareto", (a, c) -> strict(db.call(
                sql("fractal_optimize_portfolio_multimodal_pareto", 8), a.vector("mu"), a.vector("cov"), a.number("k"),
                a.small("n_restarts", 8), a.small("max_front", 8), optimizeSeed(a),
                a.flag("use_obl", false) ? 1L : 0L, a.str("diffusion_mode", "gaussian"))));
    }

    private static String blobText(Db db, String function, Object... binds)
    {
        final Object v = db.call(sql(function, binds.length), binds);
        if (!(v instanceof byte[])) {
            throw new Support.ToolError(Support.ErrorClass.SERVER, function + " did not return a BLOB");
        }
        return Support.hex((byte[]) v);
    }

    // -- enterprise -------------------------------------------------------------

    private static void enterprise(Db db)
    {
        for (String name : new String[] {"fractal_ledger_flush", "fractal_ledger_load", "fractal_ledger_compact",
            "fractal_ledger_reset_soft", "fractal_ledger_reset_hard"}) {
            add(name, (a, c) -> lenient(db.call(sql(name, 0))));
        }
        add("fractal_ledger_verify", (a, c) -> strict(db.call(sql("fractal_ledger_verify", 1), a.small("kind", 1))));
        for (String name : new String[] {"fractal_ledger_truth_count", "fractal_ledger_shadow_count"}) {
            add(name, (a, c) -> Json.obj().with("count", scalar(db.call(sql(name, 0)))));
        }
        add("fractal_audit_unpack",
                (a, c) -> strict(db.call(sql("fractal_audit_unpack", 1), Vectors.bytes(a.str("blob"), "blob"))));
        add("fractal_audit_log", (a, c) -> {
            db.call(sql("fractal_set_actor", 1), c);
            return lenient(db.call(sql("fractal_audit_log", 2), a.str("entry_type"), a.str("payload")));
        });
    }

    // -- vectorizer --------------------------------------------------------------

    private static void vectorizer(Db db)
    {
        add("fractal_vectorizer_create", (a, c) -> {
            final Json.Obj options = a.object("options").with("id_col", a.str("id_col", "id"));
            return lenient(db.call(sql("fractal_vectorizer_create", 4), a.str("source_table"), a.str("text_col"),
                    a.str("embedding_col"), Json.dump(options)));
        });
        for (String name : new String[] {"fractal_vectorizer_pause", "fractal_vectorizer_resume",
            "fractal_vectorizer_drop"}) {
            add(name, (a, c) -> lenient(db.call(sql(name, 1), a.number("id"))));
        }
        add("fractal_vectorizer_process_queue", (a, c) -> lenient(db.call(sql("fractal_vectorizer_process_queue", 2),
                a.small("batch_size", 100), a.small("stale_after", 600))));
        add("fractal_vectorizer_status", (a, c) -> lenient(db.call("SELECT fractal_vectorizer_list()")));
    }

    // -- index ----------------------------------------------------------------------

    private static void index(Db db)
    {
        for (String name : new String[] {"fractal_index_create", "fractal_index_ensure"}) {
            add(name, (a, c) -> lenient(db.call(sql(name, 3), a.str("table"), a.str("column"),
                    Json.dump(a.object("options")))));
        }
        add("fractal_index_rebuild", (a, c) -> lenient(db.call(sql("fractal_index_rebuild", 2), a.str("name"),
                Json.dump(a.object("options")))));
        for (String name : new String[] {"fractal_index_drop", "fractal_index_refresh", "fractal_index_info"}) {
            add(name, (a, c) -> lenient(db.call(sql(name, 1), a.str("name"))));
        }
        add("fractal_index_list", (a, c) -> lenient(db.call("SELECT fractal_index_list()")));
        add("fractal_index_candidates", (a, c) -> lenient(db.call(sql("fractal_index_candidates", 4), a.str("table"),
                a.str("column"), a.vector("query"), Json.dump(a.object("options")))));
        add("fractal_search", (a, c) -> lenient(db.call(sql("fractal_search", 5), a.str("table"), a.str("column"),
                a.vector("query"), a.small("k", 10), Json.dump(a.object("options")))));
    }

    // -- admin ------------------------------------------------------------------------

    private static String configValue(Db db, String key)
    {
        final Object v = db.call(sql("fractal_config_get", 1), key);
        return v instanceof String ? (String) v : "null";
    }

    private static void refuseConfigWrite(Db db, String key, String clientKey)
    {
        final String current = redacted(key, configValue(db, key));
        final String mode = Support.configWritesMode();
        Support.event("config_write_refused", Json.obj().with("key", key).with("mode", mode)
                .with("client", Support.clientTag(clientKey)));
        throw Support.schema("config write refused: '" + key + "' may not be written through this tool while "
                + "FSQL_MCP_CONFIG_WRITES=" + mode + ". The safe set is the chat model name (reasoning_model), the "
                + "embedding model name (embed_model) and the think mode (think); the endpoint URLs, the plaintext flag, "
                + "the plugin path, the token and the enterprise keys are not in it. '" + key + "' is currently set to '"
                + current + "'. Set it in the server's own configuration -- the bootstrap snippet "
                + "(FRACTALSQL_BOOTSTRAP_SQL) or the engine's configuration file -- instead of through this tool, or run "
                + "the server with FSQL_MCP_CONFIG_WRITES=all if you really want this tool to write it.");
    }

    private static void adminWarning()
    {
        if (!ADMIN_WARNED.getAndSet(true)) {
            Support.event("admin_tool_class_warning", Json.obj().with("level", "info").with("note",
                    "admin/config tools are running on the same connection as ordinary tool traffic; the docs recommend "
                            + "a separately-scoped account/connection for admin tools in production (Druid's authorizer "
                            + "bounds what each identity may do)"));
        }
    }

    private static void admin(Db db)
    {
        add("fractal_version", (a, c) -> Json.obj().with("version", scalar(db.call("SELECT fractal_version()")))
                .with("edition", scalar(db.call("SELECT fractal_edition()"))));
        add("fractal_config_set", (a, c) -> {
            adminWarning();
            final String key = a.str("key");
            if (enterpriseKey(key) && !a.flag("allow_secrets", false)) {
                throw Support.schema("'" + key + "' changes the enterprise tier's library/signature/key posture: pass "
                        + "allow_secrets=true to make the operator's explicit intent explicit; a client UI prompts a "
                        + "human first for these destructive changes");
            }
            if (!CONFIG_KEYS.contains(key)) {
                throw Support.schema("unknown config key '" + key + "': fractal_config_set accepts the documented "
                        + "per-connection keys (reasoning_plugin, reasoning_url, reasoning_model, "
                        + "reasoning_allow_plaintext, embed_url, embed_model, think, think_provider, think_native_url, "
                        + "think_num_ctx, t2s_max_attempts, t2s_allowed_statements, t2s_use_review, enterprise_lib, "
                        + "enterprise_ledger_key, enterprise_require_signature); the fractalsql.-prefixed spelling is "
                        + "accepted by the engine too");
            }
            if (!Support.configWriteAllowed(key)) {
                refuseConfigWrite(db, key, c);
            }
            final String before = configValue(db, key);
            final String after = a.str("value");
            final Object result = db.call(sql("fractal_config_set", 2), key, after);
            Support.configChange(key, redacted(key, before), redacted(key, after));
            return Json.obj().with("key", key).with("old", secretKey(key) ? SECRET : before).with("new", after)
                    .with("scope", SCOPE).with("result", lenient(result));
        });
        add("fractal_config_get", (a, c) -> {
            final String key = a.str("key");
            if (secretKey(key)) {
                throw Support.schema("'" + key + "' is a secret and is never read back through any MCP tool or "
                        + "resource; check the bootstrap snippet that set it instead");
            }
            return Json.obj().with("key", key).with("value", scalar(db.call(sql("fractal_config_get", 1), key)))
                    .with("scope", "per-connection (THIS MCP session's dedicated connection)");
        });
        add("fractal_config_keys",
                (a, c) -> Json.obj().with("keys", strict(db.call("SELECT fractal_config_keys()"))));
        add("fractal_configure_reasoning", (a, c) -> {
            adminWarning();
            final String[][] fields = {{"provider_url", "reasoning_url"}, {"embed_url", "embed_url"},
                {"model", "reasoning_model"}, {"embed_model", "embed_model"},
                {"allow_plaintext", "reasoning_allow_plaintext"}, {"think_mode", "think"}};
            final Map<String, String> pending = new LinkedHashMap<>();
            for (String[] f : fields) {
                if (a.has(f[0])) {
                    pending.put(f[1], f[0].equals("allow_plaintext") ? (a.flag(f[0], false) ? "on" : "off") : a.str(f[0]));
                }
            }
            if (pending.isEmpty()) {
                throw Support.schema("nothing to set: pass at least one of provider_url, embed_url, model, embed_model, "
                        + "allow_plaintext, think_mode");
            }
            for (String key : pending.keySet()) {
                if (!Support.configWriteAllowed(key)) {
                    refuseConfigWrite(db, key, c);
                }
            }
            final Json.Obj applied = Json.obj();
            pending.forEach((key, value) -> {
                final String before = configValue(db, key);
                db.call(sql("fractal_config_set", 2), key, value);
                Support.configChange(key, redacted(key, before), redacted(key, value));
                applied.with(key, Json.obj().with("old", before).with("new", value));
            });
            return Json.obj().with("applied", applied).with("scope", SCOPE).with("note",
                    "this tool never touches the reasoning provider token (reasoning_token) or any enterprise key: the "
                            + "token lives in your bootstrap snippet, and enterprise-tier config is an operator action.");
        });
    }
}
