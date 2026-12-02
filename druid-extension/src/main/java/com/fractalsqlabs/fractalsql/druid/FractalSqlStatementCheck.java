/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlInsert;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.util.SqlBasicVisitor;
import org.apache.druid.sql.calcite.parser.DruidSqlParser;

import java.util.Locale;

/**
 * What a model-written statement may not contain, read with Druid's own SQL parser.
 *
 * <p>The parser that will run the statement is the one that reads it here, so however a name is spelled, quoted or
 * escaped, this sees the name Druid sees.
 */
final class FractalSqlStatementCheck {

    private FractalSqlStatementCheck() {}

    /** Why the statement may not run, or null when nothing in it forbids it. */
    static String refusal(String sql)
    {
        return find(sql, FractalSqlAccess.Need.MANAGE,
                "(...), a function that changes state or reaches outside the database, which generated SQL may not do");
    }

    /** Why a statement to be run under auto_execute = strict may not, or null when it does not call the model. */
    static String modelRefusal(String sql)
    {
        return find(sql, FractalSqlAccess.Need.USE,
                "(...), which calls the model; druid.fractalsql.auto_execute = strict does not permit that in a statement "
                        + "to be run");
    }

    private static String find(String sql, FractalSqlAccess.Need sought, String why)
    {
        final SqlNode statement;
        try {
            statement = DruidSqlParser.parse(sql, false).getMainStatement();
        } catch (RuntimeException e) {
            return "Druid could not parse the statement: " + e.getMessage();
        }
        if (!(statement instanceof SqlInsert) && !statement.isA(SqlKind.QUERY) && statement.getKind() != SqlKind.WITH) {
            return "only a query or a write is permitted, not " + statement.getKind();
        }
        final String[] found = new String[1];
        statement.accept(new SqlBasicVisitor<Void>() {
            @Override
            public Void visit(SqlCall call)
            {
                note(call.getOperator().getName());
                return super.visit(call);
            }

            @Override
            public Void visit(SqlIdentifier identifier)
            {
                // A function written without parentheses is read as a name.
                identifier.names.forEach(this::note);
                return null;
            }

            private void note(String name)
            {
                String upper = name.toUpperCase(Locale.ROOT);
                // The JDBC escape, {fn name(...)}, names its operator with the braces around it.
                if (upper.startsWith("{FN ")) {
                    upper = upper.substring(4).replace("}", "").trim();
                }
                if (sought == FractalSqlAccess.Need.MANAGE && "EXTERN".equals(upper)
                        || FractalSqlAccess.needOf(upper) == sought) {
                    found[0] = upper;
                }
            }
        });
        return found[0] == null ? null : "statement calls " + found[0].toLowerCase(Locale.ROOT) + why;
    }
}
