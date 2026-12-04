/*
 * WorkLimits.java: the work a call may do, and the ceiling each bound has.
 *
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.Limit;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * The bounds on how much work one call may do.
 *
 * <p>The engine holds these process-wide and reads them without a lock, so they are set once, when
 * the daemon starts, and every client of the process shares the result. A limit may be changed
 * with a reload, and the change is recorded in the audit ledger.
 *
 * <p>The defaults and the ceilings are the engine's, so a limit means the same thing here as it
 * does in the C ports. The engine is told the host's value, so the bound this daemon checks
 * before the work and the bound the engine checks are one number.
 */
final class WorkLimits
{
    private WorkLimits() {}

    /**
     * Puts the limits in force.
     *
     * <p>The value is the one in the configuration, which is the file's when it names one and the
     * daemon's environment otherwise. A value that is not a number, or one past the ceiling,
     * leaves the limit as it stands; 0 restores the default.
     */
    static void apply(Settings settings)
    {
        apply(Limit.SEARCH_WORK, settings.searchWorkLimit(), "search_work");
        apply(Limit.SUBSET_WORK, settings.subsetWorkLimit(), "subset_work");
        apply(Limit.PERIODOGRAM_SAMPLES, settings.periodogramSamplesLimit(), "periodogram_samples");
        apply(Limit.FINGERPRINT_WORK, settings.fingerprintWorkLimit(), "fingerprint_work");
        apply(Limit.GEOMETRY_WORK, settings.geometryWorkLimit(), "geometry_work");
    }

    /** One limit, from the configuration. The value the engine holds afterwards is in force. */
    private static void apply(Limit limit, String value, String name)
    {
        if (value == null || value.isEmpty()) {
            return;
        }
        final long n;
        try {
            n = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            Log.warn("the " + name + " limit is not a number; the limit in force stands");
            return;
        }
        if (n == 0) {
            set(limit, limit.defaultValue(), name);
            return;
        }
        if (n < 0 || Long.compareUnsigned(n, limit.ceiling()) > 0) {
            Log.warn("the " + name + " limit is outside 0.." + limit.ceiling() + "; the limit in force stands");
            return;
        }
        set(limit, n, name);
    }

    /**
     * Sets a limit, and records the change.
     *
     * <p>A limit left at its default is not a change worth a record; one that differs is, because
     * it decides how much work the process will do. The record goes to the audit ledger where
     * there is one; the log line above is the trail where there is not.
     *
     * <p>The record waits for the enterprise tier, which loads on first use: the daemon is
     * configured with the tier at start-up, but the ledger it keeps is opened when the tier is
     * first called. So the record is held here and written with the first audit entry, which is
     * where the oldest thing to say belongs.
     */
    private static void set(Limit limit, long value, String name)
    {
        if (Long.compareUnsigned(limit.value(), value) == 0) {
            return;
        }
        limit.set(value);
        Log.info("the " + name + " limit is now " + value + " (the default is " + limit.defaultValue()
                + ", the ceiling is " + limit.ceiling() + ")");
        PENDING.add("{\"type\":\"work_limit\",\"entry\":{\"limit\":\"" + name + "\",\"value\":"
                + value + ",\"default\":" + limit.defaultValue() + ",\"ceiling\":" + limit.ceiling() + "}}");
    }

    /** The records of the limits that are not their defaults, waiting for the tier to hold them. */
    private static final java.util.ArrayDeque<String> PENDING = new java.util.ArrayDeque<>();

    /**
     * Writes the pending records, once the enterprise tier is there to keep the ledger.
     *
     * <p>Called before every record the ledger takes, so the configuration record is the oldest
     * thing in the chain. A tier that is not loaded yet leaves the records where they are: the
     * next record writes them.
     */
    static synchronized void flush()
    {
        if (PENDING.isEmpty() || !Enterprise.loaded()) {
            return;
        }
        while (!PENDING.isEmpty()) {
            final String record = PENDING.poll();
            try {
                LedgerFile.INSTANCE.writeEntry(2, AuditRedaction.apply(record.getBytes(StandardCharsets.US_ASCII)));
            } catch (IOException | RuntimeException e) {
                Log.warn("the work limit record was not written: " + e.getMessage());
            }
        }
    }

    /** The limit in force for a search: iterations x population_size x diffusion_factor x dim. */
    static long searchWork()
    {
        return Limit.SEARCH_WORK.value();
    }

    /** The limit in force for a subset optimisation: n_items x k. */
    static long subsetWork()
    {
        return Limit.SUBSET_WORK.value();
    }

    /** The limit in force for a periodogram: the series length. */
    static long periodogramSamples()
    {
        return Limit.PERIODOGRAM_SAMPLES.value();
    }

    /** The limit in force for a state fingerprint: n_bits x dim. */
    static long fingerprintWork()
    {
        return Limit.FINGERPRINT_WORK.value();
    }

    /** The limits in force, one per line, for the start-up log. */
    static String describe()
    {
        return "search work " + searchWork()
                + ", subset work " + subsetWork()
                + ", periodogram samples " + periodogramSamples()
                + ", fingerprint work " + fingerprintWork()
                + ", geometry work " + Limit.GEOMETRY_WORK.value();
    }
}
