/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.CoreContext;

import java.util.HashSet;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The engine context of each session, addressed by the id a caller passes
 * (by convention its connection id), so that one session's diversity settings
 * and feedback never reach another's results.
 *
 * <p>A function has no way to learn that its session ended, so the registry is
 * bounded: the least recently used idle entry goes when it is full, and entries
 * idle for six hours are swept. An entry in use is never removed. A search holds
 * its entry exclusively; the other calls hold it shared, and take turns on the
 * context itself.
 */
final class Sessions {

    private static final int MAX_ENTRIES = 4096;
    private static final long IDLE_NANOS = 6L * 3600 * 1_000_000_000L;
    private static final int SWEEP_SCAN = 8;
    private static final int LOCKED_MAX = 16384;

    private static final class Entry {
        CoreContext context;
        int references;
        int shared;
        boolean busy;
        boolean partialFail;
        boolean diversify;
        boolean retentionApplied;
        long lastUsed;

        boolean idle()
        {
            return references == 0 && !busy;
        }
    }

    /** Least recently used first. */
    private static final LinkedHashMap<Long, Entry> ENTRIES = new LinkedHashMap<>();

    private static final HashSet<Long> LOCKED = new HashSet<>();
    private static final ArrayDeque<Long> LOCKED_ORDER = new ArrayDeque<>();

    private Sessions() {}

    /** An exclusive hold: the context, or none because it is busy or the registry is full. */
    record Lease(CoreContext context, boolean busy) {}

    private static void destroy(Entry e)
    {
        if (e.context != null) {
            e.context.close();
        }
    }

    private static void sweep()
    {
        final long now = System.nanoTime();
        final Iterator<Entry> it = ENTRIES.values().iterator();
        for (int i = 0; i < SWEEP_SCAN && it.hasNext(); i++) {
            final Entry e = it.next();
            if (e.idle() && now - e.lastUsed >= IDLE_NANOS) {
                it.remove();
                destroy(e);
            }
        }
    }

    private static boolean evictOne()
    {
        final Iterator<Entry> it = ENTRIES.values().iterator();
        while (it.hasNext()) {
            final Entry e = it.next();
            if (e.idle()) {
                it.remove();
                destroy(e);
                return true;
            }
        }
        return false;
    }

    /** The session's entry with one more reference, creating it if needed; null when there is no room. */
    private static Entry take(long id)
    {
        Entry e = ENTRIES.remove(id);
        if (e == null) {
            if (ENTRIES.size() >= MAX_ENTRIES && !evictOne()) {
                return null;
            }
            e = new Entry();
        }
        e.references++;
        e.lastUsed = System.nanoTime();
        ENTRIES.put(id, e);
        return e;
    }

    private static CoreContext context(Entry e)
    {
        if (e.context == null) {
            e.context = CoreContext.openShared(Enterprise.storage());
        }
        return e.context;
    }

    /**
     * The session's context for a settings or ledger call, or null when a search
     * holds it or there is no room. Callers synchronize on the context, and must
     * {@link #release} it.
     */
    static synchronized CoreContext acquire(long id)
    {
        sweep();
        final Entry held = ENTRIES.get(id);
        if (held != null && held.busy) {
            return null;
        }
        final Entry e = take(id);
        if (e == null) {
            return null;
        }
        final CoreContext context = context(e);
        if (!e.retentionApplied && Enterprise.applyRetention(context)) {
            e.retentionApplied = true;
        }
        e.shared++;
        return context;
    }

    static synchronized void release(long id)
    {
        final Entry e = ENTRIES.get(id);
        if (e != null) {
            if (e.shared > 0) {
                e.shared--;
            }
            if (e.references > 0) {
                e.references--;
            }
        }
    }

    /** The session's context for a search, to itself. Pair with {@link #releaseExclusive}. */
    static synchronized Lease acquireExclusive(long id)
    {
        sweep();
        final Entry held = ENTRIES.get(id);
        if (held != null && (held.busy || held.shared > 0)) {
            return new Lease(null, true);
        }
        final Entry e = take(id);
        if (e == null) {
            return new Lease(null, false);
        }
        e.busy = true;
        return new Lease(context(e), false);
    }

    static synchronized void releaseExclusive(long id)
    {
        final Entry e = ENTRIES.get(id);
        if (e != null) {
            e.busy = false;
            if (e.references > 0) {
                e.references--;
            }
        }
    }

    /** The session's entry, creating one that nobody holds. */
    private static Entry entry(long id)
    {
        Entry e = ENTRIES.get(id);
        if (e == null) {
            e = take(id);
            if (e != null) {
                e.references--;
            }
        }
        return e;
    }

    /** Records whether the session's agents keep partial results when the model endpoint fails. */
    static synchronized void setPartialFail(long id, boolean on)
    {
        final Entry e = entry(id);
        if (e != null) {
            e.partialFail = on;
        }
    }

    static synchronized boolean partialFail(long id)
    {
        final Entry e = ENTRIES.get(id);
        return e != null && e.partialFail;
    }

    /** Records whether the diversity monitor is on, which the engine cannot be asked. */
    static synchronized void setDiversify(long id, boolean on)
    {
        final Entry e = entry(id);
        if (e != null) {
            e.diversify = on;
        }
    }

    static synchronized boolean diversify(long id)
    {
        final Entry e = ENTRIES.get(id);
        return e != null && e.diversify;
    }

    /** Drops the session's entry now, unless a call is using it. */
    static synchronized void close(long id)
    {
        final Entry e = ENTRIES.get(id);
        if (e != null && e.idle()) {
            ENTRIES.remove(id);
            destroy(e);
        }
    }

    /**
     * Refuses the destructive ledger calls for this id from now on. Nothing undoes
     * it, and it outlives the session's entry. When very many ids are locked the
     * oldest, long gone, is forgotten.
     */
    static synchronized void lockDestructive(long id)
    {
        if (LOCKED.add(id)) {
            LOCKED_ORDER.add(id);
            if (LOCKED_ORDER.size() > LOCKED_MAX) {
                LOCKED.remove(LOCKED_ORDER.remove());
            }
        }
    }

    static synchronized boolean destructiveLocked(long id)
    {
        return LOCKED.contains(id);
    }

    /** The ids that have a context, for work that visits every session. */
    static synchronized Map<Long, CoreContext> contexts()
    {
        final Map<Long, CoreContext> out = new LinkedHashMap<>();
        ENTRIES.forEach((id, e) -> {
            if (e.context != null) {
                out.put(id, e.context);
            }
        });
        return out;
    }
}
