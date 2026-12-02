/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** fractalsql-druid-mcp: the Model Context Protocol server of FractalSQL for Apache Druid. */
public final class Main {

    static final String NAME = "fractalsql-druid-mcp";
    static final String VERSION = "2.1.1";
    /** The extension version this server was built for; another one is reported, not refused. */
    static final String ENGINE_VERSION = "2.1.1";

    private static final Pattern LEADING = Pattern.compile("\\s*([+-]?[0-9]+).*", Pattern.DOTALL);
    private static final Pattern WHOLE = Pattern.compile("\\s*[+-]?[0-9]+");

    private static final class Arguments {
        boolean writeSchemaLock;
        boolean writeSafetyLock;
        boolean writeManifest;
        boolean listTools;
        boolean http;
        boolean https;
        int port;
        String host;
        String path;
        String certificate;
        String key;
        String schemaLock;
        String safetyLock;
        List<String> tools = new ArrayList<>();
        List<String> categories = new ArrayList<>();
    }

    /** Ends the process with a status once its message has been printed. */
    private static final class Exit extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int status;

        Exit(int status)
        {
            super(null, null, false, false);
            this.status = status;
        }
    }

    private Main() {}

    public static void main(String[] argv)
    {
        int status;
        try {
            status = run(argv);
        } catch (Exit e) {
            status = e.status;
        } catch (RuntimeException | IOException | Error e) {
            Support.warn("fatal: unhandled exception: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            status = 1;
        }
        System.out.flush();
        System.exit(status);
    }

    /** The number a text starts with, or 0. */
    static long leadingNumber(String s)
    {
        final Matcher m = LEADING.matcher(s);
        if (!m.matches()) {
            return 0;
        }
        final String digits = m.group(1);
        try {
            return Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, Long.parseLong(digits)));
        } catch (NumberFormatException e) {
            return digits.startsWith("-") ? Integer.MIN_VALUE : Integer.MAX_VALUE;
        }
    }

    private static int number(String name, int otherwise)
    {
        final String v = Support.env(name, "");
        return v.isEmpty() ? otherwise : (int) leadingNumber(v);
    }

    private static int atLeastOne(String name, int otherwise)
    {
        final String v = Support.env(name, "");
        if (v.isEmpty()) {
            return otherwise;
        }
        final long n = WHOLE.matcher(v).matches() ? leadingNumber(v) : 0;
        if (n < 1 || (n == Integer.MAX_VALUE && !v.trim().replaceFirst("^\\+?0*", "").equals("2147483647"))) {
            Support.warn(name + " must be a whole number of at least 1 (got '" + v + "')");
            throw new Exit(2);
        }
        return (int) n;
    }

    private static List<String> list(String raw)
    {
        final List<String> out = new ArrayList<>();
        for (String part : raw.split(",", -1)) {
            final String item = part.replaceAll("^[ \\t]+|[ \\t]+$", "");
            if (!item.isEmpty()) {
                out.add(item);
            }
        }
        return out;
    }

    private static void print(String text)
    {
        System.out.writeBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void usage()
    {
        print(NAME + " " + VERSION + ", the FractalSQL for Apache Druid MCP plugin suite server\n\n"
                + "Runs as an MCP server over stdio by default (one JSON-RPC 2.0 message per line).\n"
                + "Connect env: DRUID_URL (the router or broker), DRUID_FRACTALSQL_URL (where /fractalsql is served;\n"
                + "default DRUID_URL), DRUID_USER and DRUID_PASSWORD or DRUID_TOKEN, DRUID_TIMEOUT_MS, DRUID_TLS_INSECURE.\n\n"
                + "Flags:\n"
                + "  --version                        print the plugin version and exit\n"
                + "  --write-schema-lock              regenerate .mcp-schema-lock and exit\n"
                + "  --schema-lock-path PATH          override the lock file path\n"
                + "  --write-safety-annotations-lock  regenerate .mcp-safety-annotations-lock and exit\n"
                + "  --write-manifest                 regenerate manifest.json and exit\n"
                + "  --list-tools                     print the filtered tool names, one per line, and exit\n"
                + "  --tool a,b,c                     register only these tools (FSQL_MCP_TOOL_WHITELIST)\n"
                + "  --category x,y                   register only these categories (FSQL_MCP_ENABLED_CATEGORIES):\n"
                + "                                   discovery,cognition,agency,analytics,enterprise,vectorizer,admin\n"
                + "  --http [PORT]                    run the HTTP transport (default 8765; needs an env auth token)\n"
                + "  --https [PORT]                   run the HTTP transport with direct TLS (needs --tls-cert/\n"
                + "                                   --tls-key or FSQL_MCP_TLS_CERT_FILE/FSQL_MCP_TLS_KEY_FILE;\n"
                + "                                   default OFF -- TLS terminating in front via a reverse proxy\n"
                + "                                   remains the documented zero-config posture)\n"
                + "  --host H, --path P               HTTP/HTTPS transport host/path\n"
                + "  --tls-cert PATH, --tls-key PATH  PEM certificate (chain OK) / unencrypted PEM private key\n"
                + "                                   for --https (or FSQL_MCP_TLS_CERT_FILE/FSQL_MCP_TLS_KEY_FILE)\n\n"
                + "Knobs (env): FSQL_MCP_AUTH_TOKEN, FSQL_MCP_AUTH_TOKEN_FILE, FSQL_MCP_MAX_ROWS_CEILING,\n"
                + "FSQL_MCP_MAX_CONCURRENT_CHEAP/EXPENSIVE/EXPENSIVE_PER_CLIENT, FSQL_MCP_MAX_QUEUE_WAIT_MS,\n"
                + "FSQL_MCP_SHUTDOWN_DRAIN_MS, FSQL_MCP_STRICT_SCHEMA_HASH, FSQL_MCP_READ_ONLY,\n"
                + "FSQL_MCP_HTTPS, FSQL_MCP_TLS_CERT_FILE, FSQL_MCP_TLS_KEY_FILE,\n"
                + "FSQL_MCP_LOG_LEVEL (normal|info|verbose|debug).\n"
                + "Lock/manifest files default next to this binary's repo checkout; see mcp/README.md.\n");
    }

    /* Returns false when the flag has ended the run successfully. */
    private static boolean parse(String[] argv, Arguments a)
    {
        for (int i = 0; i < argv.length; i++) {
            final String flag = argv[i];
            switch (flag) {
                case "--write-schema-lock" -> a.writeSchemaLock = true;
                case "--write-safety-annotations-lock" -> a.writeSafetyLock = true;
                case "--write-manifest" -> a.writeManifest = true;
                case "--list-tools" -> a.listTools = true;
                case "--schema-lock-path" -> a.schemaLock = value(argv, ++i, flag);
                case "--safety-lock-path" -> a.safetyLock = value(argv, ++i, flag);
                case "--tool" -> a.tools = list(value(argv, ++i, flag));
                case "--category" -> a.categories = list(value(argv, ++i, flag));
                case "--http", "--http-transport", "--https" -> {
                    a.http = true;
                    a.https |= flag.equals("--https");
                    if (i + 1 < argv.length && !argv[i + 1].startsWith("-")) {
                        a.port = (int) leadingNumber(argv[++i]);
                    }
                }
                case "--host" -> a.host = value(argv, ++i, flag);
                case "--path" -> a.path = value(argv, ++i, flag);
                case "--tls-cert" -> a.certificate = value(argv, ++i, flag);
                case "--tls-key" -> a.key = value(argv, ++i, flag);
                case "--help", "-h" -> {
                    usage();
                    return false;
                }
                case "--version" -> {
                    print(VERSION + "\n");
                    return false;
                }
                default -> {
                    Support.warn("unknown argument '" + flag + "' (try --help)");
                    throw new Exit(2);
                }
            }
        }
        return true;
    }

    private static String value(String[] argv, int i, String flag)
    {
        if (i >= argv.length) {
            Support.warn("missing value for " + flag);
            throw new Exit(2);
        }
        return argv[i];
    }

    // -- the committed lock files ------------------------------------------------

    private static boolean readable(String path)
    {
        return !path.isEmpty() && Files.isReadable(Path.of(path));
    }

    /* From the working directory up to the checkout root, whose mcp directory holds the committed files. */
    private static String repositoryFile(String name)
    {
        Path dir = Path.of("").toAbsolutePath();
        for (int depth = 1; depth <= 8 && dir != null; depth++) {
            if (Files.exists(dir.resolve(".git")) || Files.exists(dir.resolve("Makefile")) || depth == 8) {
                return (Files.exists(dir.resolve("mcp")) ? dir.resolve("mcp").resolve(name) : dir.resolve(name)).toString();
            }
            dir = dir.getParent();
        }
        return name;
    }

    /* A file that is not there is looked for beside the installed server. */
    private static String installed(String path)
    {
        if (readable(path)) {
            return path;
        }
        final String beside = System.getProperty("fsql.mcp.dir", "");
        final Path file = Path.of(path).getFileName();
        if (!beside.isEmpty() && file != null && readable(beside + "/" + file)) {
            return beside + "/" + file;
        }
        return path;
    }

    private static boolean locksRequired()
    {
        final String allow = Support.env("FSQL_MCP_ALLOW_MISSING_LOCKS", "");
        if (Support.truthy(allow)) {
            return false;
        }
        final String require = Support.env("FSQL_MCP_REQUIRE_LOCKS", "");
        return require.isEmpty() || Support.truthy(require);
    }

    private static Json.Obj projection(List<Tools.Tool> tools)
    {
        final Json.Obj all = Json.obj();
        for (Tools.Tool t : tools) {
            all.with(t.name, Json.obj().with("category", t.category).with("toolClass", t.costly ? "expensive" : "cheap")
                    .with("description", t.description).with("annotations", t.annotations)
                    .with("inputSchema", t.inputSchema()));
        }
        return all;
    }

    private static String safetyAnnotations(List<Tools.Tool> tools)
    {
        final StringBuilder b = new StringBuilder();
        Server.sorted(tools).forEach(t -> b.append(t.safetyLine()));
        return b.toString();
    }

    private static void write(String path, String content) throws IOException
    {
        Files.writeString(Path.of(path), content, StandardCharsets.UTF_8);
    }

    private static void checkSafety(String path, List<Tools.Tool> tools) throws IOException
    {
        if (!readable(path)) {
            if (locksRequired()) {
                Support.warn("ERROR: safety-annotation lock '" + path + "' is missing; refusing to start without the "
                        + "tool-annotation drift check (generate it with --write-safety-annotations-lock, or set "
                        + "FSQL_MCP_ALLOW_MISSING_LOCKS=true to run without it)");
                throw new Exit(3);
            }
            Support.warn("WARN: safety-annotation lock '" + path + "' not found; the tool-annotation drift check is skipped");
            return;
        }
        final String locked = new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8);
        if (!locked.replace("\r", "").equals(safetyAnnotations(tools))) {
            Support.warn("safety-annotation regression: the registered safety hints differ from " + path
                    + "\n--- lock file contents ---\n" + locked.replaceAll("\n$", ""));
            throw new Exit(3);
        }
    }

    private static void checkSchema(String path, String hash, List<Tools.Tool> tools) throws IOException
    {
        if (!readable(path)) {
            if (locksRequired()) {
                Support.warn("ERROR: schema lock '" + path + "' is missing; refusing to start without the tool-surface "
                        + "drift check (generate it with --write-schema-lock, or set FSQL_MCP_ALLOW_MISSING_LOCKS=true to "
                        + "run without it)");
                throw new Exit(2);
            }
            Support.warn("WARN: schema lock '" + path + "' not found; the tool-surface drift check is skipped");
            return;
        }
        final String text = new String(Files.readAllBytes(Path.of(path)), StandardCharsets.UTF_8);
        final int newline = text.indexOf('\n');
        final String expected = (newline < 0 ? text : text.substring(0, newline)).replaceAll("\r$", "");
        if (!expected.equals(hash)) {
            Support.warn("schema hash mismatch: expected " + expected + " got " + hash + " (" + tools.size()
                    + " tools); regenerate via " + NAME + " --write-schema-lock");
            if (Support.envBool("FSQL_MCP_STRICT_SCHEMA_HASH", true)) {
                throw new Exit(2);
            }
        } else {
            Support.event("schema_lock_ok", Json.obj().with("hash", hash));
        }
    }

    private static int run(String[] argv) throws IOException
    {
        final Arguments a = new Arguments();
        a.port = number("FSQL_MCP_HTTP_PORT", 8765);
        a.host = Support.env("FSQL_MCP_HTTP_HOST", "127.0.0.1");
        a.path = Support.env("FSQL_MCP_HTTP_PATH", "/mcp");
        a.certificate = Support.env("FSQL_MCP_TLS_CERT_FILE", "");
        a.key = Support.env("FSQL_MCP_TLS_KEY_FILE", "");
        a.schemaLock = Support.env("FSQL_MCP_SCHEMA_LOCK", "");
        a.safetyLock = Support.env("FSQL_MCP_SAFETY_LOCK", "");
        if (!parse(argv, a)) {
            return 0;
        }
        final Db.Config config = new Db.Config();
        config.druidUrl = Support.env("DRUID_URL", "");
        config.serviceUrl = Support.env("DRUID_FRACTALSQL_URL", "");
        config.user = Support.env("DRUID_USER", "");
        config.password = Support.env("DRUID_PASSWORD", "");
        config.token = Support.env("DRUID_TOKEN", "");
        config.timeoutMs = number("DRUID_TIMEOUT_MS", 300_000);
        config.insecureTls = Support.envBool("DRUID_TLS_INSECURE", false);
        final String partial = Support.env("FSQL_MCP_AGENT_PARTIAL", "on");
        config.agentPartial = partial.equals("on") || partial.equals("true") || partial.equals("1");
        // read-only mode also latches the daemon's destructive ledger functions
        config.lockDestructive = Support.envBool("FSQL_MCP_READ_ONLY", false);
        final Db db = new Db(config, ENGINE_VERSION);
        final boolean serving = !a.writeSchemaLock && !a.writeSafetyLock && !a.writeManifest && !a.listTools;
        if (serving && config.druidUrl.isEmpty()) {
            Support.warn("DRUID_URL is required (for example http://localhost:8888)");
            return 2;
        }
        final List<Tools.Tool> catalog =
                Tools.all(db, new Handlers.RowLimits(number("FSQL_MCP_MAX_ROWS_CEILING", 1000)));
        if (a.tools.isEmpty()) {
            a.tools = list(Support.env("FSQL_MCP_TOOL_WHITELIST", ""));
        }
        if (a.categories.isEmpty()) {
            a.categories = list(Support.env("FSQL_MCP_ENABLED_CATEGORIES", ""));
        }
        // The locks describe the whole catalog; a filter only narrows what is served.
        final List<Tools.Tool> served = new ArrayList<>();
        for (Tools.Tool t : catalog) {
            if ((a.categories.isEmpty() || a.categories.contains(t.category.toLowerCase(Locale.ROOT)))
                    && (a.tools.isEmpty() || a.tools.contains(t.name))) {
                served.add(t);
            }
        }
        if (a.schemaLock.isEmpty()) {
            a.schemaLock = installed(repositoryFile(".mcp-schema-lock"));
        }
        if (a.safetyLock.isEmpty()) {
            a.safetyLock = installed(repositoryFile(".mcp-safety-annotations-lock"));
        }
        final Json.Obj surface = projection(catalog);
        final String hash = Support.sha256Hex(Json.dump(surface));
        final String dump = Support.env("FSQL_MCP_DUMP_PROJECTION", "");
        if (!dump.isEmpty()) {
            write(dump, Json.dump(surface, 1) + "\n");
        }
        if (a.writeSchemaLock) {
            write(a.schemaLock, hash + "\n");
            print(hash + "\n");
            return 0;
        }
        if (a.writeSafetyLock) {
            write(a.safetyLock, safetyAnnotations(catalog));
            print(a.safetyLock + " written\n");
            return 0;
        }
        if (a.writeManifest) {
            final Json.Arr tools = new Json.Arr();
            catalog.forEach(t -> tools.add(Json.obj().with("name", t.name).with("description", t.description)));
            final Json.Obj manifest = Json.obj().with("name", NAME).with("version", VERSION)
                    .with("server", Json.obj().with("type", "binary").with("entry_point", NAME)).with("tools", tools);
            final String path = Support.env("FSQL_MCP_MANIFEST_PATH", repositoryFile("manifest.json"));
            write(path, Json.dump(manifest, 2) + "\n");
            print(path + " written (" + catalog.size() + " tools)\n");
            return 0;
        }
        if (a.listTools) {
            catalog.forEach(t -> print(t.name + "\n"));
            return 0;
        }
        checkSafety(a.safetyLock, catalog);
        checkSchema(a.schemaLock, hash, catalog);
        final String level = Support.env("FSQL_MCP_LOG_LEVEL", "info");
        Support.logLevel(level.equals("verbose") || level.equals("debug"));
        final Support.Limits limits = new Support.Limits(
                atLeastOne("FSQL_MCP_MAX_CONCURRENT_CHEAP", 50),
                atLeastOne("FSQL_MCP_MAX_CONCURRENT_EXPENSIVE", 5),
                atLeastOne("FSQL_MCP_MAX_CONCURRENT_EXPENSIVE_PER_CLIENT", 2),
                atLeastOne("FSQL_MCP_MAX_QUEUE_WAIT_MS", 900_000));
        final Server server = new Server(NAME, VERSION, Support.envBool("FSQL_MCP_READ_ONLY", false),
                Support.modernEraOnly(), served, limits, db);
        final int drain = number("FSQL_MCP_SHUTDOWN_DRAIN_MS", 5000);
        if (!a.http) {
            return Stdio.stdio(server, drain);
        }
        final HttpTransport.Settings http = new HttpTransport.Settings();
        http.host = a.host;
        http.port = a.port;
        http.path = a.path;
        http.token = Support.env("FSQL_MCP_AUTH_TOKEN", "");
        http.tokenFile = Support.env("FSQL_MCP_AUTH_TOKEN_FILE", "");
        http.policyFile = Support.env("FSQL_MCP_TOKEN_POLICY_FILE", "");
        http.origins = new ArrayList<>(Arrays.asList(
                list(Support.env("FSQL_MCP_ALLOWED_ORIGINS", "")).toArray(new String[0])));
        http.drainMillis = drain;
        http.tls = a.https || Support.envBool("FSQL_MCP_HTTPS", false);
        http.certificateFile = a.certificate;
        http.keyFile = a.key;
        if (http.token.isEmpty() && http.tokenFile.isEmpty() && http.policyFile.isEmpty()) {
            Support.warn("the HTTP transport requires FSQL_MCP_AUTH_TOKEN, FSQL_MCP_AUTH_TOKEN_FILE or "
                    + "FSQL_MCP_TOKEN_POLICY_FILE");
            return 2;
        }
        if (http.tls && (http.certificateFile.isEmpty() || http.keyFile.isEmpty())) {
            Support.warn("--https requires a TLS cert and key: pass --tls-cert/--tls-key or set "
                    + "FSQL_MCP_TLS_CERT_FILE/FSQL_MCP_TLS_KEY_FILE");
            return 2;
        }
        // A credential file that cannot be read or parsed stops the start, never leaves the server open.
        final String policy = new Tokens(http.token, http.tokenFile, http.policyFile).policyError();
        if (!policy.isEmpty()) {
            Support.warn(policy);
            return 2;
        }
        return HttpTransport.run(server, db, http);
    }
}
