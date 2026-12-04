/*
 * WorkLimits.java: the work a call may do, and the ceiling each bound has.
 *
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.fractalsqlabs.fractalsql.core.Limit;

/**
 * The bounds on how much work one call may do.
 *
 * <p>The engine holds these process-wide and reads them without a lock, so they are set once, when
 * the extension loads, and every client of the broker shares the result. A value that is not a
 * number, or one past the ceiling, leaves the default in place; 0 restores the default.
 *
 * <p>The defaults and the ceilings are the engine's, so a limit means the same thing here as it
 * does in the C ports. The engine is told the host's value, so the bound this extension checks
 * before the work and the bound the engine checks are one number.
 */
final class WorkLimits {

    private WorkLimits() {
    }

    /** Applies the host's limits to the engine. Called once, when the extension loads. */
    static void apply() {
        apply(Limit.SEARCH_WORK, "FRACTALSQL_SEARCH_WORK_LIMIT");
        apply(Limit.SUBSET_WORK, "FRACTALSQL_SUBSET_WORK_LIMIT");
        apply(Limit.PERIODOGRAM_SAMPLES, "FRACTALSQL_PERIODOGRAM_SAMPLES_LIMIT");
        apply(Limit.FINGERPRINT_WORK, "FRACTALSQL_FINGERPRINT_WORK_LIMIT");
        apply(Limit.GEOMETRY_WORK, "FRACTALSQL_GEOMETRY_WORK_LIMIT");
        buildRecords();
        System.err.println("fractalsql: work limits in force: search work " + Limit.SEARCH_WORK.value()
                + ", subset work " + Limit.SUBSET_WORK.value()
                + ", periodogram samples " + Limit.PERIODOGRAM_SAMPLES.value()
                + ", fingerprint work " + Limit.FINGERPRINT_WORK.value()
                + ", geometry work " + Limit.GEOMETRY_WORK.value());
    }

    /** One limit, from the environment. The value the engine holds afterwards is in force. */
    private static void apply(Limit limit, String name) {
        final String v = System.getenv(name);
        if (v == null || v.isEmpty()) {
            return;
        }
        final long n;
        try {
            n = Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            System.err.println("fractalsql: " + name + " is not a number; the default limit stands");
            return;
        }
        if (n == 0) {
            limit.set(0);
            return;
        }
        if (n < 0 || Long.compareUnsigned(n, limit.ceiling()) > 0) {
            System.err.println("fractalsql: " + name + " is outside 0.." + limit.ceiling()
                    + "; the default limit stands");
            return;
        }
        limit.set(n);
    }

    /** The limit in force for a state fingerprint: n_bits x dim. */
    static long fingerprintWork() {
        return Limit.FINGERPRINT_WORK.value();
    }

    /**
     * The records of the limits that are not their defaults, waiting to be written to the
     * daemon's ledger.
     *
     * <p>The broker applies the limits when it loads, which is before the daemon may be
     * reachable, so a record waits for a call that reaches it. One record per limit, each the
     * shape the other hosts write.
     */
    private static final java.util.ArrayDeque<String> PENDING = new java.util.ArrayDeque<>();

    /** The next record to write, or null when there is none. */
    static synchronized String nextRecord() {
        return PENDING.peek();
    }

    /** The record has been written. */
    static synchronized void recorded() {
        PENDING.poll();
    }

    /** The records of the limits that differ from their defaults. */
    private static synchronized void buildRecords() {
        for (Limit limit : new Limit[] {Limit.SEARCH_WORK, Limit.SUBSET_WORK,
                Limit.PERIODOGRAM_SAMPLES, Limit.FINGERPRINT_WORK, Limit.GEOMETRY_WORK}) {
            final long value = limit.value();
            if (value == limit.defaultValue()) {
                continue;
            }
            PENDING.add("{\"limit\":\"" + limit.name().toLowerCase(java.util.Locale.ROOT)
                    + "\",\"value\":" + value
                    + ",\"default\":" + limit.defaultValue()
                    + ",\"ceiling\":" + limit.ceiling() + "}");
        }
    }
}
