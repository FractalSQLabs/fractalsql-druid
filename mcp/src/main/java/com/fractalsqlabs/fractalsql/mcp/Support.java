/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.io.FileOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Errors, logging, the operator's switches and the concurrency limits. */
final class Support {

    private Support() {}

    // -- errors -------------------------------------------------------------

    enum ErrorClass {
        SCHEMA("schema"), ENGINE("engine"), CONNECTIVITY("connectivity"), CANCELLED("cancelled"), SERVER("server");

        final String label;

        ErrorClass(String label)
        {
            this.label = label;
        }
    }

    /** A failure a tool call reports to its client. */
    static final class ToolError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final ErrorClass kind;

        ToolError(ErrorClass kind, String message)
        {
            super(message, null, false, false);
            this.kind = kind;
        }

        Json.Obj clientPayload()
        {
            return Json.obj().with("error_class", kind.label).with("message", kind == ErrorClass.SERVER
                    ? "internal server error (server-side log carries the detail); retry later or alert the operator"
                    : getMessage());
        }
    }

    static ToolError schema(String message)
    {
        return new ToolError(ErrorClass.SCHEMA, message);
    }

    static ToolError connectivity(String message)
    {
        return new ToolError(ErrorClass.CONNECTIVITY, message);
    }

    private static boolean space(char c)
    {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    private static boolean word(char c)
    {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    /** Masks a password in a URI and the value after a key that names a secret. */
    static String sanitizeSecrets(String text)
    {
        if (text == null) {
            return "";
        }
        return maskKeyValue(maskUri(text));
    }

    private static String maskUri(String s)
    {
        final StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            if (s.startsWith("://", i) && out.length() > 0 && word(out.charAt(out.length() - 1))) {
                int j = i + 3;
                final int user = j;
                while (j < s.length() && s.charAt(j) != ':' && s.charAt(j) != '/' && s.charAt(j) != '@' && !space(s.charAt(j))) {
                    j++;
                }
                if (j > user && j < s.length() && s.charAt(j) == ':') {
                    int k = j + 1;
                    final int password = k;
                    while (k < s.length() && s.charAt(k) != '@' && !space(s.charAt(k))) {
                        k++;
                    }
                    if (k > password && k < s.length() && s.charAt(k) == '@') {
                        out.append(s, i, j + 1).append("***");
                        i = k;
                        continue;
                    }
                }
            }
            out.append(s.charAt(i++));
        }
        return out.toString();
    }

    private static boolean endsWith(StringBuilder s, int end, String suffix)
    {
        return end >= suffix.length() && s.substring(end - suffix.length(), end).equalsIgnoreCase(suffix);
    }

    private static String maskKeyValue(String s)
    {
        final StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            if (s.charAt(i) == '=') {
                int keyEnd = out.length();
                while (keyEnd > 0 && space(out.charAt(keyEnd - 1))) {
                    keyEnd--;
                }
                if (endsWith(out, keyEnd, "PASSWORD") || endsWith(out, keyEnd, "AUTH_TOKEN") || endsWith(out, keyEnd, "_KEY")) {
                    int j = i + 1;
                    while (j < s.length() && space(s.charAt(j))) {
                        j++;
                    }
                    int v = j;
                    while (v < s.length() && !space(s.charAt(v))) {
                        v++;
                    }
                    if (v > j) {
                        out.append(s, i, j).append("***");
                        i = v;
                        continue;
                    }
                }
            }
            out.append(s.charAt(i++));
        }
        return out.toString();
    }

    // -- digests --------------------------------------------------------------

    static byte[] sha256(byte[] data)
    {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("sha256 is unavailable", e);
        }
    }

    static String hex(byte[] bytes)
    {
        final StringBuilder b = new StringBuilder(bytes.length * 2);
        for (byte x : bytes) {
            b.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        }
        return b.toString();
    }

    static String sha256Hex(String s)
    {
        return hex(sha256(s.getBytes(StandardCharsets.UTF_8)));
    }

    /** The label a client appears under in the log: stable within the process, never the credential. */
    static String clientTag(String clientKey)
    {
        return clientKey == null || clientKey.isEmpty() ? "" : "c-" + sha256Hex(clientKey).substring(0, 8);
    }

    // -- logging ----------------------------------------------------------------

    private static final FileOutputStream ERR = new FileOutputStream(FileDescriptor.err);
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static volatile boolean debug;

    private static volatile boolean silent;

    /** Drops every line, for a run that calls the server in a loop. */
    static void quiet()
    {
        silent = true;
    }

    static void logLevel(boolean verbose)
    {
        debug = verbose;
    }

    /** One plain line on standard error. */
    static void warn(String line)
    {
        if (silent) {
            return;
        }
        final byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (ERR) {
            try {
                ERR.write(bytes);
            } catch (IOException e) {
                // nowhere left to say it
            }
        }
    }

    private static void emit(Json.Obj extra)
    {
        final Json.Obj line = Json.obj().with("ts", TIME.format(Instant.now()));
        line.putAll(extra);
        warn(Json.dump(line));
    }

    static void event(String name, Json.Obj fields)
    {
        final Json.Obj line = Json.obj().with("event", name);
        if (fields != null) {
            line.putAll(fields);
        }
        emit(line);
    }

    static void exceptionDetail(String where, String sanitized)
    {
        emit(Json.obj().with("event", "exception").with("where", where).with("detail", sanitized).with("level", "error"));
    }

    static void configChange(String key, String oldValue, String newValue)
    {
        emit(Json.obj().with("event", "config_change").with("key", key).with("old", oldValue).with("new", newValue));
    }

    static void toolCall(String tool, Object args, double ms, String errorClass, String clientKey, String era)
    {
        final Json.Obj line = Json.obj().with("event", "tool_call").with("tool", tool).with("latency_ms", ms);
        if (!clientKey.isEmpty()) {
            line.with("client", clientTag(clientKey));
        }
        if (!era.isEmpty()) {
            line.with("era", era);
        }
        if (errorClass != null) {
            line.with("error_class", errorClass);
        }
        if (debug || "schema".equals(errorClass)) {
            line.with("args", redactAndCap(args, 0));
        }
        emit(line);
    }

    private static String digest8(String s)
    {
        return sha256Hex(s).substring(0, 8);
    }

    /** Arguments as they may be logged: secrets masked, arrays and long strings summarised. */
    static Object redactAndCap(Object v, int depth)
    {
        if (v instanceof Json.Obj) {
            if (depth >= 2) {
                return "<object>";
            }
            final Json.Obj out = Json.obj();
            for (Map.Entry<String, Object> e : ((Json.Obj) v).entrySet()) {
                final String key = e.getKey().toLowerCase(Locale.ROOT);
                final boolean secret = key.contains("token") || key.contains("password") || key.contains("key")
                        || key.contains("secret");
                out.put(e.getKey(), secret ? "***" : redactAndCap(e.getValue(), depth + 1));
            }
            return out;
        }
        if (v instanceof Json.Arr) {
            return "<array len=" + ((Json.Arr) v).size() + " sha256_8=" + digest8(Json.dump(v)) + ">";
        }
        if (v instanceof String) {
            final String s = (String) v;
            final int length = s.getBytes(StandardCharsets.UTF_8).length;
            if (length > 256) {
                return "<str len=" + length + " sha256_8=" + digest8(s) + ">";
            }
        }
        return v;
    }

    // -- the operator's switches ---------------------------------------------

    static String env(String name, String otherwise)
    {
        final String v = System.getenv(name);
        return v == null || v.isEmpty() ? otherwise : v;
    }

    static boolean truthy(String v)
    {
        final String s = v.toLowerCase(Locale.ROOT);
        return s.equals("true") || s.equals("1") || s.equals("on") || s.equals("yes");
    }

    static boolean envBool(String name, boolean otherwise)
    {
        final String v = env(name, "");
        return v.isEmpty() ? otherwise : truthy(v);
    }

    /** A switch as the policy settings read it: surrounding spaces and case ignored. */
    static String policy(String name)
    {
        return env(name, "").replaceAll("^[ \\t]+|[ \\t]+$", "").toLowerCase(Locale.ROOT);
    }

    static String configWritesMode()
    {
        switch (policy("FSQL_MCP_CONFIG_WRITES")) {
            case "off", "0", "false", "no":
                return "off";
            case "all", "on", "1", "true", "yes":
                return "all";
            default:
                return "safe";
        }
    }

    static boolean configWriteAllowed(String key)
    {
        switch (configWritesMode()) {
            case "off":
                return false;
            case "all":
                return true;
            default:
                return key.equals("reasoning_model") || key.equals("embed_model") || key.equals("think");
        }
    }

    static boolean autoExecuteAllowed()
    {
        return truthy(policy("FSQL_MCP_ALLOW_AUTO_EXECUTE"));
    }

    static boolean modernEraOnly()
    {
        return policy("FSQL_MCP_PROTOCOL_ERA").equals("modern");
    }

    // -- concurrency ------------------------------------------------------------

    static final class Limits {
        final Semaphore cheap;
        final Semaphore expensive;
        private final int perClient;
        private final int maxWaitMs;
        private final Map<String, Integer> clients = new HashMap<>();

        Limits(int cheapLimit, int expensiveLimit, int expensivePerClient, int maxQueueWaitMs)
        {
            cheap = new Semaphore(cheapLimit, true);
            expensive = new Semaphore(expensiveLimit, true);
            perClient = expensivePerClient;
            maxWaitMs = maxQueueWaitMs;
        }

        /** Takes a slot; the returned action gives it back. */
        Runnable acquire(boolean costly, String clientKey)
        {
            if (costly) {
                synchronized (clients) {
                    final int n = clients.getOrDefault(clientKey, 0);
                    if (n >= perClient) {
                        throw connectivity("server busy: per-client expensive-tier concurrency limit reached");
                    }
                    clients.put(clientKey, n + 1);
                }
            }
            final Semaphore slots = costly ? expensive : cheap;
            boolean taken = false;
            try {
                taken = slots.tryAcquire(maxWaitMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!taken) {
                if (costly) {
                    release(clientKey);
                }
                throw connectivity("server busy: concurrency limit reached");
            }
            return () -> {
                if (costly) {
                    release(clientKey);
                }
                slots.release();
            };
        }

        private void release(String clientKey)
        {
            synchronized (clients) {
                clients.computeIfPresent(clientKey, (k, n) -> n > 1 ? n - 1 : null);
            }
        }
    }
}
