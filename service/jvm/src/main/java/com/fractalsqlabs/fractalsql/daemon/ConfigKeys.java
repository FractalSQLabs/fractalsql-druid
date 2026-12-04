/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.Limit;

/**
 * The configuration keys of {@code fractalsqld.conf}: what each holds, whether a
 * session may override it for its own calls, whether it is a secret, and the
 * provider setting an override changes.
 *
 * <p>A session may change what the provider is asked for, never which code the
 * daemon loads, where its traffic goes, or which credentials it uses.
 */
enum ConfigKeys {
    REASONING_PLUGIN("reasoning_plugin", Type.PATH),
    REASONING_URL("reasoning_url", Type.STRING),
    REASONING_TOKEN("reasoning_token", Type.STRING, Flag.SECRET),
    REASONING_MODEL("reasoning_model", Type.STRING, "FSQL_REASONING_HTTP_MODEL", Tier.REASON | Tier.T2S),
    REASONING_ALLOW_PLAINTEXT("reasoning_allow_plaintext", Type.BOOL),
    EMBED_URL("embed_url", Type.STRING),
    EMBED_MODEL("embed_model", Type.STRING, "FSQL_REASONING_HTTP_MODEL", Tier.EMBED),
    THINK("think", Type.STRING, "FSQL_REASONING_HTTP_THINK", Tier.REASON | Tier.T2S),
    THINK_PROVIDER("think_provider", Type.STRING),
    THINK_NATIVE_URL("think_native_url", Type.STRING),
    THINK_NUM_CTX("think_num_ctx", 1, 10_000_000, "FSQL_REASONING_HTTP_NUM_CTX", Tier.REASON | Tier.T2S),
    T2S_MAX_ATTEMPTS("t2s_max_attempts", 1, 10, null, 0),
    T2S_ALLOWED_STATEMENTS("t2s_allowed_statements", Type.ENUM),
    T2S_USE_REVIEW("t2s_use_review", Type.BOOL, Flag.SESSION),
    ENTERPRISE_LIB("enterprise_lib", Type.PATH),
    ENTERPRISE_LEDGER_PATH("enterprise_ledger_path", Type.PATH),
    ENTERPRISE_LEDGER_KEY("enterprise_ledger_key", Type.STRING, Flag.SECRET),
    ENTERPRISE_REQUIRE_SIGNATURE("enterprise_require_signature", Type.BOOL),
    /* The work a call may do. These bound the whole process, so a session
       cannot change them: only the host can, in this file. */
    SEARCH_WORK_LIMIT("search_work_limit", Type.INT, 0, Limit.SEARCH_WORK.ceiling()),
    SUBSET_WORK_LIMIT("subset_work_limit", Type.INT, 0, Limit.SUBSET_WORK.ceiling()),
    PERIODOGRAM_SAMPLES_LIMIT("periodogram_samples_limit", Type.INT, 0, Limit.PERIODOGRAM_SAMPLES.ceiling()),
    FINGERPRINT_WORK_LIMIT("fingerprint_work_limit", Type.INT, 0, Limit.FINGERPRINT_WORK.ceiling()),
    GEOMETRY_WORK_LIMIT("geometry_work_limit", Type.INT, 0, Limit.GEOMETRY_WORK.ceiling());

    /** The provider tiers an override applies to. */
    static final class Tier {
        static final int REASON = 1;
        static final int EMBED = 2;
        static final int T2S = 4;

        private Tier() {}
    }

    enum Type {
        STRING("string"), PATH("path"), INT("int"), BOOL("bool"), ENUM("enum");

        final String label;

        Type(String label)
        {
            this.label = label;
        }
    }

    private enum Flag { SECRET, SESSION }

    final String key;
    final Type type;
    final long min;
    final long max;
    /** Whether a session may override the key. */
    final boolean session;
    final boolean secret;
    /** The provider setting an override replaces, or null for a key the daemon reads itself. */
    final String setting;
    final int tiers;

    ConfigKeys(String key, Type type)
    {
        this(key, type, 0, 0, false, false, null, 0);
    }

    ConfigKeys(String key, Type type, Flag flag)
    {
        this(key, type, 0, 0, flag == Flag.SESSION, flag == Flag.SECRET, null, 0);
    }

    ConfigKeys(String key, Type type, String setting, int tiers)
    {
        this(key, type, 0, 0, true, false, setting, tiers);
    }

    /** A key the daemon reads itself: no session may change it, and it has no provider setting. */
    ConfigKeys(String key, Type type, long min, long max)
    {
        this(key, type, min, max, false, false, null, 0);
    }

    ConfigKeys(String key, long min, long max, String setting, int tiers)
    {
        this(key, Type.INT, min, max, true, false, setting, tiers);
    }

    ConfigKeys(String key, Type type, long min, long max, boolean session, boolean secret, String setting, int tiers)
    {
        this.key = key;
        this.type = type;
        this.min = min;
        this.max = max;
        this.session = session;
        this.secret = secret;
        this.setting = setting;
        this.tiers = tiers;
    }

    /** The key of this name, with or without the {@code fractalsql.} prefix, or null. */
    static ConfigKeys byName(String name)
    {
        final String bare = name.startsWith("fractalsql.") ? name.substring(11) : name;
        for (ConfigKeys k : values()) {
            if (k.key.equals(bare)) {
                return k;
            }
        }
        return null;
    }
}
