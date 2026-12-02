/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What happens to SQL a model wrote: it runs only when the caller asks for that and the daemon's statement check
 * allows it. Also the ledger's operator switches and the audit record without the enterprise library.
 */
public class GeneratedSqlSafetyTest {

    private static final String STATEMENT = "SELECT COUNT(*) FROM \"t\"";

    private HttpServer druid;
    private FakeDaemon fake;
    private FractalSqlAgents agents;
    private Properties props;
    /** Every SQL request body the stand-in Druid received. */
    private final List<String> received = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws Exception
    {
        druid = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        druid.createContext("/", ex -> {
            try {
                received.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                final byte[] out = "[{\"v\":1,\"name\":\"id\"}]".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(out);
                }
            } catch (java.io.IOException e) {
                ex.close();
            }
        });
        druid.start();
        fake = new FakeDaemon(Files.createTempDirectory("fsql-gen"));
        fake.answers.put("fractal_t2s_generate", STATEMENT + ";");
        props = new Properties();
        props.setProperty("druid.server.http.port", Integer.toString(druid.getAddress().getPort()));
        props.setProperty("druid.node.type", "broker");
        props.setProperty("druid.fractalsql.daemon_socket", fake.socket.toString());
        props.setProperty("druid.fractalsql.daemon_hmac_key_file", fake.keyFile.toString());
        props.setProperty("druid.fractalsql.daemon_timeout_ms", "5000");
        final FractalSqlConfig config = new FractalSqlConfig(() -> props);
        final FractalSqlDaemon daemon = new FractalSqlDaemon(config);
        final ReasoningBridge bridge = new ReasoningBridge(daemon);
        final FractalSqlService service = new FractalSqlService(config, bridge, () -> props);
        agents = new FractalSqlAgents(service, bridge, new FractalSqlEnterprise(config, daemon));
    }

    @AfterEach
    void stop() throws Exception
    {
        druid.stop(0);
        fake.close();
    }

    /** How often the generated statement itself was sent to be run (planning it does not count). */
    private long runs()
    {
        return received.stream().filter(b -> b.contains("SELECT COUNT(*)") && !b.contains("EXPLAIN PLAN")).count();
    }

    private Map<String, Object> run(String name, Object autoExecute) throws Exception
    {
        final Map<String, Object> args = new java.util.LinkedHashMap<>();
        args.put("question", "how many");
        args.put("table_names", List.of("t"));
        if (autoExecute != null) {
            args.put("auto_execute", autoExecute);
        }
        return agents.run(name, args);
    }

    @Test
    void theAnalystRunsNothingUnlessAsked() throws Exception
    {
        for (Object off : new Object[] {null, false, 0, "false"}) {
            final Map<String, Object> doc = run("data_analyst", off);
            assertEquals(STATEMENT, String.valueOf(doc.get("generated_sql")).replace(";", ""));
            assertNull(doc.get("result_rows"));
            assertNull(doc.get("analysis"));
        }
        assertEquals(0, runs());
    }

    @Test
    void anExplicitSwitchRunsTheStatement() throws Exception
    {
        long expected = 0;
        for (Object on : new Object[] {true, 1, "1", "true"}) {
            assertTrue(run("data_analyst", on).get("result_rows") != null);
            assertEquals(++expected, runs());
            assertEquals("executed", run("sql_agent", on).get("execution_status"));
            assertEquals(++expected, runs());
        }
    }

    @Test
    void aRefusedStatementIsNeverSentToDruid() throws Exception
    {
        fake.answers.put("fractal_t2s_check_allowlist", "fractal_ledger_reset_hard changes state");
        final Exception refused = assertThrows(Exception.class, () -> run("data_analyst", true));
        assertTrue(refused.getMessage().contains("changes state"), refused.getMessage());
        assertEquals("validation_failed", run("sql_agent", true).get("execution_status"));
        assertTrue(received.stream().noneMatch(b -> b.contains("SELECT COUNT(*)")));
    }

    @Test
    void aCheckThatCannotBeMadeRefuses() throws Exception
    {
        fake.failing.add("fractal_t2s_check_allowlist");
        assertThrows(Exception.class, () -> run("data_analyst", true));
        assertEquals("validation_failed", run("sql_agent", true).get("execution_status"));
        assertTrue(received.stream().noneMatch(b -> b.contains("SELECT COUNT(*)")));
    }

    @Test
    void autoExecuteOffRefusesARequestToRunBeforeTheModelIsCalled() throws Exception
    {
        for (String value : new String[] {"off", "OFF", "sometimes"}) {
            props.setProperty("druid.fractalsql.auto_execute", value);
            final int before = fake.calls.get();
            for (String agent : new String[] {"sql_agent", "data_analyst"}) {
                final Exception e = assertThrows(IllegalArgumentException.class, () -> run(agent, true), value);
                assertTrue(e.getMessage().contains("execution is disabled"), e.getMessage());
            }
            assertEquals(before, fake.calls.get(), "the model or daemon was called under " + value);
            assertEquals("success", run("sql_agent", false).get("execution_status"));
        }
        assertEquals(0, runs());
    }

    @Test
    void autoExecuteStrictKeepsAStatementToBeRunAwayFromTheModel() throws Exception
    {
        final String calling = "SELECT fractal_reason('q') FROM \"t\"";
        fake.answers.put("fractal_t2s_generate", calling);
        props.setProperty("druid.fractalsql.auto_execute", "strict");
        final Map<String, Object> doc = run("sql_agent", true);
        assertEquals("validation_failed", doc.get("execution_status"));
        assertTrue(String.valueOf(doc.get("result_json")).contains("calls the model"), String.valueOf(doc));
        final Exception e = assertThrows(Exception.class, () -> run("data_analyst", true));
        assertTrue(e.getMessage().contains("calls the model"), e.getMessage());
        assertTrue(received.stream().noneMatch(b -> b.contains("fractal_reason")), "the statement reached Druid");
        // a call that is not run is not governed, and "on" runs the same statement
        assertEquals("success", run("sql_agent", false).get("execution_status"));
        props.setProperty("druid.fractalsql.auto_execute", "on");
        assertEquals("executed", run("sql_agent", true).get("execution_status"));
        // an ordinary read still runs under strict
        fake.answers.put("fractal_t2s_generate", STATEMENT + ";");
        props.setProperty("druid.fractalsql.auto_execute", "strict");
        assertEquals("executed", run("sql_agent", true).get("execution_status"));
    }

    @Test
    void aConstantModelCallIsMadeOnceHoweverManyRowsAskForIt() throws Exception
    {
        final ReasoningBridge bridge = new ReasoningBridge(new FractalSqlDaemon(new FractalSqlConfig(() -> props)));
        final org.apache.druid.math.expr.ExprMacroTable table = new org.apache.druid.math.expr.ExprMacroTable(
                List.of(new FractalEmbedExprMacro(bridge), new FractalReasonExprMacro(bridge)));
        for (String text : new String[] {"fractal_embed('refund policy')", "fractal_reason('why', '{}')"}) {
            final org.apache.druid.math.expr.Expr constant = org.apache.druid.math.expr.Parser.parse(text, table);
            final int before = fake.calls.get();
            final Object first = constant.eval(org.apache.druid.math.expr.InputBindings.nilBindings()).value();
            for (int row = 0; row < 50; row++) {
                assertEquals(first, constant.eval(org.apache.druid.math.expr.InputBindings.nilBindings()).value());
            }
            assertEquals(before + 1, fake.calls.get(), text);
        }
        // a call that reads a column is made for every row
        final org.apache.druid.math.expr.Expr perRow = org.apache.druid.math.expr.Parser.parse("fractal_embed(\"body\")", table);
        final int before = fake.calls.get();
        for (int row = 0; row < 3; row++) {
            final String body = "row " + row;
            perRow.eval(org.apache.druid.math.expr.InputBindings.forMap(Map.of("body", body)));
        }
        assertEquals(before + 3, fake.calls.get());
    }

    @Test
    void everySpellingOfOnSwitchesTheReadOnlyPostureOn() throws Exception
    {
        for (String spelling : new String[] {"true", "on", "yes", "1", "ON"}) {
            props.setProperty("druid.fractalsql.ledger.read_only", spelling);
            final FractalSqlConfig config = new FractalSqlConfig(() -> props);
            final FractalSqlEnterprise enterprise = new FractalSqlEnterprise(config, new FractalSqlDaemon(config));
            assertThrows(IllegalStateException.class, enterprise::flush, spelling);
        }
    }

    @Test
    void anAuditRecordThatWasNotKeptIsAnError() throws Exception
    {
        final FractalSqlConfig config = new FractalSqlConfig(() -> props);
        final FractalSqlEnterprise enterprise = new FractalSqlEnterprise(config, new FractalSqlDaemon(config));
        enterprise.auditLog("decision", "{}");
        fake.failing.add("fractal_ledger_truth_count");
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> enterprise.auditLog("decision", "{}"));
        assertTrue(e.getMessage().contains(FractalSqlEnterprise.NOT_LOADED), e.getMessage());
    }
}
