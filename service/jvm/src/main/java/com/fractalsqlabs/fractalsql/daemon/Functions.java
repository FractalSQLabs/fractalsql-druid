/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Every function the daemon serves. The names and result kinds come from
 * {@code protocol/functions.def}, through the generated {@code FunctionTable};
 * the daemon refuses to start unless each name there has exactly one body.
 */
final class Functions {

    /** A function: its result kind and how a statement of it is opened. */
    record Entry(Udf.Kind kind, Udf.Opener opener) {}

    private final Map<String, Udf.Kind> table = new LinkedHashMap<>();
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    private Functions()
    {
        for (String[] row : FunctionTable.ROWS) {
            table.put(row[0], Udf.Kind.valueOf(row[1]));
        }
    }

    void add(String name, Udf.Opener opener)
    {
        final Udf.Kind kind = table.get(name);
        if (kind == null || entries.put(name, new Entry(kind, opener)) != null) {
            throw new IllegalStateException("function " + name + " is not in the table, or has two bodies");
        }
    }

    Entry get(String name)
    {
        return entries.get(name);
    }

    static Functions all()
    {
        final Functions f = new Functions();
        SearchFunctions.register(f);
        AnalyticsFunctions.register(f);
        VectorFunctions.register(f);
        CognitionFunctions.register(f);
        TextSqlFunctions.register(f);
        ConfigFunctions.register(f);
        SessionFunctions.register(f);
        EnterpriseFunctions.register(f);
        IndexFunctions.register(f);
        if (f.entries.size() != f.table.size()) {
            final var missing = new java.util.ArrayList<>(f.table.keySet());
            missing.removeAll(f.entries.keySet());
            throw new IllegalStateException("functions without a body: " + missing);
        }
        return f;
    }
}
