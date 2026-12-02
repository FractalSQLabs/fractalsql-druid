/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** The resources a client may read and the prompts it may fill, from {@code resources.json} and {@code prompts.json}. */
final class Catalog {

    private Catalog() {}

    private static final String ABSENT = "(not supplied; leave that part out or ask the user)";
    private static final String[] CONFIG_KEYS = {
        "reasoning_plugin", "reasoning_url", "reasoning_model", "reasoning_allow_plaintext", "embed_url",
        "embed_model", "think", "think_provider", "think_native_url", "think_num_ctx", "t2s_max_attempts",
        "t2s_allowed_statements", "t2s_use_review", "enterprise_lib", "enterprise_require_signature"};
    private static final Pattern LEDGER_KIND = Pattern.compile("\\s*[+-]?[0-9]{1,18}");

    static Json.Obj resourceList()
    {
        return Json.obj().with("resources", ((Json.Obj) Tools.resource("resources.json")).get("resources"));
    }

    private static Json.Obj contents(String uri, String type, String text)
    {
        return Json.obj().with("contents",
                Json.arr(Json.obj().with("uri", uri).with("mimeType", type).with("text", text)));
    }

    private static String text(Object v, String otherwise)
    {
        return v instanceof String ? (String) v : otherwise;
    }

    /** The tool that reads what a resource reads, or null for a resource that holds nothing from the cluster. */
    static String toolBehind(String uri)
    {
        if (uri.equals("fractalsql://schema")) {
            return "fractal_schema_context";
        }
        if (uri.equals("fractalsql://config")) {
            return "fractal_config_get";
        }
        if (uri.equals("fractalsql://vectorizer/status")) {
            return "fractal_vectorizer_status";
        }
        return uri.startsWith("fractalsql://ledger/") ? "fractal_ledger_verify" : null;
    }

    static Json.Obj readResource(String uri, Db db)
    {
        if (uri.equals("fractalsql://schema")) {
            return contents(uri, "text/plain", text(db.call("SELECT fractal_schema_context()"), ""));
        }
        if (uri.equals("fractalsql://config")) {
            final Json.Obj config = Json.obj();
            for (String key : CONFIG_KEYS) {
                config.with(key, Handlers.scalar(db.call("SELECT fractal_config_get(?)", key)));
            }
            return contents(uri, "application/json", Json.dump(Json.obj()
                    .with("scope", "per-connection (THIS MCP session's dedicated connection)").with("config", config)
                    .with("secrets", "reasoning_token and enterprise_ledger_key are secrets and are never read back "
                            + "through any resource or tool"), 2));
        }
        if (uri.equals("fractalsql://agents")) {
            return contents(uri, "application/json",
                    Json.dump(((Json.Obj) Tools.resource("resources.json")).get("agents"), 2));
        }
        if (uri.startsWith("fractalsql://ledger/")) {
            final String kind = uri.substring("fractalsql://ledger/".length());
            if (!LEDGER_KIND.matcher(kind).matches()) {
                throw Support.schema("invalid ledger kind '" + kind + "' (1 or 2)");
            }
            return contents(uri, "application/json",
                    text(db.call("SELECT fractal_ledger_verify(?)", Long.parseLong(kind.trim())), "null"));
        }
        if (uri.equals("fractalsql://vectorizer/status")) {
            return contents(uri, "application/json",
                    Json.dump(Handlers.lenient(db.call("SELECT fractal_vectorizer_list()")), 2));
        }
        throw Support.schema("unknown resource uri '" + uri + "'");
    }

    private static Json.Arr prompts()
    {
        return (Json.Arr) ((Json.Obj) Tools.resource("prompts.json")).get("prompts");
    }

    static Json.Obj promptList()
    {
        final Json.Arr list = new Json.Arr();
        for (Object o : prompts()) {
            final Json.Obj p = (Json.Obj) o;
            list.add(Json.obj().with("name", p.get("name")).with("description", p.get("description"))
                    .with("arguments", p.get("arguments")));
        }
        return Json.obj().with("prompts", list);
    }

    private static String tableNames(String value)
    {
        if (value.isEmpty() || value.equals(ABSENT)) {
            return " (no explicit table scoping; auto-discover)";
        }
        final List<String> names = new ArrayList<>();
        for (String part : value.split(",", -1)) {
            final String name = part.replaceAll("^[ \\t]+|[ \\t]+$", "");
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        final Json.Arr list = new Json.Arr();
        list.addAll(names);
        return " and table_names set to " + Json.dump(list);
    }

    static Json.Obj prompt(String name, Object arguments)
    {
        Json.Obj found = null;
        for (Object o : prompts()) {
            if (name.equals(((Json.Obj) o).get("name"))) {
                found = (Json.Obj) o;
            }
        }
        if (found == null) {
            throw Support.schema("unknown prompt '" + name + "'");
        }
        final Json.Obj args = arguments instanceof Json.Obj ? (Json.Obj) arguments : Json.obj();
        String text = (String) found.get("template");
        for (Object o : (Json.Arr) found.get("arguments")) {
            final Json.Obj a = (Json.Obj) o;
            final String slot = (String) a.get("name");
            final Object given = args.get(slot);
            String value;
            if (given == null || "".equals(given)) {
                if (Boolean.TRUE.equals(a.get("required"))) {
                    throw Support.schema("prompt slot '" + slot + "' is required");
                }
                value = ABSENT;
            } else {
                value = given instanceof String ? (String) given : Json.dump(given);
            }
            if (slot.equals("table_names")) {
                value = tableNames(value);
            } else if (given != null) {
                value = Json.dump(value);   // the caller's text is data: quoted and escaped
            }
            text = text.replace("{" + slot + "}", value);
        }
        if (Boolean.TRUE.equals(found.get("leastPrivilegeSuffix"))) {
            text += (String) ((Json.Obj) Tools.resource("prompts.json")).get("leastPrivilege");
        }
        return Json.obj().with("description", found.get("description")).with("messages",
                Json.arr(Json.obj().with("role", "user")
                        .with("content", Json.obj().with("type", "text").with("text", text))));
    }
}
