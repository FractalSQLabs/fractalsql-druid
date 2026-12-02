/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import org.apache.druid.server.security.Action;
import org.apache.druid.server.security.AuthorizationUtils;
import org.apache.druid.server.security.AuthorizerMapper;
import org.apache.druid.server.security.Resource;
import org.apache.druid.server.security.ResourceAction;
import org.apache.druid.server.security.ResourceType;

import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Who may do what, in the terms of Druid's own authorization.
 *
 * <p>Two permissions, both on a resource named {@code fractalsql}:
 *
 * <ul>
 *   <li>{@code STATE READ} to use the extension: search, reason, embed, read status;</li>
 *   <li>{@code CONFIG WRITE} to change what it holds: the ledger, the indexes, the vectorizers, the monitor.</li>
 * </ul>
 *
 * <p>While a request is being served, the caller's own credentials travel with the queries the extension runs for it,
 * so Druid applies the caller's datasource permissions to them. The extension holds no account of its own.
 */
public final class FractalSqlAccess {

    /** The name the two permissions are granted on. */
    public static final String RESOURCE = "fractalsql";

    /** What a function says when it is closed to queries; clients look for these words. */
    public static final String CLOSED = "is not available in queries on a cluster with authorization";

    /** The two permissions. */
    public enum Need {
        USE(ResourceType.STATE, Action.READ),
        MANAGE(ResourceType.CONFIG, Action.WRITE);

        private final String type;
        private final Action action;

        Need(String type, Action action)
        {
            this.type = type;
            this.action = action;
        }

        /** The permission as Druid names it. */
        public ResourceAction permission()
        {
            return new ResourceAction(new Resource(RESOURCE, type), action);
        }

        /** The permission in words, for a refusal. */
        public String describe()
        {
            return type + " " + action + " on the resource \"" + RESOURCE + "\"";
        }
    }

    /** The functions that change what the node or the cluster holds. */
    private static final Set<String> MANAGE_FUNCTIONS = Set.of(
            "FRACTAL_CONFIG_SET", "FRACTAL_CONFIG_RESET",
            "FRACTAL_DIVERSIFY_ENABLE", "FRACTAL_DIVERSIFY_DISABLE", "FRACTAL_DIVERSIFY_SET_PARAMS",
            "FRACTAL_FEEDBACK_REPORT", "FRACTAL_ISOLATE_BACKGROUND",
            "FRACTAL_LOCK_DESTRUCTIVE", "FRACTAL_LEDGER_FLUSH", "FRACTAL_LEDGER_LOAD", "FRACTAL_LEDGER_COMPACT",
            "FRACTAL_LEDGER_RESET_SOFT", "FRACTAL_LEDGER_RESET_HARD", "FRACTAL_AUDIT_LOG",
            "FRACTAL_INDEX_CREATE", "FRACTAL_INDEX_REBUILD", "FRACTAL_INDEX_DROP", "FRACTAL_STORE_MORPHOLOGY");

    /**
     * The functions no signature covers, so a copy of a query can never repeat them: those that destroy what cannot be
     * brought back, and those that read or write datasources with the caller's login, which a query does not carry.
     */
    private static final Set<String> NEVER_SIGNED = Set.of(
            "FRACTAL_LEDGER_COMPACT", "FRACTAL_LEDGER_RESET_SOFT", "FRACTAL_LEDGER_RESET_HARD",
            "FRACTAL_LOCK_DESTRUCTIVE", "FRACTAL_INDEX_CREATE", "FRACTAL_INDEX_REBUILD", "FRACTAL_INDEX_DROP",
            "FRACTAL_STORE_MORPHOLOGY");

    /** Whether the planner may sign calls of this guarded function. */
    static boolean signable(String sqlName)
    {
        return needOf(sqlName) != null && !NEVER_SIGNED.contains(sqlName);
    }

    /** The functions that call the model provider, which the operator pays for. */
    private static final Set<String> PROVIDER_FUNCTIONS = Set.of("FRACTAL_REASON", "FRACTAL_EMBED");

    /** The permission a function asks for, or null when anyone who can query may call it. */
    public static Need needOf(String sqlName)
    {
        if (MANAGE_FUNCTIONS.contains(sqlName)) {
            return Need.MANAGE;
        }
        return PROVIDER_FUNCTIONS.contains(sqlName) ? Need.USE : null;
    }

    private static final class Caller {
        private final Map<String, String> headers;
        private final Need granted;

        Caller(Map<String, String> headers, Need granted)
        {
            this.headers = headers;
            this.granted = granted;
        }
    }

    private static final ThreadLocal<Caller> CALLER = new ThreadLocal<>();

    /** The time a request is being served on this thread; closing it forgets the caller. */
    public interface Serving extends AutoCloseable {
        @Override
        void close();
    }

    private FractalSqlAccess() {}

    /** Whether Druid grants the request's user the permission. Druid expects this to be asked once per request. */
    public static boolean allows(HttpServletRequest request, Need need, AuthorizerMapper authorizers)
    {
        return AuthorizationUtils.authorizeAllResourceActions(request, List.of(need.permission()), authorizers)
                .allowBasicAccess();
    }

    /** Remembers who is being served, and what they were found to be allowed. */
    public static Serving serving(HttpServletRequest request, Need granted)
    {
        final Map<String, String> headers = new LinkedHashMap<>();
        for (String name : new String[] {"Authorization", "Cookie"}) {
            final String value = request == null ? null : request.getHeader(name);
            if (value != null) {
                headers.put(name, value);
            }
        }
        CALLER.set(new Caller(headers, granted));
        return CALLER::remove;
    }

    /** The headers that say who the caller is; empty when no request is being served on this thread. */
    static Map<String, String> callerHeaders()
    {
        final Caller caller = CALLER.get();
        return caller == null ? Map.of() : caller.headers;
    }

    /** Whether the request being served on this thread was authorized for this. */
    static boolean granted(Need need)
    {
        final Caller caller = CALLER.get();
        return caller != null && (caller.granted == need || caller.granted == Need.MANAGE);
    }
}
