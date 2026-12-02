/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResourceLimitsTest {

    private static FractalSqlConfig config(String... pairs)
    {
        final Properties props = new Properties();
        for (int i = 0; i < pairs.length; i += 2) {
            props.setProperty("druid.fractalsql." + pairs[i], pairs[i + 1]);
        }
        return new FractalSqlConfig(() -> props);
    }

    /** A service whose datasource holds so many rows, answering as Druid would under the statement's limit. */
    private static FractalSqlService service(FractalSqlConfig config, int held, List<String> asked)
    {
        return new FractalSqlService(config, null, Properties::new) {
            @Override
            public List<Map<String, Object>> query(String sql)
            {
                asked.add(sql);
                final int at = sql.lastIndexOf("\nLIMIT ");
                final int rows = at < 0 ? held : (int) Math.min(held, Long.parseLong(sql.substring(at + 7)));
                final List<Map<String, Object>> out = new ArrayList<>();
                for (int i = 0; i < rows; i++) {
                    out.add(Map.of("v", "[1.0,2.0]"));
                }
                return out;
            }
        };
    }

    @Test
    void aSearchReadsNoMoreRowsThanTheCeiling() throws Exception
    {
        assertEquals(1_000_000, config().operatorLong("search.max_rows"));
        final List<String> asked = new ArrayList<>();
        final FractalSqlConfig five = config("search.max_rows", "5");
        assertEquals(5, service(five, 5, asked).corpusRows("t", "v", null, null).size());
        assertTrue(asked.get(0).endsWith("\nLIMIT 6"), asked.get(0));
        final IllegalArgumentException why = assertThrows(IllegalArgumentException.class,
                () -> service(five, 900, asked).corpusRows("t", "v", null, "\"a\" = 'b'"));
        assertTrue(why.getMessage().contains("/fractalsql/index") && why.getMessage().contains("search.max_rows"),
                why.getMessage());
        assertTrue(asked.get(1).endsWith("WHERE \"a\" = 'b'\nLIMIT 6"), asked.get(1));
        assertEquals(900, service(config("search.max_rows", "0"), 900, asked).corpusRows("t", "v", null, null).size());
        assertFalse(asked.get(2).contains("LIMIT"), asked.get(2));
        assertThrows(IllegalArgumentException.class,
                () -> service(five, 6, asked).searchTelemetry("t", "v", null, "[1,2]", 3));
    }

    @Test
    void aFurtherColumnIsReadBesideEachRow() throws Exception
    {
        final List<String> asked = new ArrayList<>();
        final FractalSqlService service = new FractalSqlService(config(), null, Properties::new) {
            @Override
            public List<Map<String, Object>> query(String sql)
            {
                asked.add(sql);
                return List.of(Map.of("v", "[1.0,2.0]", "id", 7, "na\"me", "seven"));
            }
        };
        final Object[] row = service.corpusRows("t", "v", "id", null, "na\"me").get(0);
        assertEquals(7, row[1]);
        assertEquals("seven", row[2]);
        assertTrue(asked.get(0).startsWith("SELECT \"v\", \"id\", \"na\"\"me\" FROM \"t\""), asked.get(0));
        assertEquals(7, service.corpusRows("t", "v", "id", null, "id").get(0)[2]);
        assertTrue(asked.get(1).startsWith("SELECT \"v\", \"id\" FROM \"t\""), asked.get(1));
        assertEquals(2, service.corpusRows("t", "v", "id", null).get(0).length);
    }

    private static InputStream bytes(String text)
    {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void read(FractalSqlReads reads, String answer, List<Object> kept, int stopAt) throws Exception
    {
        reads.rows(bytes(answer), new ObjectMapper(), Object.class, row -> {
            if (kept.size() == stopAt) {
                return FractalSqlReads.Take.STOP;
            }
            kept.add(row);
            return FractalSqlReads.Take.KEEP;
        });
    }

    @Test
    void whatIsKeptOfAnAnswerIsCountedInBytes() throws Exception
    {
        final String wide = "[{\"v\":\"" + "1,".repeat(2000) + "1\"}]";
        final String narrow = "[{\"v\":1},{\"v\":2},{\"v\":3}]\n";
        final FractalSqlReads reads = new FractalSqlReads(3000);
        final List<Object> kept = new ArrayList<>();
        // One long row passes the ceiling that several short ones stay under.
        read(reads, narrow, kept, 100);
        assertEquals(3, kept.size());
        assertEquals(0, reads.held(), "outside a request nothing stays counted");
        final IllegalStateException why = assertThrows(IllegalStateException.class,
                () -> read(reads, wide, new ArrayList<>(), 100));
        assertTrue(why.getMessage().contains("read.max_bytes"), why.getMessage());
        assertEquals(0, reads.held());
        // Within a request the count stays until the request ends, and what is skipped is never counted.
        try (FractalSqlReads.Hold request = reads.hold()) {
            for (int i = 0; i < 6; i++) {
                read(reads, narrow, new ArrayList<>(), 100);
            }
            assertTrue(reads.held() > 18 * FractalSqlReads.ROW_COST, "held " + reads.held());
            assertThrows(IllegalStateException.class, () -> {
                for (int i = 0; i < 10; i++) {
                    read(reads, narrow, new ArrayList<>(), 100);
                }
            });
            reads.rows(bytes(wide), new ObjectMapper(), Object.class, row -> FractalSqlReads.Take.SKIP);
            // Another request, on another thread, shares the ceiling.
            final Throwable[] other = new Throwable[1];
            final Thread thread = new Thread(() -> {
                try (FractalSqlReads.Hold second = reads.hold()) {
                    for (int i = 0; i < 10; i++) {
                        read(reads, narrow, new ArrayList<>(), 100);
                    }
                } catch (Exception e) {
                    other[0] = e;
                }
            });
            thread.start();
            thread.join();
            assertTrue(other[0] instanceof IllegalStateException, String.valueOf(other[0]));
        }
        assertEquals(0, reads.held());
        // Stopping leaves the rest unread, and an answer cut short is not taken for a whole one.
        final List<Object> two = new ArrayList<>();
        read(reads, narrow, two, 2);
        assertEquals(2, two.size());
        for (String cut : new String[] {"[{\"v\":1},", "[{\"v\":1}", "[", "", "{\"error\":\"x\"}", "[{\"v\":"}) {
            assertThrows(IllegalStateException.class,
                    () -> read(reads, cut, new ArrayList<>(), 100), cut);
        }
        read(new FractalSqlReads(0), wide, new ArrayList<>(), 100);
        assertEquals(Runtime.getRuntime().maxMemory() / 8, config().readMaxBytes());
        assertEquals(77, config("read.max_bytes", "77").readMaxBytes());
    }

    @Test
    void aGeneratedStatementsRowsAreCutAtTheCeiling() throws Exception
    {
        final FractalSqlService service = new FractalSqlService(config("agent.max_result_rows", "4"), null,
                Properties::new) {
            @Override
            void forEachRow(String sql, FractalSqlReads.Handler<Map<String, Object>> handler) throws Exception
            {
                for (int i = 0; i < Integer.parseInt(sql); i++) {
                    if (handler.accept(Map.of("i", i)) == FractalSqlReads.Take.STOP) {
                        return;
                    }
                }
            }
        };
        final AtomicBoolean truncated = new AtomicBoolean();
        assertEquals(4, service.generatedRows("4", truncated).size());
        assertFalse(truncated.get());
        assertEquals(4, service.generatedRows("900", truncated).size());
        assertTrue(truncated.get());
    }

    @Test
    void aLimitThatCannotBeMeantStopsTheNode()
    {
        for (String name : new String[] {"search.max_rows", "index.max_spool_bytes", "agent.max_result_rows",
                "read.max_bytes"}) {
            assertThrows(IllegalArgumentException.class, () -> config(name, "-1"), name);
            assertThrows(IllegalArgumentException.class, () -> config(name, "many"), name);
            config(name, "0");
        }
    }

    @Test
    void onlyTheLatestResultsStaySetAside()
    {
        final FractalSqlSessions sessions = new FractalSqlSessions();
        for (int i = 0; i < FractalSqlSessions.MAX_ISOLATED + 5; i++) {
            sessions.isolate(i);
        }
        sessions.isolate(7);
        for (int i = 5; i < 8; i++) {
            sessions.isolate(FractalSqlSessions.MAX_ISOLATED + i);
        }
        assertEquals(10_000, sessions.isolated().size());
        assertFalse(sessions.isolated().contains("6") || sessions.isolated().contains("8"));
        assertTrue(sessions.isolated().contains("7"), "set aside again, so among the latest");
        assertEquals(10_000, sessions.reset("isolated"));
        assertTrue(sessions.isolated().isEmpty());
    }

    private static JsonNode capped(FractalSqlConfig config, String asked) throws Exception
    {
        return new ObjectMapper().readTree(config.cappedSearchParams(asked));
    }

    @Test
    void aCallerMayAskForLessThanTheOperatorsSearchBudgetButNotMore() throws Exception
    {
        final FractalSqlConfig config = config("search.max_generation", "12", "search.population_size", "20",
                "search.maximum_diffusion", "3");
        for (String more : new String[] {
                "{\"iterations\":100000,\"population_size\":10000,\"diffusion_factor\":100}",
                "\"max_generation\":100000,\"population_size\":1e9,\"maximum_diffusion\":99",
                "{\"popul\\u0061tion_size\":5000,\"iter\\u0061tions\":5000,\"diffusion_factor\":5000}",
                "{\"iterations\":1,\"iterations\":100000,\"population_size\":99999999999999999999,"
                        + "\"diffusion_factor\":50}"}) {
            final JsonNode got = capped(config, more);
            assertEquals(12, got.get("iterations").asLong(), more);
            assertEquals(20, got.get("population_size").asLong(), more);
            assertEquals(3, got.get("diffusion_factor").asLong(), more);
            assertFalse(got.has("max_generation") || got.has("maximum_diffusion"), more);
        }
        final JsonNode less = capped(config, "{\"max_generation\":4,\"population_size\":6,\"maximum_diffusion\":1}");
        assertEquals(4, less.get("iterations").asLong());
        assertEquals(6, less.get("population_size").asLong());
        assertEquals(1, less.get("diffusion_factor").asLong());
        // Nothing asked: the engine's own defaults, still under the operator's budget.
        final JsonNode none = capped(config, null);
        assertEquals(12, none.get("iterations").asLong());
        assertEquals(20, none.get("population_size").asLong());
        assertEquals(2, none.get("diffusion_factor").asLong());
        // What is not about cost passes; what makes this an exploration is not the caller's to change.
        final JsonNode other = capped(config, "{\"seed\":7,\"mmr_lambda\":0.2,\"walk\":0.9,\"return_population\":false}");
        assertEquals(7, other.get("seed").asInt());
        assertEquals(0.2, other.get("mmr_lambda").asDouble());
        assertEquals(0, other.get("walk").asInt());
        assertTrue(other.get("return_population").asBoolean());
        assertEquals(8, capped(config("search.params", "{\"population_size\":8}"), "{\"population_size\":80}")
                .get("population_size").asLong());
        for (String bad : new String[] {"[1]", "{", "\"population_size\":"}) {
            assertThrows(IllegalArgumentException.class, () -> config.cappedSearchParams(bad), bad);
        }
    }

    @Test
    void onlyTheLatestFeedbackReportsAreKept()
    {
        final FractalSqlSessions sessions = new FractalSqlSessions();
        final int extra = 25;
        for (int i = 0; i < FractalSqlSessions.MAX_FEEDBACK + extra; i++) {
            sessions.reportFeedback(i, "positive", 1);
        }
        assertEquals(10_000, sessions.feedback().size());
        assertEquals((long) extra, sessions.feedback().get(0).get("id"));
        assertEquals(3 * 10_000, sessions.overrides("feedback").size());
        // A document reported more than once keeps its count while any of its reports is kept.
        sessions.clearFeedback();
        sessions.reportFeedback(1, "positive", 1);
        sessions.reportFeedback(1, "negative", 1);
        for (int i = 0; i < FractalSqlSessions.MAX_FEEDBACK - 1; i++) {
            sessions.reportFeedback(100 + i, "positive", 1);
        }
        assertEquals("1", sessions.get("feedback", "feedback.1"));
        sessions.reportFeedback(99, "positive", 1);
        assertEquals(null, sessions.get("feedback", "feedback.1"));
        sessions.clearFeedback();
        assertTrue(sessions.feedback().isEmpty() && sessions.overrides("feedback").isEmpty());
    }
}
