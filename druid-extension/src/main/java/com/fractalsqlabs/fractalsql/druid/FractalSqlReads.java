/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reading rows from Druid, one at a time, within the memory the node gives to it.
 *
 * <p>A limit on rows says little about memory, because one row may hold a short number or a long vector. So what is
 * kept is counted in bytes: the length of each row in Druid's answer, and a fixed cost for holding it. A request keeps
 * its count until it ends, and the requests in progress share one ceiling, {@code druid.fractalsql.read.max_bytes}.
 */
final class FractalSqlReads {

    /** What holding a row costs beyond its text. */
    static final int ROW_COST = 128;

    /** What a reader does with a row: let it go, keep it, or keep nothing more and stop reading. */
    enum Take {
        SKIP, KEEP, STOP
    }

    /** Sees each row of an answer in turn. */
    @FunctionalInterface
    interface Handler<T> {
        Take accept(T row) throws Exception;
    }

    /** The time a request holds what it has read; closing it gives the memory back. */
    interface Hold extends AutoCloseable {
        @Override
        void close();
    }

    private final long limit;
    private final AtomicLong held = new AtomicLong();
    private final ThreadLocal<long[]> request = new ThreadLocal<>();

    /** @param limit the most bytes held at once, or 0 for no limit */
    FractalSqlReads(long limit)
    {
        this.limit = limit;
    }

    /** The bytes counted as held at this moment. */
    long held()
    {
        return held.get();
    }

    /** From now until the result is closed, what this thread reads and keeps stays counted. */
    Hold hold()
    {
        if (request.get() != null) {
            return () -> { };
        }
        final long[] tally = new long[1];
        request.set(tally);
        return () -> {
            request.remove();
            held.addAndGet(-tally[0]);
            tally[0] = 0;
        };
    }

    /**
     * Reads an answer that is a JSON array, handing over one row at a time.
     *
     * @param type what each element is read as
     * @throws IllegalStateException when the answer is not a whole array, or what is kept passes the ceiling
     */
    <T> void rows(InputStream in, ObjectMapper mapper, Class<T> type, Handler<? super T> handler) throws Exception
    {
        long kept = 0;
        try (JsonParser parser = mapper.getFactory().createParser(in)) {
            if (parser.nextToken() != JsonToken.START_ARRAY) {
                throw new IllegalStateException("fractalsql: Druid's answer is not a list of rows");
            }
            long before = parser.currentLocation().getByteOffset();
            for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
                if (token == null) {
                    throw new IllegalStateException("fractalsql: Druid's answer ended before its last row");
                }
                final T row = mapper.readValue(parser, type);
                final long after = parser.currentLocation().getByteOffset();
                final Take take = handler.accept(row);
                if (take == Take.STOP) {
                    return;
                }
                if (take == Take.KEEP) {
                    final long cost = after - before + ROW_COST;
                    take(cost);
                    kept += cost;
                }
                before = after;
            }
        } catch (IOException e) {
            throw new IllegalStateException("fractalsql: Druid's answer could not be read: " + e.getMessage(), e);
        } finally {
            // Outside a request nobody says when the rows are let go, so they are counted only while they are read.
            if (request.get() == null) {
                held.addAndGet(-kept);
            }
        }
    }

    private void take(long cost)
    {
        if (limit > 0 && held.addAndGet(cost) > limit) {
            held.addAndGet(-cost);
            throw new IllegalStateException("fractalsql: this would hold more than " + limit + " bytes of rows in this "
                    + "node's memory, by itself or with the other requests in progress "
                    + "(druid.fractalsql.read.max_bytes). Read fewer or shorter rows, search through an index, retry when "
                    + "the node is less busy, or raise the setting");
        }
        if (limit <= 0) {
            held.addAndGet(cost);
        }
        final long[] tally = request.get();
        if (tally != null) {
            tally[0] += cost;
        }
    }
}
