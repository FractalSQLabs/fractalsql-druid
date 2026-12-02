/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import org.apache.calcite.sql.SqlOperator;
import org.apache.druid.math.expr.Expr;
import org.apache.druid.math.expr.ExprMacroTable;
import org.apache.druid.math.expr.InputBindings;
import org.apache.druid.math.expr.Parser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditRegressionTest {

    @Test
    void aGeneratedStatementMayNotChangeStateHoweverTheNameIsWritten()
    {
        for (String refused : new String[] {
                "SELECT fractal_lock_destructive()",
                "SELECT U&\"fractal\\005Flock_destructive\"()",
                "SELECT u&\"fractal!005Fledger_reset_hard\" UESCAPE '!' ()",
                "SELECT \"FRACTAL_INDEX_DROP\"('x')",
                "SELECT Fractal_Index_Rebuild /* c */ ('x')",
                "SELECT \"druid\".fractal_config_reset('s')",
                "SELECT 1 FROM t WHERE a IN (SELECT fractal_config_set('model', 'x', 's'))",
                "WITH w AS (SELECT fractal_audit_log('x') AS a) SELECT * FROM w",
                "SELECT a FROM t UNION ALL SELECT fractal_diversify_enable()",
                "SELECT CASE WHEN 1 = 1 THEN fractal_ledger_flush() END",
                "SELECT {fn fractal_config_reset('s')}",
                "INSERT INTO u SELECT * FROM TABLE(EXTERN('{}', '{}', '[]')) PARTITIONED BY ALL",
                "SET sqlTimeZone = 'UTC'; SELECT 1",
                "EXPLAIN PLAN FOR SELECT 1",
                "SELECT (",
        }) {
            assertNotNull(FractalSqlStatementCheck.refusal(refused), refused);
        }
        for (String allowed : new String[] {
                "SELECT COUNT(*) FROM \"t\"",
                "WITH w AS (SELECT a FROM t) SELECT * FROM w ORDER BY a LIMIT 3",
                "SELECT 'fractal_lock_destructive()' AS \"note\" FROM t",
                "SELECT fractal_edition(), fractal_reason('p', a) FROM t",
        }) {
            assertNull(FractalSqlStatementCheck.refusal(allowed), allowed);
        }
    }

    private static Expr parse(FractalSqlSessions sessions, String text)
    {
        final Properties props = new Properties();
        final FractalSqlConfig config = new FractalSqlConfig(() -> props);
        final FractalExprMacro macro = new FractalExprMacro() {
            @Override
            protected FractalFn.Spec spec()
            {
                return FractalFn.byName("FRACTAL_ISOLATE_BACKGROUND");
            }

            @Override
            protected FractalExpr create(FractalFn.Spec spec, List<Expr> a)
            {
                return new FractalExpr(this, spec, a, null, config, sessions, null, null, null);
            }
        };
        return Parser.parse(text, new ExprMacroTable(List.of(macro)));
    }

    @Test
    void parsingAnExpressionDoesNotRunAFunctionThatHasEffects()
    {
        for (String text : new String[] {
                "fractal_isolate_background(7)",
                "concat(fractal_isolate_background(7), 'x')",
                "fractal_isolate_background(3 + 4)",
                "nvl(fractal_isolate_background(7), 1) + 1",
        }) {
            final FractalSqlSessions sessions = new FractalSqlSessions();
            final Expr expr = parse(sessions, text);
            assertEquals(Set.of(), sessions.isolated(), "run while parsing: " + text);
            parse(sessions, expr.stringify());
            assertEquals(Set.of(), sessions.isolated(), "run while parsing again: " + text);
            expr.eval(InputBindings.nilBindings());
            assertEquals(Set.of("7"), sessions.isolated(), text);
        }
    }

    @Test
    void thePlannerDoesNotEvaluateAGuardedCallItself() throws Exception
    {
        for (Class<? extends org.apache.druid.sql.calcite.expression.SqlOperatorConversion> c
                : com.fractalsqlabs.fractalsql.druid.fn.FractalFnBindings.CONVERSIONS) {
            final SqlOperator op = c.getDeclaredConstructor().newInstance().calciteOperator();
            assertEquals(FractalSqlAccess.needOf(op.getName()) == null, op.isDeterministic(), op.getName());
        }
    }

    @Test
    void aMetadataFilterOfAnyLengthIsAnsweredWithARefusalAtWorst()
    {
        assertTrue(FractalSqlAgents.structuredFilter("c = '" + "x".repeat(1000) + "'").endsWith("x'"));
        for (int length : new int[] {3000, 100000}) {
            assertThrows(IllegalArgumentException.class,
                    () -> FractalSqlAgents.structuredFilter("c = '" + "x".repeat(length) + "'"));
        }
    }

    @Test
    void twoQueryVectorsWithOneShortHashHaveTheirOwnCacheKeys()
    {
        final double[] one = {1.0, 2.0};
        final double[] other = {Double.longBitsToDouble(Double.doubleToLongBits(1.0) + 1),
                Double.longBitsToDouble(Double.doubleToLongBits(2.0) | 0x7FFFFFE1L)};
        assertEquals(java.util.Arrays.hashCode(one), java.util.Arrays.hashCode(other));
        assertFalse(java.util.Arrays.equals(new FractalSearchAggregatorFactory("n", "c", one).getCacheKey(),
                new FractalSearchAggregatorFactory("n", "c", other).getCacheKey()));
    }
}
