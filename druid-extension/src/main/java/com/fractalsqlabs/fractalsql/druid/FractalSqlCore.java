/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.fractalsqlabs.fractalsql.core.CoreContext;
import com.fractalsqlabs.fractalsql.core.Tier;
import com.google.inject.Inject;
import com.google.inject.Singleton;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * The node's core context.
 *
 * <p>One context per node, held for the node's life. A database with
 * connections would hold one per connection and the whole session tier -- the Diversify
 * monitor, the search's refinement -- ran on it; a Druid node has no
 * connection, so the node's context is the closest honest equivalent,
 * and it is what makes {@code fractal_diversify_enable()} and the
 * searches that follow it talk to the same state.
 *
 * <p>The context is created on first use and never closed: the node
 * owns it, and the JVM's exit does the rest.
 */
@Singleton
public class FractalSqlCore {

    private final ReentrantLock lock = new ReentrantLock();

    /** Null before the context is created. */
    private volatile CoreContext context;

    @Inject
    public FractalSqlCore()
    {
    }

    /**
     * Runs a call on the node's context with the context locked. The engine documents a context as not thread-safe (it
     * mutates the monitor's state), and one context serves every query thread on the node: two concurrent diversify
     * calls would otherwise race. The state is deliberately node-wide, so a lock, not a context per thread, is the
     * faithful fix.
     */
    <T> T locked(Function<CoreContext, T> call)
    {
        final CoreContext shared = context();
        lock.lock();
        try {
            return call.apply(shared);
        } finally {
            lock.unlock();
        }
    }

    /**
     * The node's core context, created on first use.
     *
     * <p>The creation is guarded, so two threads racing for the first
     * search do not create two.
     */
    CoreContext context()
    {
        final CoreContext current = context;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (context == null) {
                context = CoreContext.openShared(Tier.SOVEREIGN);
            }
            return context;
        }
    }
}
