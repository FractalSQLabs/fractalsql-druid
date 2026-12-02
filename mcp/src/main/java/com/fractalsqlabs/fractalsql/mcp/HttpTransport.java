/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import com.sun.management.UnixOperatingSystemMXBean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The transport over HTTP: bearer authentication, sessions for the handshake protocol revisions and stateless requests
 * for the later ones. Every connection carries one request, and its framing is checked strictly.
 */
final class HttpTransport {

    static final class Settings {
        String host = "127.0.0.1";
        int port = 8765;
        String path = "/mcp";
        String token = "";
        String tokenFile = "";
        String policyFile = "";
        List<String> origins = new ArrayList<>();
        int drainMillis = 5000;
        boolean tls;
        String certificateFile = "";
        String keyFile = "";
    }

    private static final int MAX_HEADER = 64 * 1024;
    private static final int MAX_BODY = 32 * 1024 * 1024;
    private static final int LINGER_MS = 1000;
    private static final int MAX_REFUSALS = 64;
    private static final int IDLE_MS = 65_000;
    private static final long HEADER_NANOS = 30_000_000_000L;
    private static final long BODY_NANOS = 120_000_000_000L;
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String[] SINGLE_VALUED = {"host", "authorization", "origin", "content-type",
        "transfer-encoding", "mcp-session-id", "mcp-protocol-version", "mcp-method", "mcp-name"};
    private static final List<String> MODERN = List.of("2025-11-25", "2026-07-28");
    private static final Set<String> METHODS = Set.of("initialize", "ping", "tools/list", "tools/call",
            "resources/list", "resources/read", "resources/templates/list", "prompts/list", "prompts/get",
            "server/discover", "logging/setLevel", "notifications/initialized", "notifications/cancelled", "$/cancel");
    private static final Pattern IPV4 = Pattern.compile(
            "((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)");

    private static final class Request {
        /* Set when the body was left unread. */
        boolean unread;
        String method = "";
        String target = "";
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];

        String header(String name)
        {
            return headers.getOrDefault(name, "");
        }
    }

    private static final class Session {
        String client;
        String context;
        long lastUse;
    }

    private static final class Context {
        String connection;
        String owner;
        long lastUse;
    }

    private static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        final int status;

        Refused(int status, String message)
        {
            super(message, null, false, false);
            this.status = status;
        }
    }

    private final Server server;
    private final Db db;
    private final Settings settings;
    private final Tokens tokens;
    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<String, Context> contexts = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final AtomicInteger authFailures = new AtomicInteger();
    private final Object probeLock = new Object();
    private long probedAt;
    private boolean probed;
    private boolean ready;
    private volatile boolean signalled;

    private HttpTransport(Server server, Db db, Settings settings)
    {
        this.server = server;
        this.db = db;
        this.settings = settings;
        this.tokens = new Tokens(settings.token, settings.tokenFile, settings.policyFile);
    }

    private static long setting(String name, long otherwise)
    {
        final long v = Main.leadingNumber(Support.env(name, ""));
        return v > 0 ? v : otherwise;
    }

    private static long connectionLimit()
    {
        long n = setting("FSQL_MCP_MAX_CONNECTIONS", 256);
        final Object os = ManagementFactory.getOperatingSystemMXBean();
        if (os instanceof UnixOperatingSystemMXBean) {
            final long files = ((UnixOperatingSystemMXBean) os).getMaxFileDescriptorCount();
            if (files > 8) {
                n = Math.min(n, files / 2);
            }
        }
        return n;
    }

    static int run(Server server, Db db, Settings settings)
    {
        return new HttpTransport(server, db, settings).serve();
    }

    private int serve()
    {
        Stdio.onSignal("HUP", tokens::askReload);
        Stdio.onSignal("TERM", () -> signalled = true);
        Stdio.onSignal("INT", () -> signalled = true);
        SSLContext tls = null;
        if (settings.tls) {
            try {
                tls = Pem.server(settings.certificateFile, settings.keyFile);
            } catch (Pem.Unusable e) {
                Support.exceptionDetail("https_tls_init", e.getMessage());
                return 1;
            }
        }
        final String host = settings.host;
        if (tls == null && !(host.isEmpty() || host.equals("localhost") || host.equals("::1") || host.startsWith("127."))) {
            Support.warn("WARNING: the HTTP transport is bound to non-loopback address '" + host
                    + "' WITHOUT TLS; the bearer token and all results travel in clear text (set FSQL_MCP_HTTPS=true)");
            final String allow = Support.env("FSQL_MCP_ALLOW_PLAINTEXT_NONLOOPBACK", "");
            if (allow.isEmpty() || allow.equals("0") || allow.equals("false")) {
                Support.warn("refusing a non-loopback HTTP bind without TLS (set FSQL_MCP_HTTPS=true, or "
                        + "FSQL_MCP_ALLOW_PLAINTEXT_NONLOOPBACK=true to accept the risk)");
                return 1;
            }
        }
        final ServerSocket listener;
        try {
            if (!IPV4.matcher(host).matches()) {
                Support.exceptionDetail("http_listen", "unparsable listen host: " + host);
                return 1;
            }
            listener = new ServerSocket();
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(InetAddress.getByName(host), settings.port & 0xffff), 4096);
            listener.setSoTimeout(250);
        } catch (IOException e) {
            Support.exceptionDetail("http_listen", "bind/listen failed: " + e.getMessage());
            return 1;
        }
        Support.event("http_transport_listening", Json.obj().with("host", host).with("port", (long) settings.port)
                .with("path", settings.path).with("tls", tls != null).with("note", tls != null
                        ? "direct TLS terminates in this process (--https)"
                        : "TLS must terminate in front of this server; this process speaks plaintext HTTP only behind that proxy"));
        final AtomicInteger live = new AtomicInteger();
        final AtomicInteger refusals = new AtomicInteger();
        final long limit = connectionLimit();
        Support.event("http_max_connections", Json.obj().with("limit", limit));
        final SSLContext identity = tls;
        while (!signalled) {
            final Socket connection;
            try {
                connection = listener.accept();
            } catch (SocketTimeoutException e) {
                continue;
            } catch (IOException e) {
                if (signalled) {
                    break;
                }
                Stdio.pause(10);
                continue;
            } catch (AssertionError e) {
                // An interrupted accept on a listener that carries a timeout is reported by the runtime as an
                // AssertionError instead of the IOException it otherwise is. The listener is still open, so the
                // next connection is taken as usual.
                if (signalled) {
                    break;
                }
                Stdio.pause(10);
                continue;
            }
            if (live.get() >= limit) {
                refuseBusy(connection, identity != null, refusals);
                continue;
            }
            live.incrementAndGet();
            final Thread worker = new Thread(() -> {
                try {
                    connection(connection, identity);
                } finally {
                    live.decrementAndGet();
                }
            }, "connection");
            worker.setDaemon(true);
            try {
                worker.start();
            } catch (OutOfMemoryError e) {
                live.decrementAndGet();
                close(connection);
                Support.exceptionDetail("http_conn_thread", Support.sanitizeSecrets(String.valueOf(e.getMessage())));
            }
        }
        server.beginShutdown();
        try {
            listener.close();
        } catch (IOException e) {
            // closing anyway
        }
        long deadline = System.nanoTime() + settings.drainMillis * 1_000_000L;
        while (server.activeRequests() > 0 && System.nanoTime() < deadline) {
            Stdio.pause(20);
        }
        deadline = System.nanoTime() + 2_000_000_000L;
        while ((live.get() > 0 || refusals.get() > 0) && System.nanoTime() < deadline) {
            Stdio.pause(20);
        }
        final List<String> open = new ArrayList<>();
        synchronized (contexts) {
            contexts.values().forEach(c -> open.add(c.connection));
        }
        open.forEach(db::close);
        Support.event("shutdown_complete", Json.obj().with("transport", "http"));
        return 0;
    }

    private static void close(Socket s)
    {
        try {
            s.close();
        } catch (IOException e) {
            // already closed
        }
    }

    /*
     * Closes a connection that overruns the time a stage has. A socket's timeout bounds one read of the socket, and one
     * read of a TLS connection (a handshake, or a record) can take any number of those, so a peer sending a byte at a
     * time would never reach it.
     */
    private static final class Overrun {
        private static final ScheduledThreadPoolExecutor TIMER = timer();
        private final Socket socket;
        private ScheduledFuture<?> pending;

        Overrun(Socket socket)
        {
            this.socket = socket;
        }

        private static ScheduledThreadPoolExecutor timer()
        {
            final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
                final Thread t = new Thread(task, "overrun");
                t.setDaemon(true);
                return t;
            });
            timer.setRemoveOnCancelPolicy(true);
            return timer;
        }

        /* The next stage has this long, whatever was left of the last one. */
        void within(long nanos)
        {
            done();
            pending = TIMER.schedule(() -> close(socket), nanos, TimeUnit.NANOSECONDS);
        }

        void done()
        {
            if (pending != null) {
                pending.cancel(false);
                pending = null;
            }
        }
    }

    /* Reads and discards what is left, so the reply is not lost to a reset. */
    private static void closeAfterReply(Socket s)
    {
        try {
            s.shutdownOutput();
            s.setSoTimeout(100);
            final byte[] sink = new byte[4096];
            final long deadline = System.nanoTime() + LINGER_MS * 1_000_000L;
            while (System.nanoTime() < deadline) {
                try {
                    if (s.getInputStream().read(sink) < 0) {
                        break;
                    }
                } catch (SocketTimeoutException e) {
                    // nothing yet
                }
            }
        } catch (IOException e) {
            // the peer has gone
        }
        close(s);
    }

    private static void refuseBusy(Socket connection, boolean tls, AtomicInteger refusals)
    {
        if (tls) {
            close(connection);
            return;
        }
        try {
            connection.getOutputStream().write(("HTTP/1.1 503 Service Unavailable\r\nRetry-After: 1\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        } catch (IOException e) {
            close(connection);
            return;
        }
        if (refusals.getAndIncrement() < MAX_REFUSALS) {
            final Thread t = new Thread(() -> {
                try {
                    closeAfterReply(connection);
                } finally {
                    refusals.decrementAndGet();
                }
            }, "refusal");
            t.setDaemon(true);
            t.start();
        } else {
            refusals.decrementAndGet();
            close(connection);
        }
    }

    // -- one connection -------------------------------------------------------

    private void connection(Socket plain, SSLContext identity)
    {
        Socket socket = plain;
        final Overrun overrun = new Overrun(plain);
        try {
            plain.setSoTimeout(IDLE_MS);
            if (identity != null) {
                overrun.within(HEADER_NANOS);
                try {
                    final SSLSocket secure = (SSLSocket) identity.getSocketFactory().createSocket(plain, null, true);
                    secure.setUseClientMode(false);
                    secure.setEnabledProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
                    secure.startHandshake();
                    socket = secure;
                } catch (IOException e) {
                    Support.exceptionDetail("https_handshake", String.valueOf(e.getMessage()));
                    return;
                }
            }
            if (signalled) {
                return;
            }
            final OutputStream out = socket.getOutputStream();
            boolean unread = false;
            try {
                final Request request = read(socket, this::admitted, overrun);
                overrun.done();   // the request is in: answering it takes as long as the call does
                if (request != null) {
                    handle(out, request);
                    unread = request.unread;
                }
            } catch (Refused r) {
                overrun.done();
                unread = identity == null;
                json(out, r.status, Json.obj().with("error", r.getMessage()));
            }
            if (unread) {
                overrun.within(2L * LINGER_MS * 1_000_000L);
                closeAfterReply(socket);
            }
        } catch (IOException e) {
            // the client went away
        } catch (RuntimeException | OutOfMemoryError | StackOverflowError e) {
            Support.exceptionDetail("http_conn_thread", Support.sanitizeSecrets(String.valueOf(e.getMessage())));
        } finally {
            overrun.done();
            close(socket);
        }
    }

    private static Refused ambiguous()
    {
        return new Refused(400, "ambiguous request (a repeated header, or a malformed Content-Length)");
    }

    private static String trim(String s)
    {
        return s.replaceAll("^[ \\t\\r\\n]+|[ \\t\\r\\n]+$", "");
    }

    /* Whether this caller's request is one to be served, judged from its headers alone. */
    private boolean admitted(Request request)
    {
        final String authorization = request.header("authorization");
        final String presented = authorization.startsWith("Bearer ") ? trim(authorization.substring(7)) : "";
        return !presented.isEmpty() && originAllowed(trim(request.header("origin"))) && tokens.check(presented).ok;
    }

    /* Waits for more of a request no longer than is left of its time; false when none is left. */
    private static boolean within(Socket socket, long deadline) throws IOException
    {
        final long left = (deadline - System.nanoTime()) / 1_000_000L;
        if (left <= 0) {
            return false;
        }
        socket.setSoTimeout((int) Math.min(IDLE_MS, left));
        return true;
    }

    /*
     * The request, or null when the connection closed, or ran out of time, before a whole one arrived. The body of a
     * request that is not admitted is not read: its refusal needs the headers only.
     */
    private static Request read(Socket socket, Predicate<Request> admitted, Overrun overrun)
            throws IOException, Refused
    {
        final InputStream in = socket.getInputStream();
        final ByteArrayOutputStream head = new ByteArrayOutputStream();
        final byte[] buffer = new byte[8192];
        long deadline = System.nanoTime() + HEADER_NANOS;
        overrun.within(HEADER_NANOS);
        byte[] raw = new byte[0];
        int end = -1;
        while (end < 0) {
            final int n;
            try {
                if (!within(socket, deadline)) {
                    return null;
                }
                n = in.read(buffer);
            } catch (IOException e) {
                return null;
            }
            if (n <= 0) {
                return null;
            }
            head.write(buffer, 0, n);
            raw = head.toByteArray();
            for (int i = Math.max(0, raw.length - n - 3); i + 3 < raw.length; i++) {
                if (raw[i] == '\r' && raw[i + 1] == '\n' && raw[i + 2] == '\r' && raw[i + 3] == '\n') {
                    end = i;
                    break;
                }
            }
            if (raw.length > MAX_HEADER) {
                throw ambiguous();
            }
        }
        final Request request = new Request();
        final String[] lines = new String(raw, 0, end, StandardCharsets.UTF_8).split("\n", -1);
        final String[] first = lines[0].trim().split("[ \\t\\r\\n]+");
        request.method = first[0];
        request.target = first.length > 1 ? first[1] : "";
        final Set<String> repeated = new HashSet<>();
        for (int i = 1; i < lines.length; i++) {
            final String line = lines[i].replaceAll("\r+$", "");
            final int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            final String name = trim(line.substring(0, colon)).toLowerCase(Locale.ROOT);
            if (request.headers.containsKey(name)) {
                if (name.equals("content-length")) {
                    throw ambiguous();
                }
                repeated.add(name);
            }
            request.headers.put(name, line.substring(colon + 1).replaceAll("^[ \\t]+", ""));
        }
        for (String name : SINGLE_VALUED) {
            if (repeated.contains(name)) {
                throw ambiguous();
            }
        }
        final boolean encoded = request.headers.containsKey("transfer-encoding");
        final boolean sized = request.headers.containsKey("content-length");
        if (encoded && sized) {
            throw ambiguous();
        }
        if (encoded) {
            throw new Refused(411, "a chunked request body is not accepted; send Content-Length");
        }
        long length = 0;
        if (sized) {
            for (char c : request.header("content-length").toCharArray()) {
                if (c < '0' || c > '9') {
                    throw ambiguous();
                }
                length = length * 10 + (c - '0');
                if (length > MAX_BODY) {
                    throw new Refused(413, "request body too large");
                }
            }
        }
        if (length > 0 && !admitted.test(request)) {
            request.unread = true;
            request.body = new byte[0];
            return request;
        }
        deadline = System.nanoTime() + BODY_NANOS;
        overrun.within(BODY_NANOS);
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(raw, end + 4, (int) Math.min(length, raw.length - end - 4));
        while (body.size() < length) {
            final int n;
            try {
                if (!within(socket, deadline)) {
                    return null;
                }
                n = in.read(buffer, 0, (int) Math.min(buffer.length, length - body.size()));
            } catch (IOException e) {
                return null;
            }
            if (n <= 0) {
                return null;
            }
            body.write(buffer, 0, n);
        }
        request.body = body.toByteArray();
        return request;
    }

    private static String statusText(int code)
    {
        switch (code) {
            case 202:
                return "Accepted";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 411:
                return "Length Required";
            case 413:
                return "Content Too Large";
            case 503:
                return "Service Unavailable";
            default:
                return "OK";
        }
    }

    private static void send(OutputStream out, int status, String body, String type, Map<String, String> extra)
    {
        final byte[] content = body.getBytes(StandardCharsets.UTF_8);
        final StringBuilder head = new StringBuilder("HTTP/1.1 ").append(status).append(' ').append(statusText(status))
                .append("\r\nContent-Type: ").append(type).append("\r\nContent-Length: ").append(content.length)
                .append("\r\nConnection: close\r\n");
        extra.forEach((k, v) -> head.append(k).append(": ").append(v).append("\r\n"));
        head.append("\r\n");
        try {
            out.write(head.toString().getBytes(StandardCharsets.UTF_8));
            out.write(content);
            out.flush();
        } catch (IOException e) {
            // the client went away
        }
    }

    private static void send(OutputStream out, int status, String body)
    {
        send(out, status, body, "application/json", Map.of());
    }

    private static void json(OutputStream out, int status, Json.Obj body)
    {
        send(out, status, Json.dump(body));
    }

    private static void failure(OutputStream out, int status, String message)
    {
        json(out, status, Json.obj().with("error", message));
    }

    private static String rpcError(int code, String message, Object data)
    {
        final Json.Obj error = Json.obj().with("code", (long) code).with("message", message);
        if (data != null) {
            error.with("data", data);
        }
        return Json.dump(Json.obj().with("jsonrpc", "2.0").with("error", error));
    }

    // -- authentication and origin ----------------------------------------------

    private static boolean loopbackOrigin(String origin)
    {
        final int scheme = origin.indexOf("://");
        if (scheme < 0) {
            return false;
        }
        String host = origin.substring(scheme + 3);
        final int slash = host.indexOf('/');
        if (slash >= 0) {
            host = host.substring(0, slash);
        }
        if (host.startsWith("[")) {
            final int close = host.indexOf(']');
            return close >= 0 && host.substring(1, close).equals("::1");
        }
        final int colon = host.lastIndexOf(':');
        if (colon >= 0) {
            host = host.substring(0, colon);
        }
        return host.equals("localhost") || (IPV4.matcher(host).matches() && host.startsWith("127."));
    }

    private boolean originAllowed(String origin)
    {
        if (origin.isEmpty() || loopbackOrigin(origin)) {
            return true;
        }
        return settings.origins.stream().anyMatch(a -> trim(a).equalsIgnoreCase(trim(origin)));
    }

    private void handle(OutputStream out, Request request)
    {
        final int query = request.target.indexOf('?');
        final String path = query < 0 ? request.target : request.target.substring(0, query);
        final String authorization = request.header("authorization");
        final String presented = authorization.startsWith("Bearer ") ? trim(authorization.substring(7)) : "";
        final Tokens.Credential credential = presented.isEmpty() ? new Tokens.Credential() : tokens.check(presented);
        if (request.method.equals("GET") && path.equals("/healthz")) {
            json(out, 200, Json.obj().with("ok", true));
            return;
        }
        if (request.method.equals("GET") && path.equals("/readyz")) {
            final boolean answer;
            synchronized (probeLock) {
                if (!probed || System.nanoTime() - probedAt >= 5_000_000_000L) {
                    db.select("stdio");
                    ready = db.alive();
                    probedAt = System.nanoTime();
                    probed = true;
                }
                answer = ready;
            }
            json(out, answer ? 200 : 503, Json.obj().with("ok", answer).with("probe", "engine version query"));
            return;
        }
        final String origin = trim(request.header("origin"));
        if (!originAllowed(origin)) {
            send(out, 403, rpcError(-32000, "origin not allowed: " + origin + " is not a loopback origin and is not "
                    + "listed in FSQL_MCP_ALLOWED_ORIGINS", null));
            return;
        }
        if (!credential.ok) {
            // Each failure in a row makes the next answer slower.
            Stdio.pause(100L * Math.min(authFailures.incrementAndGet(), 20));
            send(out, 401, Json.dump(Json.obj().with("error",
                    presented.isEmpty() ? "missing bearer token" : "invalid bearer token")), "application/json",
                    Map.of("WWW-Authenticate", "Bearer realm=\"fractalsql-mcp\""
                            + (presented.isEmpty() ? "" : ", error=\"invalid_token\"")));
            return;
        }
        authFailures.updateAndGet(f -> f > 0 ? f - 1 : 0);
        final String owner = Support.sha256Hex(presented).substring(0, 32);
        final String sessionId = request.header("mcp-session-id");
        final boolean modernHeader = request.headers.containsKey("mcp-protocol-version");
        final boolean get = request.method.equals("GET");
        if (get || request.method.equals("DELETE")) {
            if (modernHeader || Support.modernEraOnly()) {
                failure(out, 405, get ? "GET is not used by the modern protocol era; POST JSON-RPC 2.0 messages"
                        : "DELETE is not used by the modern protocol era; it has no protocol session to tear down");
            } else if (get) {
                if (path.equals(settings.path)) {
                    failure(out, 405, "GET /mcp is not used by this server; POST JSON-RPC 2.0 messages");
                } else {
                    failure(out, 404, "not found");
                }
            } else {
                delete(out, path, sessionId, owner);
            }
            return;
        }
        final boolean post = request.method.equals("POST");
        if (!post || !path.equals(settings.path)) {
            failure(out, post ? 404 : 405, post ? "not found" : "method not allowed");
            return;
        }
        if (server.shuttingDown()) {
            failure(out, 503, "server shutting down (retry after restart)");
            return;
        }
        Object parsed = null;
        if (!Json.nestsTooDeep(new String(request.body, StandardCharsets.ISO_8859_1))) {
            try {
                parsed = Json.parse(request.body);
            } catch (Json.Malformed e) {
                parsed = null;
            }
        }
        if (!(parsed instanceof Json.Obj)) {
            send(out, 400, rpcError(-32700, "parse error: the request body is not a JSON-RPC 2.0 message", null));
            return;
        }
        final Json.Obj body = (Json.Obj) parsed;
        final String method = body.get("method") instanceof String ? (String) body.get("method") : "";
        final boolean isRequest = body.containsKey("id");
        final boolean initialize = method.equals("initialize");
        final boolean modern = !initialize && (modernHeader || !metaVersion(body).isEmpty());
        if (Support.modernEraOnly() && !modern) {
            send(out, 400, rpcError(-32000, "this server speaks the modern protocol era only "
                    + "(FSQL_MCP_PROTOCOL_ERA=modern); the legacy initialize handshake and the legacy session headers "
                    + "are refused. Supported versions: 2025-11-25, 2026-07-28", null));
            return;
        }
        if (modern) {
            modern(out, request, body, method, isRequest, owner, credential);
        } else if (initialize) {
            initialize(out, request, sessionId, presented, owner, credential);
        } else {
            final boolean cancel = !isRequest && (method.equals("notifications/cancelled") || method.equals("$/cancel"));
            final Session session = session(out, sessionId, owner);
            if (session == null) {
                return;
            }
            final Server.Options options = new Server.Options();
            options.allow = cancel ? null : credential.allow;
            final String reply = server.handle(request.body, session.client, options);
            if (cancel) {
                send(out, 202, "", "text/plain", Map.of());
            } else if (reply != null) {
                send(out, 200, reply);
            } else {
                send(out, isRequest ? 200 : 202, "", "text/plain", Map.of());
            }
        }
    }

    // -- sessions and contexts ---------------------------------------------------

    private String mint()
    {
        final byte[] b = new byte[16];
        random.nextBytes(b);
        return Support.hex(b);
    }

    /* Forgets what has been idle too long; the caller closes the returned connections. */
    private List<String> expire()
    {
        final long now = System.nanoTime();
        final long ttl = setting("FSQL_MCP_SESSION_TTL_SECS", 3600) * 1_000_000_000L;
        sessions.values().removeIf(s -> now - s.lastUse > ttl);
        final List<String> gone = new ArrayList<>();
        for (Iterator<Context> i = contexts.values().iterator(); i.hasNext();) {
            final Context c = i.next();
            if (now - c.lastUse > ttl) {
                gone.add(c.connection);
                i.remove();
            }
        }
        return gone;
    }

    private String newContext(String owner)
    {
        final String id = mint();
        final Context c = new Context();
        c.connection = "ctx:" + id;
        c.owner = owner;
        c.lastUse = System.nanoTime();
        contexts.put(id, c);
        return id;
    }

    private void initialize(OutputStream out, Request request, String sessionId, String presented, String owner,
            Tokens.Credential credential)
    {
        if (!sessionId.isEmpty()) {
            failure(out, 400, "initialize must not carry a session id");
            return;
        }
        final String minted = "sess-" + mint();
        final String client = !settings.token.isEmpty() && presented.equals(settings.token)
                ? "token:" + presented.substring(0, Math.min(8, presented.length())) : "session:" + minted;
        String context = null;
        final List<String> gone;
        synchronized (contexts) {
            gone = expire();
            if (contexts.size() < setting("FSQL_MCP_MAX_SESSIONS", 64)) {
                context = newContext(owner);
                final Session s = new Session();
                s.client = client;
                s.context = context;
                s.lastUse = System.nanoTime();
                sessions.put(minted, s);
            }
        }
        gone.forEach(db::close);
        if (context == null) {
            failure(out, 503, "too many open MCP sessions");
            return;
        }
        db.select("ctx:" + context);
        final Server.Options options = new Server.Options();
        options.allow = credential.allow;
        final String reply = server.handle(request.body, client, options);
        final Map<String, String> extra = new LinkedHashMap<>();
        extra.put(SESSION_HEADER, minted);
        send(out, reply != null ? 200 : 202, reply != null ? reply : "", reply != null ? "application/json" : "text/plain",
                extra);
    }

    /* The caller's session, with this thread on its connection; null when a refusal has been sent. */
    private Session session(OutputStream out, String sessionId, String owner)
    {
        if (sessionId.isEmpty()) {
            failure(out, 400, "missing Mcp-Session-Id (initialize first)");
            return null;
        }
        final Session s;
        String connection = null;
        synchronized (contexts) {
            s = sessions.get(sessionId);
            final Context c = s == null ? null : contexts.get(s.context);
            if (c != null && c.owner.equals(owner)) {
                s.lastUse = System.nanoTime();
                c.lastUse = s.lastUse;
                connection = c.connection;
            }
        }
        if (connection == null) {
            failure(out, 404, "unknown session (deleted or never initialized)");
            return null;
        }
        db.select(connection);
        return s;
    }

    private void delete(OutputStream out, String path, String sessionId, String owner)
    {
        String connection = null;
        if (path.equals(settings.path) && !sessionId.isEmpty()) {
            synchronized (contexts) {
                final Session s = sessions.get(sessionId);
                final Context c = s == null ? null : contexts.get(s.context);
                if (c != null && c.owner.equals(owner)) {
                    connection = c.connection;
                    contexts.remove(s.context);
                    sessions.remove(sessionId);
                }
            }
        }
        if (connection == null) {
            failure(out, 404, "not found");
            return;
        }
        db.close(connection);
        json(out, 200, Json.obj().with("ok", true));
    }

    // -- the stateless revisions ---------------------------------------------------

    private static Object member(Object o, String key)
    {
        return o instanceof Json.Obj ? ((Json.Obj) o).get(key) : null;
    }

    private static String string(Object v)
    {
        return v instanceof String ? (String) v : "";
    }

    private static String metaVersion(Json.Obj body)
    {
        final Object meta = body.get("_meta");
        final Object direct = member(meta, "io.modelcontextprotocol/protocolVersion");
        if (direct instanceof String) {
            return (String) direct;
        }
        return string(member(member(meta, "io.modelcontextprotocol"), "protocolVersion"));
    }

    private static String decodeName(String raw)
    {
        final String v = trim(raw);
        if (!v.startsWith("=?base64?")) {
            return v;
        }
        final int end = v.lastIndexOf("?=");
        if (end < 9) {
            return "";
        }
        try {
            return new String(Base64.getDecoder().decode(v.substring(9, end).replace('-', '+').replace('_', '/')),
                    StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private void modern(OutputStream out, Request request, Json.Obj body, String method, boolean isRequest, String owner,
            Tokens.Credential credential)
    {
        final String header = trim(request.header("mcp-protocol-version"));
        String wrong = null;
        if (!request.headers.containsKey("mcp-protocol-version")) {
            wrong = "missing MCP-Protocol-Version header: a modern protocol era request must name the revision it speaks";
        } else if (!MODERN.contains(header)) {
            send(out, 400, rpcError(-32022, "unsupported protocol version: " + header,
                    Json.obj().with("supported", Json.arr(MODERN.toArray())).with("requested", header)));
            return;
        } else {
            final String inBody = metaVersion(body);
            final Object params = body.get("params");
            if (inBody.isEmpty()) {
                wrong = "missing _meta.io.modelcontextprotocol/protocolVersion: a modern protocol era request carries "
                        + "its revision in the body as well as in the header";
            } else if (!inBody.equals(header)) {
                wrong = "header and body disagree about the protocol version: header says " + header + ", body says "
                        + inBody;
            } else if (!request.headers.containsKey("mcp-method")) {
                wrong = "missing Mcp-Method header: a modern protocol era request must name its method";
            } else if (!trim(request.header("mcp-method")).equals(method)) {
                wrong = "header and body disagree about the method: header says '" + trim(request.header("mcp-method"))
                        + "', body says '" + method + "'";
            } else if (method.equals("tools/call") || method.equals("prompts/get") || method.equals("resources/read")) {
                final String expected = string(member(params, method.equals("resources/read") ? "uri" : "name"));
                if (!request.headers.containsKey("mcp-name")) {
                    wrong = "missing Mcp-Name header: " + method + " must name what it addresses";
                } else if (!decodeName(request.header("mcp-name")).equals(expected)) {
                    wrong = "header and body disagree about the name: header says '"
                            + decodeName(request.header("mcp-name")) + "', body says '" + expected + "'";
                }
            }
        }
        if (wrong != null) {
            send(out, 400, rpcError(-32020, wrong, null));
            return;
        }
        if (!METHODS.contains(method)) {
            send(out, 404, rpcError(-32601, "method not found: " + method, null));
            return;
        }
        final Object params = body.get("params");
        final boolean stateful = method.equals("tools/call")
                && Tools.CONTEXT_SCOPED.contains(string(member(params, "name")));
        String context = "";
        String connection = "cred:" + credential.client;
        if (stateful) {
            final String asked = string(member(member(params, "arguments"), "context_id"));
            boolean tooMany = false;
            boolean found = false;
            final List<String> gone;
            synchronized (contexts) {
                gone = expire();
                if (!asked.isEmpty()) {
                    final Context c = contexts.get(asked);
                    if (c != null && c.owner.equals(owner)) {
                        c.lastUse = System.nanoTime();
                        context = asked;
                        connection = c.connection;
                        found = true;
                    }
                } else if (contexts.size() >= setting("FSQL_MCP_MAX_SESSIONS", 64)) {
                    tooMany = true;
                } else {
                    context = newContext(owner);
                    connection = "ctx:" + context;
                    found = true;
                }
            }
            gone.forEach(db::close);
            if (tooMany) {
                failure(out, 503, "too many open MCP contexts");
                return;
            }
            if (!found) {
                failure(out, 404, "unknown context handle: it does not exist, or it belongs to another credential");
                return;
            }
        }
        db.select(connection);
        final Server.Options options = new Server.Options();
        options.modern = true;
        options.contextId = context;
        options.allow = credential.allow;
        final String reply = server.handle(request.body, credential.client, options);
        if (reply != null) {
            send(out, 200, reply);
        } else {
            send(out, isRequest ? 200 : 202, "", "text/plain", Map.of());
        }
    }
}
