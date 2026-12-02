/*
 * WorkLimits.java: the work a call may do, and the ceiling each bound has.
 *
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

/**
 * The bounds on how much work one call may do, and the ceiling each of them has.
 *
 * <p>The engine holds these process-wide and reads them without a lock, so they are set once, when
 * the daemon starts, and every client of the process shares the result. A value that is not a
 * number, or one past the ceiling, leaves the default in place; 0 restores the default.
 *
 * <p>The defaults and the ceilings are the engine's, so a limit means the same thing here as it
 * does in the C ports.
 */
final class WorkLimits
{
    /** iterations x population_size x diffusion_factor x dim, per search. */
    static final long SEARCH_WORK = limit("FRACTALSQL_SEARCH_WORK_LIMIT", 1L << 31, 1L << 36);
    /** n_items x k, per subset optimisation. */
    static final long SUBSET_WORK = limit("FRACTALSQL_SUBSET_WORK_LIMIT", 1L << 24, 1L << 28);
    /** series length, per periodogram. */
    static final long PERIODOGRAM_SAMPLES = limit("FRACTALSQL_PERIODOGRAM_SAMPLES_LIMIT", 1L << 20, 1L << 22);
    /** n_bits x dim, per state fingerprint. */
    static final long FINGERPRINT_WORK = limit("FRACTALSQL_FINGERPRINT_WORK_LIMIT", 1L << 28, 1L << 32);

    private WorkLimits() {}

    private static long limit(String name, long dflt, long ceiling)
    {
        final String v = System.getenv(name);
        if (v == null || v.isEmpty()) {
            return dflt;
        }
        final long n;
        try {
            n = Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            Log.warn(name + " is not a number; the default limit stands");
            return dflt;
        }
        if (n == 0) {
            return dflt;
        }
        if (n < 0 || n > ceiling) {
            Log.warn(name + " is outside 0.." + ceiling + "; the default limit stands");
            return dflt;
        }
        return n;
    }
}
