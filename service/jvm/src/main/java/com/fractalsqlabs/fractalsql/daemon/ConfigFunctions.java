/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import static com.fractalsqlabs.fractalsql.daemon.Udf.INT;
import static com.fractalsqlabs.fractalsql.daemon.Udf.STRING;

import java.nio.charset.StandardCharsets;

/** The SQL face of the per-session configuration. */
final class ConfigFunctions {

    private static final int NAME_CAPACITY = 256;

    private ConfigFunctions() {}

    static void register(Functions f)
    {
        f.add("fractal_config_set", ConfigFunctions::set);
        f.add("fractal_config_get", ConfigFunctions::get);
        f.add("fractal_config_reset", ConfigFunctions::reset);
        f.add("fractal_config_list", ConfigFunctions::list);
        f.add("fractal_config_keys", ConfigFunctions::keys);
    }

    /** fractal_config_set(name, value, session_id): "ok", or why not. A refusal is an answer, not a failure. */
    private static Udf.Body set(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(3, "fractal_config_set(name, value, session_id)");
        st.kinds(STRING, STRING, INT);
        st.document();
        return row -> {
            if (row.isNull(0) || row.isNull(1) || row.isNull(2)) {
                return Udf.Value.NULL;
            }
            if (row.bytes(0).length >= NAME_CAPACITY) {
                return Udf.Value.of("refused: the configuration key name is too long");
            }
            if (row.bytes(1).length >= PathRule.MAX_BYTES) {
                return Udf.Value.of("refused: the configuration value is too long (the limit is 8191 bytes)");
            }
            final String refused = ConfigOverlay.set(row.integer(2), row.octets(0), row.octets(1));
            return refused == null ? Udf.Value.of("ok")
                    : Udf.Value.of(refused.getBytes(StandardCharsets.ISO_8859_1));
        };
    }

    /** fractal_config_get(name, session_id): the value in force for the session. */
    private static Udf.Body get(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_config_get(name, session_id)");
        st.kinds(STRING, INT);
        st.document();
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            if (row.bytes(0).length >= NAME_CAPACITY) {
                // No key is that long, so this is an unknown key and not a failure.
                Log.warn("fractal_config_get: the key name is too long to be a known key");
                return Udf.Value.NULL;
            }
            final byte[] value = ConfigOverlay.effective(row.integer(1), row.octets(0));
            return value == null ? Udf.Value.NULL : Udf.Value.of(value);
        };
    }

    private static Udf.Body reset(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_config_reset(session_id)");
        st.kinds(INT);
        st.maybeNull = false;
        return row -> row.isNull(0) ? Udf.Value.NULL : Udf.Value.integer(ConfigOverlay.reset(row.integer(0)));
    }

    private static Udf.Body list(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_config_list(session_id)");
        st.kinds(INT);
        st.document();
        return row -> row.isNull(0) ? Udf.Value.NULL : Udf.Value.of(ConfigOverlay.json(row.integer(0)));
    }

    private static Udf.Body keys(Udf.Statement st) throws Udf.Refused
    {
        if (st.count != 0) {
            throw new Udf.Refused("fractal_config_keys(): expected 0 arguments, got " + st.count);
        }
        st.document();
        return row -> {
            final StringBuilder out = new StringBuilder("[");
            for (ConfigKeys k : ConfigKeys.values()) {
                if (out.length() > 1) {
                    out.append(',');
                }
                out.append("{\"name\":\"").append(k.key).append("\",\"type\":\"").append(k.type.label)
                        .append("\",\"session_overridable\":").append(k.session).append('}');
            }
            return Udf.Value.of(out.append(']').toString());
        };
    }
}
