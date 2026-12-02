/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.util.concurrent.Semaphore;

/**
 * Rations the heap between large requests, so that a daemon with little memory
 * makes them take turns, or refuses one it could never serve, instead of running
 * out part way through.
 */
final class Memory {

    /** A payload up to this size is served without being counted. */
    static final int LARGE = 1 << 20;

    /*
     * The heap a request needs while it runs, per byte of its payload. A search
     * over a corpus given as text needs the most, about five; the share set aside
     * for each is a little more, so that several at once leave room to work in.
     */
    private static final int NEEDED = 5;
    private static final int SHARE = 6;
    private static final long RESERVE = 16L << 20;

    private final long heap;
    /* Counted in KiB. */
    private final int total;
    private final Semaphore free;

    Memory(long heap)
    {
        this.heap = heap;
        this.total = (int) Math.max(1, Math.min(Integer.MAX_VALUE, (heap - RESERVE) / 1024));
        this.free = new Semaphore(total, true);
    }

    /** Whether a payload of this size can be served at all. */
    boolean fits(long payload)
    {
        return payload <= LARGE || NEEDED * payload + RESERVE <= heap;
    }

    /** What a payload of this size takes out of the budget; 0 for a small one. */
    int share(long payload)
    {
        return payload <= LARGE ? 0 : (int) Math.min(total, SHARE * payload / 1024);
    }

    /** Waits for a share, in the order the requests came. */
    void take(int share) throws InterruptedException
    {
        free.acquire(share);
    }

    void giveBack(int share)
    {
        free.release(share);
    }

    /** Whether a request is waiting for others to finish. */
    boolean contended()
    {
        return free.hasQueuedThreads();
    }

    /** The largest payload that can be served, in MiB. */
    long largest()
    {
        return Math.max(LARGE, Math.min(Protocol.MAX_PAYLOAD, (heap - RESERVE) / NEEDED)) >> 20;
    }

    String describe()
    {
        return "heap " + (heap >> 20) + " MiB, requests up to " + largest() + " MiB";
    }

    /** Why a payload of this size is refused. */
    String refusal(long payload)
    {
        return "fractalsqld: a request of " + (payload >> 20) + " MiB is too large for the daemon's "
                + (heap >> 20) + " MiB heap: give the daemon more memory, or send less at once";
    }
}
