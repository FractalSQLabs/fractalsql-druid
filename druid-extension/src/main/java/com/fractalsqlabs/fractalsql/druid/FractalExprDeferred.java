/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import org.apache.druid.math.expr.Expr;
import org.apache.druid.math.expr.ExprEval;
import org.apache.druid.math.expr.ExpressionType;
import org.apache.druid.query.cache.CacheKeyBuilder;

/**
 * A guarded function that runs only when a query runs.
 *
 * <p>Druid takes an expression function to be free of effects: while it parses an expression it evaluates every
 * extension function whose arguments are all constants, one with no arguments included. That would reset a ledger, drop
 * an index or call the model provider while a statement is merely being planned or explained. Druid recognizes such
 * functions by their type, so a guarded one is handed to it as a plain expression around the real one.
 */
final class FractalExprDeferred implements Expr {

    private final FractalExpr call;

    FractalExprDeferred(FractalExpr call)
    {
        this.call = call;
    }

    @Override
    public ExprEval eval(ObjectBinding bindings)
    {
        return call.eval(bindings);
    }

    @Override
    public String stringify()
    {
        return call.stringify();
    }

    @Override
    public Expr visit(Shuttle shuttle)
    {
        // The macro builds the visited call again, wrapped in the same way.
        return call.visit(shuttle);
    }

    @Override
    public BindingAnalysis analyzeInputs()
    {
        return call.analyzeInputs();
    }

    @Override
    public ExpressionType getOutputType(InputBindingInspector inspector)
    {
        return call.getOutputType(inspector);
    }

    @Override
    public void decorateCacheKeyBuilder(CacheKeyBuilder builder)
    {
        call.decorateCacheKeyBuilder(builder);
    }

    @Override
    public byte[] getCacheKey()
    {
        return call.getCacheKey();
    }

    @Override
    public boolean equals(Object other)
    {
        return other instanceof FractalExprDeferred && call.equals(((FractalExprDeferred) other).call);
    }

    @Override
    public int hashCode()
    {
        return call.hashCode();
    }

    @Override
    public String toString()
    {
        return call.toString();
    }
}
