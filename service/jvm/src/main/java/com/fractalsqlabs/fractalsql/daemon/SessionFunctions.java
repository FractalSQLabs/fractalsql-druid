/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import static com.fractalsqlabs.fractalsql.daemon.CFormat.f10;
import static com.fractalsqlabs.fractalsql.daemon.Udf.INT;
import static com.fractalsqlabs.fractalsql.daemon.Udf.STRING;

import com.fractalsqlabs.fractalsql.core.CoreContext;
import com.fractalsqlabs.fractalsql.core.Engagement;
import com.fractalsqlabs.fractalsql.core.diversify.DiversifyParams;

import java.nio.charset.StandardCharsets;

/** The calls that act on a session's own context: diversity, feedback, and the session itself. */
final class SessionFunctions {

    private SessionFunctions() {}

    static void register(Functions f)
    {
        f.add("fractal_diversify_enable", st -> monitor(st, "fractal_diversify_enable", true));
        f.add("fractal_diversify_disable", st -> monitor(st, "fractal_diversify_disable", false));
        f.add("fractal_diversify_set_params", SessionFunctions::setParams);
        f.add("fractal_detect_collapse", SessionFunctions::detectCollapse);
        f.add("fractal_explain_result", SessionFunctions::explain);
        f.add("fractal_session_close", SessionFunctions::closeSession);
        f.add("fractal_agent_partial_fail", SessionFunctions::partialFail);
        f.add("fractal_feedback_report", SessionFunctions::feedback);
        f.add("fractal_isolate_background", SessionFunctions::isolate);
    }

    /** Work on a session's context. */
    @FunctionalInterface
    interface Work<T> {
        T on(CoreContext context) throws Udf.Failed;
    }

    /** Runs work on the session's context; fails while a search holds it. */
    static <T> T onSession(long session, Work<T> work) throws Udf.Failed
    {
        final CoreContext context = Sessions.acquire(session);
        if (context == null) {
            throw new Udf.Failed();
        }
        try {
            synchronized (context) {
                return work.on(context);
            }
        } finally {
            Sessions.release(session);
        }
    }

    private static Udf.Body monitor(Udf.Statement st, String function, boolean on) throws Udf.Refused
    {
        st.arguments(1, function + "(session_id)");
        st.kinds(INT);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final long session = row.integer(0);
            return onSession(session, context -> {
                if (on) {
                    context.diversifyEnable();
                } else {
                    context.diversifyDisable();
                }
                Sessions.setDiversify(session, on);
                return Udf.Value.integer(0);
            });
        };
    }

    /** A whole number parameter; a negative one leaves the current value, which is passed back unchanged. */
    private static long whole(ParamsJson params, String key, long current)
    {
        if (!params.has(key)) {
            return current;
        }
        final int v = params.intValue(key, (int) current);
        return v >= 0 ? v : current;
    }

    private static Udf.Body setParams(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_diversify_set_params(session_id, params_json)");
        st.kinds(INT, STRING);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final ParamsJson params = ParamsJson.of(row.bytes(1));
            return onSession(row.integer(0), context -> {
                final DiversifyParams p = context.diversifyParams();
                context.diversifySetParams(new DiversifyParams(
                        whole(params, "window_n", p.windowN()),
                        params.doubleValue("stall_threshold", p.stallThreshold()),
                        params.doubleValue("repulsion_sigma", p.repulsionSigma()),
                        params.doubleValue("repulsion_weight", p.repulsionWeight()),
                        whole(params, "max_shadows_considered", p.maxShadowsConsidered()),
                        whole(params, "tail_buffer_cap", p.tailBufferCap())));
                return Udf.Value.integer(0);
            });
        };
    }

    private static Udf.Body detectCollapse(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_detect_collapse(session_id)");
        st.kinds(INT);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            return onSession(row.integer(0), context -> {
                final double dq = context.diversifyCurrentDq();
                return Double.isNaN(dq) ? Udf.Value.NULL : Udf.Value.real(dq);
            });
        };
    }

    private static String orNull(double v)
    {
        return Double.isNaN(v) ? "null" : f10(v);
    }

    private static Udf.Body explain(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_explain_result(session_id)");
        st.kinds(INT);
        st.document();
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final long session = row.integer(0);
            return onSession(session, context -> Udf.Value.of("{\"dq\":" + orNull(context.diversifyCurrentDq())
                    + ",\"diversify_enabled\":" + Sessions.diversify(session) + ",\"overhead_p99_us\":"
                    + orNull(context.diversifyOverheadP99Micros()) + "}"));
        };
    }

    private static Udf.Body closeSession(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_session_close(session_id)");
        st.kinds(INT);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            Sessions.close(row.integer(0));
            return Udf.Value.integer(0);
        };
    }

    /** Whether the bytes are this word, in either case. */
    private static boolean word(byte[] value, String word)
    {
        return value.length == word.length()
                && new String(value, StandardCharsets.ISO_8859_1).equalsIgnoreCase(word);
    }

    private static Udf.Body partialFail(Udf.Statement st) throws Udf.Refused
    {
        final String refusal = "fractal_agent_partial_fail(session_id, mode): mode must be 'on' or 'off'";
        st.arguments(2, "fractal_agent_partial_fail(session_id, mode)");
        st.kinds(INT, STRING);
        final byte[] mode = st.constant(1);
        if (mode != null && !word(mode, "on") && !word(mode, "off")) {
            throw new Udf.Refused(refusal);
        }
        st.maybeNull = true;
        st.maxLength = 4;
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            final boolean on = word(row.bytes(1), "on");
            if (!on && !word(row.bytes(1), "off")) {
                throw new Udf.Failed(refusal);
            }
            Sessions.setPartialFail(row.integer(0), on);
            return Udf.Value.of(on ? "on" : "off");
        };
    }

    private static Udf.Value report(long session, long handle, Engagement kind, long dwellMillis) throws Udf.Failed
    {
        return onSession(session, context -> {
            context.feedbackReport(handle, kind, dwellMillis);
            return Udf.Value.integer(0);
        });
    }

    private static Udf.Body feedback(Udf.Statement st) throws Udf.Refused
    {
        if (st.count != 3 && st.count != 4) {
            throw new Udf.Refused("fractal_feedback_report(session_id, result_handle, kind [, dwell_ms]): "
                    + "expected 3 or 4 arguments, got " + st.count);
        }
        st.kinds(INT, INT, STRING, INT);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0) || row.isNull(1) || row.isNull(2)) {
                return Udf.Value.NULL;
            }
            final long handle = row.integer(1);
            if (handle < 0) {
                throw new Udf.Failed();
            }
            Engagement kind = null;
            for (Engagement e : Engagement.values()) {
                if (word(row.bytes(2), e.name())) {
                    kind = e;
                }
            }
            if (kind == null) {
                throw new Udf.Failed();
            }
            // The engine takes the dwell time as an unsigned 32 bit number.
            final long dwell = row.count() == 4 && !row.isNull(3) ? Math.max(0, row.integer(3)) & 0xffffffffL : 0;
            return report(row.integer(0), handle, kind, dwell);
        };
    }

    private static Udf.Body isolate(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_isolate_background(session_id, result_handle)");
        st.kinds(INT, INT);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            final long handle = row.integer(1);
            if (handle < 0) {
                throw new Udf.Failed();
            }
            return report(row.integer(0), handle, Engagement.NEGATIVE, 0);
        };
    }
}
