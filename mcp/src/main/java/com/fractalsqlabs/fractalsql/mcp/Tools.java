/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The tool table. Names, descriptions, parameters and safety hints come from {@code tools.json}; the behaviour of each
 * tool comes from {@link Handlers}.
 */
final class Tools {

    private Tools() {}

    static final class Param {
        String name;
        String type;
        boolean required;
        boolean nullable;
        boolean hasDefault;
        Object fallback;
        String description;
        String items;
    }

    static final class Tool {
        String name;
        String category;
        boolean costly;
        String description;
        Json.Obj annotations;
        final List<Param> params = new ArrayList<>();
        Handlers.Body body;

        boolean destructive()
        {
            return Boolean.TRUE.equals(annotations.get("destructiveHint"));
        }

        private boolean hint(String name)
        {
            return Boolean.TRUE.equals(annotations.get(name));
        }

        String safetyLine()
        {
            return name + " destructive=" + (destructive() ? 1 : 0) + " readOnly=" + (hint("readOnlyHint") ? 1 : 0)
                    + " idempotent=" + (hint("idempotentHint") ? 1 : 0) + " openWorld=" + (hint("openWorldHint") ? 1 : 0)
                    + " secret=" + (hint("secretHint") ? 1 : 0) + "\n";
        }

        Json.Obj inputSchema()
        {
            final Json.Obj properties = Json.obj();
            final Json.Arr required = new Json.Arr();
            for (Param p : params) {
                final Json.Obj prop = Json.obj();
                prop.with("type", p.nullable ? Json.arr(p.type, "null") : p.type);
                if (p.type.equals("array")) {
                    prop.with("items", Json.obj().with("type", p.items));
                }
                prop.with("description", p.description);
                if (!p.required && p.hasDefault) {
                    prop.with("default", p.fallback);
                }
                properties.with(p.name, prop);
                if (p.required) {
                    required.add(p.name);
                }
            }
            final Json.Obj schema = Json.obj().with("type", "object").with("properties", properties)
                    .with("additionalProperties", false);
            if (!required.isEmpty()) {
                schema.with("required", required);
            }
            if (properties.isEmpty()) {
                schema.with("x-fractalsql-no-arguments", true);
            }
            return schema;
        }
    }

    /** The tools whose effect lives in the session's state; a stateless protocol request names that state itself. */
    static final Set<String> CONTEXT_SCOPED = Set.of(
            "fractal_diversify_enable", "fractal_diversify_disable", "fractal_diversify_set_params",
            "fractal_diversify_params", "fractal_feedback_report", "fractal_agent_feedback_audit",
            "fractal_isolate_background", "fractal_agent_recommend_diverse", "fractal_search_telemetry",
            "fractal_vectorizer_create", "fractal_vectorizer_pause", "fractal_vectorizer_resume",
            "fractal_vectorizer_process_queue", "fractal_vectorizer_enqueue", "fractal_vectorizer_drop",
            "fractal_lock_destructive", "fractal_session_close", "fractal_explain_result", "fractal_detect_collapse");

    static Object resource(String name)
    {
        try (InputStream in = Tools.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("the server's jar lacks " + name);
            }
            return Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + name, e);
        }
    }

    /** Every tool, in registration order, with its behaviour. */
    static List<Tool> all(Db db, Handlers.RowLimits rows)
    {
        final Map<String, Handlers.Body> bodies = Handlers.all(db, rows);
        final List<Tool> tools = new ArrayList<>();
        for (Object entry : (Json.Arr) resource("tools.json")) {
            final Json.Obj j = (Json.Obj) entry;
            final Tool t = new Tool();
            t.name = (String) j.get("name");
            t.category = (String) j.get("category");
            t.costly = "expensive".equals(j.get("class"));
            t.description = (String) j.get("description");
            t.annotations = (Json.Obj) j.get("annotations");
            for (Object o : (Json.Arr) j.get("params")) {
                final Json.Obj q = (Json.Obj) o;
                final Param p = new Param();
                p.name = (String) q.get("name");
                p.type = (String) q.get("type");
                p.required = Boolean.TRUE.equals(q.get("required"));
                p.nullable = Boolean.TRUE.equals(q.get("nullable"));
                p.hasDefault = q.has("default");
                p.fallback = q.get("default");
                p.description = (String) q.get("description");
                p.items = (String) q.get("items");
                t.params.add(p);
            }
            t.body = bodies.remove(t.name);
            if (t.body == null) {
                throw new IllegalStateException("no behaviour for the tool " + t.name);
            }
            tools.add(t);
        }
        if (!bodies.isEmpty()) {
            throw new IllegalStateException("behaviour without a table entry: " + bodies.keySet());
        }
        return tools;
    }

    private static boolean matches(String type, Object v)
    {
        switch (type) {
            case "string":
                return v instanceof String;
            case "integer":
                return Json.isInteger(v);
            case "number":
                return Json.isNumber(v);
            case "boolean":
                return v instanceof Boolean;
            case "object":
                return v instanceof Json.Obj;
            case "array":
                return v instanceof Json.Arr;
            default:
                return v == null;
        }
    }

    private static void validate(Tool tool, Json.Obj args)
    {
        for (Param p : tool.params) {
            final Object v = args.get(p.name);
            if (v == null) {
                if (p.required) {
                    throw Support.schema("missing required argument: " + p.name);
                }
                continue;
            }
            if (!matches(p.type, v)) {
                throw Support.schema(p.name + " has the wrong type (expected " + p.type + ")");
            }
            if (p.type.equals("array")) {
                for (Object e : (Json.Arr) v) {
                    if (!matches(p.items, e)) {
                        throw Support.schema(p.name + " elements must be " + p.items);
                    }
                }
            }
        }
    }

    /** Validates, runs and logs one call. */
    static Object run(Tool tool, Json.Obj args, String clientKey, String era, boolean cancelled)
    {
        final long start = System.nanoTime();
        String errorClass = null;
        try {
            validate(tool, args);
            // an explicit null on an optional parameter means it was left out
            final Json.Obj given = Json.obj();
            given.putAll(args);
            for (Param p : tool.params) {
                if (!p.nullable && given.containsKey(p.name) && given.get(p.name) == null) {
                    given.remove(p.name);
                }
            }
            final Object result = tool.body.call(new Handlers.Args(given), clientKey);
            if (cancelled) {
                throw new Support.ToolError(Support.ErrorClass.CANCELLED, "call was cancelled by the client");
            }
            return result;
        } catch (Support.ToolError e) {
            errorClass = e.kind.label;
            throw e;
        } catch (RuntimeException | OutOfMemoryError | StackOverflowError e) {
            errorClass = Support.ErrorClass.SERVER.label;
            Support.exceptionDetail(tool.name, Support.sanitizeSecrets(String.valueOf(e.getMessage())));
            throw new Support.ToolError(Support.ErrorClass.SERVER, "internal error");
        } finally {
            Support.toolCall(tool.name, args, (System.nanoTime() - start) / 1e6, errorClass, clientKey, era);
        }
    }
}
