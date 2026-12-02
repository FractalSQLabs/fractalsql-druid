/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cooperative cancellation. A long loop asks, at its boundaries, whether the
 * call running on its thread has been cancelled.
 */
final class Cancel {

    /** The flag of the call running on each thread. */
    private static final ThreadLocal<AtomicBoolean[]> ACTIVE = ThreadLocal.withInitial(() -> new AtomicBoolean[1]);

    private Cancel() {}

    static void enter(AtomicBoolean flag)
    {
        ACTIVE.get()[0] = flag;
    }

    static void leave()
    {
        ACTIVE.get()[0] = null;
    }

    /** True when the running call should stop. */
    static boolean requested()
    {
        final AtomicBoolean flag = ACTIVE.get()[0];
        return flag != null && flag.get();
    }

    /** Fails the running call if it has been cancelled. */
    static void check() throws Udf.Failed
    {
        if (requested()) {
            throw new Udf.Failed("fractalsql: interrupted");
        }
    }
}
