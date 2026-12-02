/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.sun.net.httpserver.HttpServer;
import org.apache.druid.math.expr.Expr;
import org.apache.druid.math.expr.ExprEval;
import org.apache.druid.math.expr.InputBindings;
import org.apache.druid.server.security.ResourceAction;
import org.apache.druid.sql.calcite.expression.AuthorizableOperator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Path;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who may call the endpoints and the guarded functions, and whose credentials the extension's queries carry. */
class FractalSqlAccessTest
{
    private static final Set<FractalSqlAccess.Need> NOTHING = Set.of();
    private static final Set<FractalSqlAccess.Need> USER = Set.of(FractalSqlAccess.Need.USE);
    private static final Set<FractalSqlAccess.Need> MANAGER =
            Set.of(FractalSqlAccess.Need.USE, FractalSqlAccess.Need.MANAGE);

    private static HttpServer druid;
    /** What each query the extension sent carried: the Authorization and Cookie headers. */
    private static final List<String> seen = java.util.Collections.synchronizedList(new ArrayList<>());
    private static FractalSqlService service;
    private static FractalSqlResource resource;

    @BeforeAll
    static void start() throws Exception
    {
        druid = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        druid.createContext("/", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                if (exchange.getRequestURI().getPath().equals("/moved")) {
                    seen.add("followed " + exchange.getRequestHeaders().getFirst("Authorization"));
                } else {
                    seen.add(exchange.getRequestHeaders().getFirst("Authorization") + " "
                            + exchange.getRequestHeaders().getFirst("Cookie"));
                }
                final byte[] out = "[]".getBytes(StandardCharsets.UTF_8);
                if (exchange.getRequestHeaders().getFirst("Cookie") != null
                        && exchange.getRequestHeaders().getFirst("Cookie").contains("move")
                        && !exchange.getRequestURI().getPath().equals("/moved")) {
                    exchange.getResponseHeaders().add("Location", "/moved");
                    exchange.sendResponseHeaders(307, -1);
                    exchange.close();
                    return;
                }
                exchange.sendResponseHeaders(200, out.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(out);
                }
            } catch (IOException e) {
                exchange.close();
            }
        });
        druid.start();
        final Properties props = node("sql.manage_functions", null);
        final FractalSqlConfig config = new FractalSqlConfig(() -> props);
        final FractalSqlDaemon daemon = new FractalSqlDaemon(config);
        final ReasoningBridge bridge = new ReasoningBridge(daemon);
        service = new FractalSqlService(config, bridge, () -> props);
        final FractalSqlEnterprise enterprise = new FractalSqlEnterprise(config, daemon);
        resource = new FractalSqlResource(service, new FractalSqlAgents(service, bridge, enterprise), bridge,
                new FractalSqlVectorizer(service, bridge), new FractalSqlIndex(service, daemon), enterprise,
                new FractalSqlSessions(), new FractalSqlCore(), daemon, Requests.authorizers());
    }

    @AfterAll
    static void stop()
    {
        druid.stop(0);
    }

    /** A node of a cluster with an authorizer that restricts, with one more property when named. */
    private static Properties node(String key, String value)
    {
        final Properties props = new Properties();
        props.setProperty("druid.node.type", "broker");
        props.setProperty("druid.server.http.port", Integer.toString(druid.getAddress().getPort()));
        props.setProperty("druid.auth.authorizers", "[\"basic\"]");
        props.setProperty("druid.auth.authorizer.basic.type", "basic");
        if (value != null) {
            props.setProperty("druid.fractalsql." + key, value);
        }
        return props;
    }

    private static List<Method> endpoints()
    {
        final List<Method> out = new ArrayList<>();
        for (Method m : FractalSqlResource.class.getMethods()) {
            if (m.getAnnotation(Path.class) != null) {
                out.add(m);
            }
        }
        return out;
    }

    private static Response invoke(Method m, HttpServletRequest request, String body) throws Exception
    {
        final Object[] args = new Object[m.getParameterCount()];
        args[0] = request;
        for (int i = 1; i < args.length; i++) {
            args[i] = body;
        }
        return (Response) m.invoke(resource, args);
    }

    @Test
    void everyEndpointRefusesAUserWithNoPermission() throws Exception
    {
        assertTrue(endpoints().size() >= 19, "endpoints: " + endpoints().size());
        for (Method m : endpoints()) {
            assertEquals(HttpServletRequest.class, m.getParameterTypes()[0], m.getName() + " must be given the request");
            for (String body : new String[] {"{}", "{\"action\":\"list\"}", "{\"action\":\"reset_hard\"}",
                "{\"function\":\"fractal_lock_destructive\",\"args\":[]}", "not json", null}) {
                seen.clear();
                assertEquals(403, invoke(m, Requests.from(NOTHING, Map.of()), body).getStatus(), m.getName() + " " + body);
                assertTrue(seen.isEmpty(), m.getName() + " ran a query for a refused caller");
            }
        }
    }

    @Test
    void aUserMayReadButNotChange() throws Exception
    {
        final String[][] reading = {{"ledger", "truth_count"}, {"ledger", "shadow_count"}, {"ledger", "verify"},
            {"ledger", "audit_unpack"}, {"ledger", "status"}, {"index", "info"}, {"index", "list"},
            {"index", "candidates"}, {"index", "search"}, {"vectorizer", "list"}, {"vectorizer", "status"}};
        final String[][] changing = {{"ledger", "flush"}, {"ledger", "load"}, {"ledger", "compact"},
            {"ledger", "reset_soft"}, {"ledger", "reset_hard"}, {"ledger", "something_new"}, {"index", "create"},
            {"index", "rebuild"}, {"index", "refresh"}, {"index", "ensure"}, {"index", "drop"},
            {"vectorizer", "create"}, {"vectorizer", "drop"}, {"vectorizer", "pause"}, {"vectorizer", "resume"},
            {"vectorizer", "process_queue"}};
        for (String[] call : reading) {
            assertNotEquals(403, action(call, USER), call[0] + " " + call[1]);
        }
        for (String[] call : changing) {
            assertEquals(403, action(call, USER), call[0] + " " + call[1]);
            assertNotEquals(403, action(call, MANAGER), call[0] + " " + call[1]);
        }
        // a repeated field counts the way the endpoint itself reads it: the last one
        assertEquals(403, resource.ledger(Requests.from(USER, Map.of()),
                "{\"action\":\"status\",\"action\":\"reset_hard\"}").getStatus());
        assertEquals(403, resource.agent(Requests.from(USER, Map.of()), "feedback_audit", "{}").getStatus());
        assertNotEquals(403, resource.agent(Requests.from(USER, Map.of()), "regime_triage", "{}").getStatus());
    }

    private static int action(String[] call, Set<FractalSqlAccess.Need> holds) throws Exception
    {
        final String body = "{\"action\":\"" + call[1] + "\",\"id\":999,\"name\":\"none\"}";
        final HttpServletRequest request = Requests.from(holds, Map.of());
        switch (call[0]) {
            case "ledger":
                return resource.ledger(request, body).getStatus();
            case "index":
                return resource.index(request, body).getStatus();
            default:
                return resource.vectorizer(request, body).getStatus();
        }
    }

    @Test
    void theCallEndpointAsksForTheFunctionsPermission() throws Exception
    {
        final String lock = "{\"function\":\"fractal_lock_destructive\",\"args\":[]}";
        assertEquals(403, resource.call(Requests.from(USER, Map.of()), lock).getStatus());
        final Response locked = resource.call(Requests.from(MANAGER, Map.of()), lock);
        assertEquals(200, locked.getStatus(), String.valueOf(locked.getEntity()));
        assertTrue(String.valueOf(locked.getEntity()).contains("\"result\""), String.valueOf(locked.getEntity()));
        // only the guarded functions, with the right number of arguments
        for (String body : new String[] {"{\"function\":\"fractal_version\",\"args\":[]}", "{\"function\":\"nothing\"}",
            "{}", "not json", "{\"function\":\"fractal_lock_destructive\",\"args\":[1]}",
            "{\"function\":\"fractal_lock_destructive\",\"args\":\"x\"}"}) {
            assertEquals(400, resource.call(Requests.from(MANAGER, Map.of()), body).getStatus(), body);
        }
        // the provider functions need only the permission to use the extension
        assertNotEquals(403, resource.call(Requests.from(USER, Map.of()),
                "{\"function\":\"fractal_embed\",\"args\":[\"text\"]}").getStatus());
    }

    @Test
    void theGuardedFunctionsAreTheRegisteredOnes()
    {
        int manage = 0;
        int use = 0;
        for (FractalFn.Spec spec : FractalFn.all()) {
            final FractalSqlAccess.Need need = FractalSqlAccess.needOf(spec.sqlName());
            manage += need == FractalSqlAccess.Need.MANAGE ? 1 : 0;
            use += need == FractalSqlAccess.Need.USE ? 1 : 0;
        }
        assertEquals(18, manage);
        assertEquals(2, use);
    }

    @Test
    void aGuardedFunctionInSqlAsksDruidForThePermission() throws Exception
    {
        int guarded = 0;
        for (Class<? extends org.apache.druid.sql.calcite.expression.SqlOperatorConversion> c
                : com.fractalsqlabs.fractalsql.druid.fn.FractalFnBindings.CONVERSIONS) {
            final org.apache.calcite.sql.SqlOperator op = c.getDeclaredConstructor().newInstance().calciteOperator();
            final FractalSqlAccess.Need need = FractalSqlAccess.needOf(op.getName());
            assertEquals(need != null, op instanceof AuthorizableOperator, op.getName());
            if (need != null) {
                guarded++;
                final Set<ResourceAction> asks = ((AuthorizableOperator) op).computeResources(null, false);
                assertEquals(Set.of(need.permission()), asks, op.getName());
                assertEquals(op, c.getDeclaredConstructor().newInstance().calciteOperator(), op.getName());
            }
        }
        assertTrue(guarded >= 18, "guarded SQL functions: " + guarded);
    }

    @Test
    void queriesMayNotCallGuardedFunctionsWhenTheClusterRestrictsItsUsers()
    {
        for (String open : new String[] {null, "[\"allowAll\"]", "[]"}) {
            final Properties props = new Properties();
            if (open != null) {
                props.setProperty("druid.auth.authorizers", open);
                props.setProperty("druid.auth.authorizer.allowAll.type", "allowAll");
            }
            assertTrue(new FractalSqlConfig(() -> props).openInQueries(FractalSqlAccess.Need.MANAGE), String.valueOf(open));
        }
        for (String closed : new String[] {"[\"basic\"]", "[\"allowAll\",\"ldap\"]", "[\"unnamed\"]", "not a list ["}) {
            final Properties props = node("sql.manage_functions", null);
            props.setProperty("druid.auth.authorizers", closed);
            props.setProperty("druid.auth.authorizer.allowAll.type", "allowAll");
            final FractalSqlConfig config = new FractalSqlConfig(() -> props);
            assertTrue(!config.openInQueries(FractalSqlAccess.Need.MANAGE), closed);
            assertTrue(!config.openInQueries(FractalSqlAccess.Need.USE), closed);
        }
        final FractalSqlConfig opened = new FractalSqlConfig(() -> node("sql.manage_functions", "true"));
        assertTrue(opened.openInQueries(FractalSqlAccess.Need.MANAGE));
        assertTrue(!opened.openInQueries(FractalSqlAccess.Need.USE), "each setting opens its own functions only");
        for (String value : new String[] {"false", "yes", ""}) {
            final Properties props = new Properties();
            props.setProperty("druid.fractalsql.sql.provider_functions", value);
            assertTrue(!new FractalSqlConfig(() -> props).openInQueries(FractalSqlAccess.Need.USE), value);
        }
    }

    @Test
    void anExpressionRefusesBeforeItDoesAnything()
    {
        final FractalSqlConfig closed = new FractalSqlConfig(() -> node("sql.manage_functions", null));
        final FractalSqlSessions sessions = new FractalSqlSessions();
        final Expr isolate = expression("FRACTAL_ISOLATE_BACKGROUND", closed, sessions, ExprEval.of(7L).toExpr());
        final IllegalStateException refusal =
                assertThrows(IllegalStateException.class, () -> isolate.eval(InputBindings.nilBindings()));
        assertTrue(refusal.getMessage().contains(FractalSqlAccess.CLOSED), refusal.getMessage());
        assertTrue(refusal.getMessage().contains("druid.fractalsql.sql.manage_functions"), refusal.getMessage());

        // serving a user who may only use the extension changes nothing; serving one who may manage it does
        try (FractalSqlAccess.Serving s = FractalSqlAccess.serving(Requests.allowed(), FractalSqlAccess.Need.USE)) {
            assertThrows(IllegalStateException.class, () -> isolate.eval(InputBindings.nilBindings()));
        }
        try (FractalSqlAccess.Serving s = FractalSqlAccess.serving(Requests.allowed(), FractalSqlAccess.Need.MANAGE)) {
            isolate.eval(InputBindings.nilBindings());
        }
        assertThrows(IllegalStateException.class, () -> isolate.eval(InputBindings.nilBindings()),
                "the permission ends with the request");
        // a function that asks for nothing is untouched
        expression("FRACTAL_EDITION", closed, sessions).eval(InputBindings.nilBindings());
    }

    private static Expr expression(String name, FractalSqlConfig config, FractalSqlSessions sessions, Expr... args)
    {
        final FractalFn.Spec spec = FractalFn.byName(name);
        final org.apache.druid.math.expr.ExprMacroTable.ExprMacro macro =
                new org.apache.druid.math.expr.ExprMacroTable.ExprMacro() {
                    @Override
                    public String name()
                    {
                        return spec.nativeName();
                    }

                    @Override
                    public Expr apply(List<Expr> a)
                    {
                        return new FractalExpr(this, spec, a, null, config, sessions, null, null, null);
                    }
                };
        return macro.apply(List.of(args));
    }

    @Test
    void queriesCarryTheCallersCredentialsAndOnlyWhileTheyAreServed() throws Exception
    {
        seen.clear();
        service.query("SELECT 1");
        try (FractalSqlAccess.Serving s = FractalSqlAccess.serving(
                Requests.from(USER, Map.of("Authorization", "Basic abc", "Cookie", "c=1")), FractalSqlAccess.Need.USE)) {
            service.query("SELECT 1");
        }
        service.query("SELECT 1");
        assertEquals(List.of("null null", "Basic abc c=1", "null null"), seen);

        seen.clear();
        assertEquals(200, resource.schemaContext(Requests.from(USER, Map.of("Authorization", "Basic xyz")), null)
                .getStatus());
        assertEquals(List.of("Basic xyz null"), seen);

        seen.clear();
        try (FractalSqlAccess.Serving s = FractalSqlAccess.serving(
                Requests.from(USER, Map.of("Authorization", "Basic abc", "Cookie", "move")), FractalSqlAccess.Need.USE)) {
            service.query("SELECT 1");
        }
        assertEquals(List.of("Basic abc move", "followed Basic abc"), seen);
        assertNull(FractalSqlAccess.callerHeaders().get("Authorization"));
    }
}
