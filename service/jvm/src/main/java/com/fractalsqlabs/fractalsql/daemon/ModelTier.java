/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.ReasoningVfs;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One use of the model provider: plain reasoning, embeddings, writing SQL, or
 * reviewing it. Each has its own settings and keeps its own provider instance,
 * shared by every session.
 *
 * <p>A provider reads its settings once, when it is created. So each call works
 * out the settings it needs, the session's overrides included, and a new
 * instance replaces the current one only when they differ from the ones it was
 * created with. Sessions that ask for different models therefore make the tier
 * create instances in turn; a session that overrides nothing costs nothing.
 */
enum ModelTier {
    REASON("fractal_reason", ConfigKeys.Tier.REASON),
    EMBED("fractal_embed", ConfigKeys.Tier.EMBED),
    GENERATE("fractal_t2s_generate", ConfigKeys.Tier.T2S),
    REVIEW("fractal_t2s_review", ConfigKeys.Tier.T2S);

    /** The settings a provider is created from, apart from the ones the daemon passes through. */
    private static final String[] SETTINGS = {
        "FSQL_REASONING_HTTP_URL", "FSQL_REASONING_HTTP_TOKEN",
        "FSQL_REASONING_HTTP_MODEL", "FSQL_REASONING_HTTP_ALLOW_PLAINTEXT",
        "FSQL_REASONING_HTTP_MODE", "FSQL_REASONING_HTTP_RESPONSE_MODE",
        "FSQL_REASONING_HTTP_SYSTEM_TAG", "FSQL_REASONING_HTTP_THINK",
        "FSQL_REASONING_HTTP_THINK_PROVIDER", "FSQL_REASONING_HTTP_NATIVE_URL",
        "FSQL_REASONING_HTTP_NUM_CTX",
    };
    /* The tag is a call's own choice; the instance keeps the one it was created with. */
    private static final String TAG = "FSQL_REASONING_HTTP_SYSTEM_TAG";

    private static final int DETAIL_MAX = 270;
    private static final String TRUNCATED = "...[truncated]";

    final String function;
    private final int overrides;

    ModelTier(String function, int overrides)
    {
        this.function = function;
        this.overrides = overrides;
    }

    /** A provider instance in use. It is closed once it has been replaced and the last call has finished. */
    private static final class Instance {
        final ReasoningVfs provider;
        final List<String> settings;
        final long generation;
        int users;
        boolean retired;

        Instance(ReasoningVfs provider, List<String> settings, long generation)
        {
            this.provider = provider;
            this.settings = settings;
            this.generation = generation;
        }
    }

    private Instance current;

    private static void put(Map<String, String> env, String name, String value)
    {
        if (value == null) {
            env.remove(name);
        } else {
            env.put(name, value);
        }
    }

    /** The environment a provider for this tier and session is created from. */
    private Map<String, String> environment(Settings s, long session, String tag)
    {
        final Map<String, String> env = new HashMap<>(System.getenv());
        for (String name : SETTINGS) {
            env.remove(name);
        }
        final boolean embed = this == EMBED;
        put(env, "FSQL_REASONING_HTTP_URL", embed ? s.embedUrl() : s.url());
        put(env, "FSQL_REASONING_HTTP_TOKEN", s.token());
        put(env, "FSQL_REASONING_HTTP_MODEL", embed ? s.embedModel() : s.model());
        put(env, "FSQL_REASONING_HTTP_ALLOW_PLAINTEXT", s.allowPlaintext() ? "1" : null);
        if (embed) {
            env.put("FSQL_REASONING_HTTP_MODE", "embedding");
        } else {
            put(env, "FSQL_REASONING_HTTP_THINK", s.think());
            put(env, "FSQL_REASONING_HTTP_THINK_PROVIDER", s.thinkProvider());
            put(env, "FSQL_REASONING_HTTP_NATIVE_URL", s.nativeUrl());
            put(env, "FSQL_REASONING_HTTP_NUM_CTX", s.numCtx());
        }
        if (this == REASON) {
            put(env, "FSQL_REASONING_HTTP_RESPONSE_MODE", s.responseMode());
        } else if (this == GENERATE) {
            // The provider takes the statement out of the fenced block of the model's answer.
            env.put("FSQL_REASONING_HTTP_RESPONSE_MODE", "code");
            if (tag != null && !tag.isEmpty()) {
                env.put(TAG, tag);
            }
        }
        for (ConfigKeys key : ConfigKeys.values()) {
            if (key.session && key.setting != null && (key.tiers & overrides) != 0) {
                final String value = ConfigOverlay.lookup(session, key);
                if (value != null) {
                    env.put(key.setting, value);
                }
            }
        }
        return env;
    }

    /** A failure of a model call, with whether it came from the provider or its endpoint. */
    static final class Failure extends Exception {
        private static final long serialVersionUID = 1L;
        final boolean endpoint;

        Failure(boolean endpoint, String message)
        {
            super(message, null, false, false);
            this.endpoint = endpoint;
        }
    }

    /** Text cut to fit a message, at a character boundary and marked as cut. */
    static String bounded(String text)
    {
        final byte[] b = text.getBytes(StandardCharsets.UTF_8);
        if (b.length + 1 <= DETAIL_MAX + 1) {
            return text;
        }
        int keep = DETAIL_MAX - TRUNCATED.length();
        while (keep > 0 && (b[keep] & 0xC0) == 0x80) {
            keep--;
        }
        return new String(b, 0, keep, StandardCharsets.UTF_8) + TRUNCATED;
    }

    private synchronized Instance borrow(long session, String tag) throws Failure
    {
        final Settings s = Settings.current();
        if (s.plugin() == null) {
            throw new Failure(false, function + ": no reasoning plugin configured. Set reasoning_plugin in "
                    + "fractalsqld.conf and run `fsqlctl reload`, or set FRACTALSQL_REASONING_PLUGIN in "
                    + "fractalsqld's environment at startup");
        }
        if (this == EMBED && s.embedUrl() == null) {
            throw new Failure(false, function + ": no embeddings endpoint configured. Set embed_url in "
                    + "fractalsqld.conf and run `fsqlctl reload`, or set FRACTALSQL_HTTP_EMBED_URL in "
                    + "fractalsqld's environment at startup");
        }
        final Map<String, String> env = environment(s, session, tag);
        final List<String> wanted = new ArrayList<>(SETTINGS.length);
        for (String name : SETTINGS) {
            if (!name.equals(TAG)) {
                wanted.add(env.get(name));
            }
        }
        if (current == null || current.generation != s.generation() || !current.settings.equals(wanted)) {
            final Instance next;
            try {
                next = new Instance(ProviderLoader.create(s.plugin(), env), wanted, s.generation());
            } catch (ProviderLoader.LoadFailure e) {
                throw new Failure(true, function + ": failed to load reasoning plugin (rc=" + e.code + "): "
                        + bounded(e.getMessage()));
            }
            retire(current);
            current = next;
        }
        current.users++;
        return current;
    }

    private static void retire(Instance i)
    {
        if (i != null) {
            i.retired = true;
            if (i.users == 0) {
                i.provider.close();
            }
        }
    }

    private synchronized void giveBack(Instance i)
    {
        i.users--;
        if (i.retired && i.users == 0) {
            i.provider.close();
        }
    }

    private Failure dispatchFailure(int code, String detail)
    {
        return new Failure(true, function + ": dispatch failed (rc=" + code + ", resp.rc=0): " + detail);
    }

    /** Asks the model, and returns the text of its answer. */
    byte[] ask(long session, String tag, byte[] query, byte[] context) throws Failure
    {
        final Instance i = borrow(session, tag);
        try {
            if (query.length == 0) {
                throw dispatchFailure(-1, "fractalsql: invalid arguments to fsql_dispatch_ai");
            }
            final byte[] answer;
            try {
                final byte[] prompt = i.provider.formatPrompt(query, context);
                if (prompt == null) {
                    throw dispatchFailure(-5, "fractalsql: reasoning_vfs.format_prompt failed (rc=-1)");
                }
                answer = i.provider.generate(prompt);
            } catch (RuntimeException e) {
                Log.warn(function + ": the reasoning provider threw " + e);
                throw dispatchFailure(-5, "fractalsql: reasoning_vfs.generate failed (rc=-1)");
            }
            if (answer == null) {
                throw dispatchFailure(-5, "fractalsql: reasoning_vfs.generate failed (rc=-1)");
            }
            return answer;
        } finally {
            giveBack(i);
        }
    }
}
