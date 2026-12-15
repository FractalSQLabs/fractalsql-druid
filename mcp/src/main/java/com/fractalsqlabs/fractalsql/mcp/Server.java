/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/** The JSON-RPC side of the protocol: one message in, at most one message out. */
final class Server {

    static final String[] VERSIONS = {"2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25", "2026-07-28"};
    private static final String DEFAULT_VERSION = "2025-06-18";

    /** What the transport knows about a call. */
    static final class Options {
        boolean modern;
        String contextId = "";
        /** The tools this client may use, or null for all of them. */
        Set<String> allow;
    }

    private final String name;
    private final String version;
    private final boolean readOnly;
    private final boolean modernOnly;
    private final TreeMap<String, Tools.Tool> tools = new TreeMap<>();
    private final Support.Limits limits;
    private final Db db;
    private final Map<String, String> inFlight = new HashMap<>();
    private final Set<String> cancelled = new HashSet<>();
    private volatile boolean shuttingDown;
    private final AtomicInteger active = new AtomicInteger();

    Server(String name, String version, boolean readOnly, boolean modernOnly, List<Tools.Tool> catalog,
            Support.Limits limits, Db db)
    {
        this.name = name;
        this.version = version;
        this.readOnly = readOnly;
        this.modernOnly = modernOnly;
        this.limits = limits;
        this.db = db;
        for (Tools.Tool t : catalog) {
            tools.put(t.name, t);
        }
        Support.event("server_built", Json.obj().with("n_tools", (long) catalog.size()));
    }

    boolean shuttingDown()
    {
        return shuttingDown;
    }

    int activeRequests()
    {
        return active.get();
    }

    void beginShutdown()
    {
        shuttingDown = true;
        Support.event("shutdown_begin", null);
    }

    private static String error(Object id, int code, String message)
    {
        return Json.dump(Json.obj().with("jsonrpc", "2.0").with("id", id)
                .with("error", Json.obj().with("code", (long) code).with("message", message)));
    }

    /** The reply to one message, or null when it gets none. */
    String handle(byte[] line, String clientKey, Options options)
    {
        if (Json.nestsTooDeep(new String(line, StandardCharsets.ISO_8859_1))) {
            return error(null, -32700, "parse error: nesting too deep");
        }
        final Object parsed;
        try {
            parsed = Json.parse(line);
        } catch (Json.Malformed e) {
            return error(null, -32700, "parse error");
        }
        final Json.Obj request = parsed instanceof Json.Obj ? (Json.Obj) parsed : null;
        if (request == null || !request.containsKey("jsonrpc") || !request.containsKey("method")) {
            return error(request == null ? null : request.get("id"), -32600, "invalid request");
        }
        try {
            return dispatch(request, clientKey, options);
        } catch (RuntimeException | OutOfMemoryError | StackOverflowError e) {
            Support.exceptionDetail("handleLine", Support.sanitizeSecrets(String.valueOf(e.getMessage())));
            return error(null, -32603, "internal server error");
        }
    }

    private static Json.Obj object(Object v)
    {
        if (!(v instanceof Json.Obj)) {
            throw new IllegalStateException("not an object");
        }
        return (Json.Obj) v;
    }

    private static String text(Json.Obj o, String key)
    {
        if (!o.containsKey(key)) {
            return "";
        }
        if (!(o.get(key) instanceof String)) {
            throw new IllegalStateException(key + " is not a string");
        }
        return (String) o.get(key);
    }

    private String dispatch(Json.Obj request, String clientKey, Options options)
    {
        final String method = request.get("method") instanceof String ? (String) request.get("method") : "";
        if (method.equals("notifications/cancelled") || method.equals("$/cancel")) {
            if (request.get("params") instanceof Json.Obj
                    && ((Json.Obj) request.get("params")).containsKey("requestId")) {
                cancel(clientKey, Json.dump(((Json.Obj) request.get("params")).get("requestId")));
            }
            return null;
        }
        if (!request.containsKey("id")) {
            return null;
        }
        final Object id = request.get("id");
        if (shuttingDown) {
            return error(id, -32000, "server shutting down (a new request was refused after the shutdown signal; "
                    + "retry after restart)");
        }
        try {
            final Object params = request.containsKey("params") ? request.get("params") : Json.obj();
            Json.Obj result;
            boolean list = false;
            switch (method) {
                case "initialize":
                    if (modernOnly) {
                        return error(id, -32000, "this server speaks the modern protocol era only "
                                + "(FSQL_MCP_PROTOCOL_ERA=modern); the initialize handshake is part of the legacy era "
                                + "and is refused. Supported versions: 2025-11-25, 2026-07-28");
                    }
                    result = initialize(params);
                    break;
                case "server/discover":
                    result = Json.obj().with("protocolVersions", Json.arr((Object[]) VERSIONS))
                            .with("serverInfo", serverInfo()).with("capabilities", capabilities());
                    break;
                case "ping":
                    result = Json.obj();
                    break;
                case "tools/list":
                    result = toolList(options);
                    list = true;
                    break;
                case "tools/call":
                    result = toolCall(object(params), clientKey, Json.dump(id), options);
                    break;
                case "resources/list":
                    result = Catalog.resourceList();
                    list = true;
                    break;
                case "resources/read": {
                    final String uri = text(object(params), "uri");
                    final String behind = Catalog.toolBehind(uri);
                    if (behind != null && options.allow != null && !options.allow.contains(behind)) {
                        throw Support.schema("this resource reads what " + behind
                                + " reads, which is not in this client's tool allowlist");
                    }
                    result = Catalog.readResource(uri, db);
                    list = true;
                    break;
                }
                case "resources/templates/list":
                    result = Json.obj().with("resourceTemplates", new Json.Arr());
                    list = true;
                    break;
                case "prompts/list":
                    result = Catalog.promptList();
                    list = true;
                    break;
                case "prompts/get": {
                    final Json.Obj p = object(params);
                    result = Catalog.prompt(text(p, "name"), p.containsKey("arguments") ? p.get("arguments") : Json.obj());
                    break;
                }
                default:
                    return error(id, -32601, "method not found: " + method);
            }
            if (options.modern) {
                result.with("resultType", "complete");
                if (list) {
                    result.with("ttlMs", 0L).with("cacheScope", "session");
                }
            }
            return Json.dump(Json.obj().with("jsonrpc", "2.0").with("id", id).with("result", result));
        } catch (Support.ToolError e) {
            return error(id, e.kind == Support.ErrorClass.SCHEMA ? -32602 : -32000, e.getMessage());
        } catch (RuntimeException | OutOfMemoryError | StackOverflowError e) {
            Support.exceptionDetail("dispatch", Support.sanitizeSecrets(String.valueOf(e.getMessage())));
            return error(id, -32000, "internal server error");
        }
    }

    private Json.Obj serverInfo()
    {
        return Json.obj().with("name", name).with("version", version);
    }

    private static Json.Obj capabilities()
    {
        return Json.obj().with("tools", Json.obj()).with("resources", Json.obj()).with("prompts", Json.obj())
                .with("logging", Json.obj());
    }

    private Json.Obj initialize(Object params)
    {
        String protocol = DEFAULT_VERSION;
        if (params instanceof Json.Obj && ((Json.Obj) params).get("protocolVersion") instanceof String) {
            final String asked = (String) ((Json.Obj) params).get("protocolVersion");
            for (String v : VERSIONS) {
                if (v.equals(asked)) {
                    protocol = v;
                }
            }
        }
        return Json.obj().with("protocolVersion", protocol).with("serverInfo", serverInfo())
                .with("capabilities", capabilities());
    }

    private Json.Obj toolList(Options options)
    {
        final Json.Arr list = new Json.Arr();
        for (Tools.Tool t : tools.values()) {
            if (options.allow != null && !options.allow.contains(t.name)) {
                continue;
            }
            list.add(Json.obj().with("name", t.name).with("description", t.description)
                    .with("inputSchema", t.inputSchema())
                    .with("_meta", Json.obj().with("x-fractalsql-tier", t.category)
                            .with("x-fractalsql-class", t.costly ? "expensive" : "cheap"))
                    .with("annotations", t.annotations));
        }
        return Json.obj().with("tools", list);
    }

    private Json.Obj toolCall(Json.Obj params, String clientKey, String requestId, Options options)
    {
        final String wanted = text(params, "name");
        final Tools.Tool tool = tools.get(wanted);
        if (tool == null) {
            throw Support.schema("unknown tool '" + wanted + "'; tools/list has the full catalog (tool names are the "
                    + "underlying FractalSQL SQL function names, unprefixed)");
        }
        // Refused before it takes a slot or reaches the database.
        if (readOnly && tool.destructive()) {
            throw Support.schema("server is running in read-only mode (FSQL_MCP_READ_ONLY=true); '" + wanted
                    + "' is destructive and was refused before reaching the engine");
        }
        if (options.allow != null && !options.allow.contains(wanted)) {
            throw Support.schema("tool '" + wanted + "' is not in this client's tool allowlist; the credential that "
                    + "made this request may only call: " + String.join(", ", new java.util.TreeSet<>(options.allow)));
        }
        final Object given = params.containsKey("arguments") ? params.get("arguments") : Json.obj();
        if (!(given instanceof Json.Obj)) {
            throw Support.schema("tool arguments must be a JSON object");
        }
        final Json.Obj args = Json.obj();
        args.putAll((Json.Obj) given);
        args.remove("context_id");   // the transport's: it chose the connection
        // The model sets this flag, so it counts only when the operator has switched it on.
        if ((wanted.equals("fractal_sql_agent") || wanted.equals("fractal_agent_data_analyst"))
                && Boolean.TRUE.equals(args.get("auto_execute")) && !Support.autoExecuteAllowed()) {
            throw Support.schema("auto_execute is refused: this server runs with FSQL_MCP_ALLOW_AUTO_EXECUTE unset, so "
                    + "a generated statement is never executed without an operator turning that switch on "
                    + "(FSQL_MCP_ALLOW_AUTO_EXECUTE=true). Generate the SQL and run it yourself instead.");
        }
        // Request ids are the client's own, so two clients may well use the same one.
        final String flight = flight(clientKey, requestId);
        synchronized (inFlight) {
            inFlight.put(flight, clientKey);
        }
        active.incrementAndGet();
        try {
            final Runnable release = limits.acquire(tool.costly, clientKey);
            try {
                final boolean already;
                synchronized (inFlight) {
                    already = cancelled.contains(flight);
                }
                Object result = null;
                Support.ToolError failure = null;
                try {
                    result = Tools.run(tool, args, clientKey, options.modern ? "modern" : "legacy", already);
                } catch (Support.ToolError e) {
                    failure = e;
                }
                final boolean late;
                synchronized (inFlight) {
                    late = cancelled.remove(flight);
                    inFlight.remove(flight);
                }
                if (late) {
                    throw new Support.ToolError(Support.ErrorClass.CANCELLED, "call was cancelled; result discarded");
                }
                final Json.Obj out;
                if (failure != null) {
                    final Json.Obj payload = failure.clientPayload();
                    out = Json.obj().with("content", Json.arr(Json.obj().with("type", "text")
                            .with("text", payload.get("message")))).with("isError", true)
                            .with("structuredContent", payload);
                } else {
                    out = Json.obj().with("content", Json.arr(Json.obj().with("type", "text")
                            .with("text", Json.dump(result)))).with("isError", false)
                            .with("structuredContent", result);
                }
                if (!options.contextId.isEmpty()) {
                    out.with("context_id", options.contextId);
                }
                return out;
            } finally {
                release.run();
            }
        } finally {
            active.decrementAndGet();
            synchronized (inFlight) {
                // The cancel mark goes with the in-flight entry on every exit
                // path, not only on the one that reaches the completion check
                // above. A call that leaves by an unexpected throw would
                // otherwise leave its mark behind, and a later call from the
                // same client reusing the request id would start out
                // believing it had already been cancelled.
                cancelled.remove(flight);
                inFlight.remove(flight);
            }
        }
    }

    /** The in-flight and cancelled registries are keyed by the flight key: the
     *  client key and the request id together. The request id is the client's
     *  own text and may hold any character, so the client key's length is
     *  written first: the two parts are then recovered exactly, and no two
     *  (client, request) pairs can name the same key. */
    private static String flight(String clientKey, String requestId)
    {
        return clientKey.length() + ":" + clientKey + requestId;
    }

    /* Only a request in flight is remembered, so the set stays bounded. */
    private void cancel(String clientKey, String requestId)
    {
        final String flight = flight(clientKey, requestId);
        synchronized (inFlight) {
            if (!inFlight.containsKey(flight)) {
                return;
            }
            cancelled.add(flight);
        }
        Support.event("cancel_propagated", Json.obj().with("request",
                requestId.substring(0, Math.min(64, requestId.length()))));
    }

    /** The tools in name order. */
    static List<Tools.Tool> sorted(List<Tools.Tool> catalog)
    {
        final List<Tools.Tool> out = new ArrayList<>(catalog);
        out.sort((a, b) -> a.name.compareTo(b.name));
        return out;
    }
}
