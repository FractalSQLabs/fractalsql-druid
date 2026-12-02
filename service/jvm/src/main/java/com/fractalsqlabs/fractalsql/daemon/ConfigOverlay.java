/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.LinkedHashMap;

/**
 * Each session's own overrides of the tuning keys, on top of the daemon's
 * configuration. The table holds a limited number of sessions; when it is full
 * the one used longest ago gives up its overrides.
 *
 * <p>Values are kept as the bytes the session sent, one character each, so that
 * they read back unchanged.
 */
final class ConfigOverlay {

    private static final int MAX_SESSIONS = 256;

    /** Least recently used first. */
    private static final LinkedHashMap<Long, EnumMap<ConfigKeys, String>> SESSIONS = new LinkedHashMap<>();

    private ConfigOverlay() {}

    private static boolean isBoolean(String v)
    {
        return switch (v) {
            case "true", "on", "1", "yes", "false", "off", "0", "no", "" -> true;
            default -> false;
        };
    }

    /** The whole number a value spells, or null. */
    private static Long whole(String v)
    {
        if (v.isEmpty()) {
            return null;
        }
        final byte[] b = v.getBytes(StandardCharsets.ISO_8859_1);
        final Parse.Integer64 n = Parse.strtoll(b, 0, b.length);
        return n.end() == b.length && n.end() > 0 ? n.value() : null;
    }

    private static String refusal(ConfigKeys k, String value)
    {
        if (value.isEmpty()) {
            return null;
        }
        switch (k.type) {
            case PATH:
                return PathRule.refusal(decoded(value));
            case INT: {
                final Long n = whole(value);
                if (n == null) {
                    return "'" + k.key + "' expects an integer";
                }
                return n < k.min || n > k.max ? "'" + k.key + "' must be " + k.min + ".." + k.max : null;
            }
            case BOOL:
                return isBoolean(value) ? null : "'" + k.key + "' expects true/false/on/off/1/0";
            case ENUM:
                return value.equals("select") || value.equals("select_insert_update") ? null
                        : "'" + k.key + "' must be one of: select|select_insert_update";
            default:
                return value.length() >= PathRule.MAX_BYTES
                        ? "'" + k.key + "' is too long" : null;
        }
    }

    /**
     * Sets a session's override; an empty value removes it.
     *
     * @return null when done, else why it was refused
     */
    static synchronized String set(long session, String name, String value)
    {
        final ConfigKeys k = ConfigKeys.byName(name);
        if (k == null) {
            return "unknown configuration key '" + name + "'";
        }
        if (!k.session) {
            return "'" + k.key + "' is a daemon-wide setting and cannot be changed by a session; "
                    + "edit fractalsqld.conf and run `fsqlctl reload`";
        }
        final String refused = refusal(k, value);
        if (refused != null) {
            return refused;
        }
        EnumMap<ConfigKeys, String> values = SESSIONS.remove(session);
        if (values == null) {
            if (value.isEmpty()) {
                return null;
            }
            if (SESSIONS.size() >= MAX_SESSIONS) {
                final var oldest = SESSIONS.keySet().iterator();
                oldest.next();
                oldest.remove();
            }
            values = new EnumMap<>(ConfigKeys.class);
        }
        if (value.isEmpty()) {
            values.remove(k);
        } else {
            values.put(k, value);
        }
        SESSIONS.put(session, values);
        return null;
    }

    private static String decoded(String octets)
    {
        return new String(octets.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }

    /** The session's override of a key as text, or null. */
    static String lookup(long session, ConfigKeys key)
    {
        final String value = stored(session, key);
        return value == null ? null : decoded(value);
    }

    private static synchronized String stored(long session, ConfigKeys key)
    {
        final EnumMap<ConfigKeys, String> values = SESSIONS.get(session);
        final String value = values == null ? null : values.get(key);
        if (value != null) {
            SESSIONS.remove(session);
            SESSIONS.put(session, values);
        }
        return value;
    }

    /** The value in force for a session: its override, else the daemon's; null when unknown or unset. */
    static byte[] effective(long session, String name)
    {
        final ConfigKeys k = ConfigKeys.byName(name);
        if (k == null) {
            return null;
        }
        final String own = stored(session, k);
        final String daemon = Settings.current().value(k);
        if (k.secret) {
            // A session learns that a credential is configured, never what it is.
            return (own != null || daemon != null ? "<redacted>" : "<unset>").getBytes(StandardCharsets.US_ASCII);
        }
        if (own != null) {
            return own.getBytes(StandardCharsets.ISO_8859_1);
        }
        return daemon == null ? null : daemon.getBytes(StandardCharsets.UTF_8);
    }

    private static void quoted(StringBuilder out, String s)
    {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }

    /** The session's overrides as a JSON object. */
    static synchronized byte[] json(long session)
    {
        final EnumMap<ConfigKeys, String> values = SESSIONS.get(session);
        final StringBuilder out = new StringBuilder("{");
        if (values != null) {
            values.forEach((k, v) -> {
                if (out.length() > 1) {
                    out.append(',');
                }
                quoted(out, k.key);
                out.append(':');
                quoted(out, v);
            });
        }
        return out.append('}').toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Drops a session's overrides; returns how many there were. */
    static synchronized int reset(long session)
    {
        final EnumMap<ConfigKeys, String> values = SESSIONS.remove(session);
        return values == null ? 0 : values.size();
    }
}
