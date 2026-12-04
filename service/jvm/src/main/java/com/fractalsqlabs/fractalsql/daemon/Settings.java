/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.util.Map;

/**
 * The provider, text-to-SQL and enterprise settings in force.
 *
 * <p>A key in {@code fractalsqld.conf} wins. A key that is not there falls back
 * to the daemon's own environment, and is unset when the environment says
 * nothing either, so removing a key and reloading takes its value out again.
 *
 * @param generation counts the times settings have been applied, so that a model
 *        provider created from earlier ones is replaced
 */
record Settings(
        String plugin,
        String url,
        String token,
        String model,
        boolean allowPlaintext,
        String embedUrl,
        String embedModel,
        String think,
        String thinkProvider,
        String nativeUrl,
        String numCtx,
        String responseMode,
        int maxAttempts,
        String allowedStatements,
        boolean useReview,
        String enterpriseLib,
        String ledgerPath,
        String ledgerKey,
        boolean requireSignature,
        String searchWorkLimit,
        String subsetWorkLimit,
        String periodogramSamplesLimit,
        String fingerprintWorkLimit,
        String geometryWorkLimit,
        long generation) {

    private static final Settings BOOT = fromEnvironment(System.getenv());
    private static volatile Settings current = BOOT;

    static Settings current()
    {
        return current;
    }

    /** The enterprise library the daemon's own environment names. */
    static String bootEnterpriseLib()
    {
        return BOOT.enterpriseLib;
    }

    private static String set(Map<String, String> env, String name)
    {
        final String v = env.get(name);
        return v == null || v.isEmpty() ? null : v;
    }

    private static String either(Map<String, String> env, String preferred, String legacy)
    {
        final String v = set(env, preferred);
        return v != null ? v : set(env, legacy);
    }

    private static boolean enabled(String v)
    {
        return v != null && !v.isEmpty() && !v.equals("0");
    }

    static Settings fromEnvironment(Map<String, String> env)
    {
        final String attempts = env.get("FRACTALSQL_TEXT_TO_SQL_MAX_ATTEMPTS");
        int max = 2;
        if (attempts != null && !attempts.isEmpty()) {
            final byte[] b = attempts.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            final Parse.Integer64 n = Parse.strtoll(b, 0, b.length);
            if (n.end() != 0 && n.value() >= 1 && n.value() <= 10) {
                max = (int) n.value();
            }
        }
        final String signature = env.get("FRACTALSQL_ENTERPRISE_REQUIRE_SIGNATURE");
        return new Settings(
                set(env, "FRACTALSQL_REASONING_PLUGIN"),
                either(env, "FSQL_REASONING_HTTP_URL", "FRACTALSQL_HTTP_URL"),
                either(env, "FSQL_REASONING_HTTP_TOKEN", "FRACTALSQL_HTTP_TOKEN"),
                either(env, "FSQL_REASONING_HTTP_MODEL", "FRACTALSQL_HTTP_MODEL"),
                enabled(either(env, "FSQL_REASONING_HTTP_ALLOW_PLAINTEXT", "FRACTALSQL_HTTP_ALLOW_PLAINTEXT")),
                set(env, "FRACTALSQL_HTTP_EMBED_URL"),
                set(env, "FRACTALSQL_HTTP_EMBED_MODEL"),
                either(env, "FSQL_REASONING_HTTP_THINK", "FRACTALSQL_HTTP_THINK"),
                either(env, "FSQL_REASONING_HTTP_THINK_PROVIDER", "FRACTALSQL_HTTP_THINK_PROVIDER"),
                either(env, "FSQL_REASONING_HTTP_NATIVE_URL", "FRACTALSQL_HTTP_NATIVE_URL"),
                either(env, "FSQL_REASONING_HTTP_NUM_CTX", "FRACTALSQL_HTTP_NUM_CTX"),
                set(env, "FSQL_REASONING_HTTP_RESPONSE_MODE"),
                max,
                "select_insert_update".equals(env.get("FRACTALSQL_TEXT_TO_SQL_ALLOWED_STATEMENTS"))
                        ? "select_insert_update" : "select",
                enabled(env.get("FRACTALSQL_TEXT_TO_SQL_USE_REVIEW")),
                set(env, "FRACTALSQL_ENTERPRISE_LIB"),
                set(env, "FRACTALSQL_ENTERPRISE_LEDGER_PATH"),
                set(env, "FRACTALSQL_ENTERPRISE_LEDGER_KEY"),
                signature == null || signature.isEmpty() || signature.charAt(0) != '0',
                set(env, "FRACTALSQL_SEARCH_WORK_LIMIT"),
                set(env, "FRACTALSQL_SUBSET_WORK_LIMIT"),
                set(env, "FRACTALSQL_PERIODOGRAM_SAMPLES_LIMIT"),
                set(env, "FRACTALSQL_FINGERPRINT_WORK_LIMIT"),
                set(env, "FRACTALSQL_GEOMETRY_WORK_LIMIT"),
                0);
    }

    private static <T> T pick(DaemonConfig c, int key, T file, T environment)
    {
        return (c.present & key) != 0 ? file : environment;
    }

    /** Puts a configuration's keys in force. */
    static synchronized void apply(DaemonConfig c)
    {
        final Settings env = BOOT;
        current = new Settings(
                pick(c, DaemonConfig.P_PLUGIN, c.reasoningPlugin, env.plugin),
                pick(c, DaemonConfig.P_URL, c.reasoningUrl, env.url),
                pick(c, DaemonConfig.P_TOKEN, c.reasoningToken, env.token),
                pick(c, DaemonConfig.P_MODEL, c.reasoningModel, env.model),
                pick(c, DaemonConfig.P_PLAINTEXT, c.reasoningAllowPlaintext, env.allowPlaintext),
                pick(c, DaemonConfig.P_EMBED_URL, c.embedUrl, env.embedUrl),
                pick(c, DaemonConfig.P_EMBED_MODEL, c.embedModel, env.embedModel),
                pick(c, DaemonConfig.P_THINK, c.think, env.think),
                pick(c, DaemonConfig.P_THINK_PROVIDER, c.thinkProvider, env.thinkProvider),
                pick(c, DaemonConfig.P_NATIVE_URL, c.thinkNativeUrl, env.nativeUrl),
                pick(c, DaemonConfig.P_NUM_CTX, Long.toString(c.thinkNumCtx), env.numCtx),
                // The response mode has no key in the file.
                env.responseMode,
                pick(c, DaemonConfig.P_T2S_ATTEMPTS, (int) c.t2sMaxAttempts, env.maxAttempts),
                pick(c, DaemonConfig.P_T2S_ALLOWED, c.t2sAllowedStatements, env.allowedStatements),
                pick(c, DaemonConfig.P_T2S_REVIEW, c.t2sUseReview, env.useReview),
                pick(c, DaemonConfig.P_ENT_LIB, c.enterpriseLib, env.enterpriseLib),
                pick(c, DaemonConfig.P_ENT_LEDGER_PATH, c.enterpriseLedgerPath, env.ledgerPath),
                pick(c, DaemonConfig.P_ENT_LEDGER_KEY, c.enterpriseLedgerKey, env.ledgerKey),
                pick(c, DaemonConfig.P_ENT_REQUIRE_SIG, c.enterpriseRequireSignature, env.requireSignature),
                pick(c, DaemonConfig.P_SEARCH_WORK, c.searchWorkLimit, env.searchWorkLimit),
                pick(c, DaemonConfig.P_SUBSET_WORK, c.subsetWorkLimit, env.subsetWorkLimit),
                pick(c, DaemonConfig.P_PERIODOGRAM_SAMPLES, c.periodogramSamplesLimit, env.periodogramSamplesLimit),
                pick(c, DaemonConfig.P_FINGERPRINT_WORK, c.fingerprintWorkLimit, env.fingerprintWorkLimit),
                pick(c, DaemonConfig.P_GEOMETRY_WORK, c.geometryWorkLimit, env.geometryWorkLimit),
                current.generation + 1);
    }

    private static String flag(boolean v)
    {
        return v ? "1" : "0";
    }

    /** The value of a key as the configuration functions report it, or null when it is unset. */
    String value(ConfigKeys key)
    {
        return switch (key) {
            case REASONING_PLUGIN -> plugin;
            case REASONING_URL -> url;
            case REASONING_TOKEN -> token;
            case REASONING_MODEL -> model;
            case REASONING_ALLOW_PLAINTEXT -> flag(allowPlaintext);
            case EMBED_URL -> embedUrl;
            case EMBED_MODEL -> embedModel;
            case THINK -> think;
            case THINK_PROVIDER -> thinkProvider;
            case THINK_NATIVE_URL -> nativeUrl;
            case THINK_NUM_CTX -> numCtx;
            case T2S_MAX_ATTEMPTS -> Integer.toString(maxAttempts);
            case T2S_ALLOWED_STATEMENTS -> allowedStatements;
            case T2S_USE_REVIEW -> flag(useReview);
            case ENTERPRISE_LIB -> enterpriseLib;
            case ENTERPRISE_LEDGER_PATH -> ledgerPath;
            case ENTERPRISE_LEDGER_KEY -> ledgerKey;
            case ENTERPRISE_REQUIRE_SIGNATURE -> flag(requireSignature);
            case SEARCH_WORK_LIMIT -> searchWorkLimit;
            case SUBSET_WORK_LIMIT -> subsetWorkLimit;
            case PERIODOGRAM_SAMPLES_LIMIT -> periodogramSamplesLimit;
            case FINGERPRINT_WORK_LIMIT -> fingerprintWorkLimit;
            case GEOMETRY_WORK_LIMIT -> geometryWorkLimit;
        };
    }
}
