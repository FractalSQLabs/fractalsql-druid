/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import static com.fractalsqlabs.fractalsql.daemon.Udf.INT;
import static com.fractalsqlabs.fractalsql.daemon.Udf.STRING;

import com.fractalsqlabs.fractalsql.core.CoreContext;
import com.fractalsqlabs.fractalsql.core.Tier;

import java.nio.charset.StandardCharsets;
import java.util.OptionalLong;
import java.util.function.Function;

/** The stochastic search: converging on a query, and scouting a corpus. */
final class SearchFunctions {

    /* The largest query and corpus texts a call accepts, in bytes. */
    static final int MAX_QUERY_BYTES = 4 * 1024 * 1024;
    static final int MAX_CORPUS_BYTES = 256 * 1024 * 1024;

    /** The most work one search may ask for: iterations x population x diffusion x dimension. */
    private static final long RESULT_BYTES = 64 * 1024 * 1024;

    private SearchFunctions() {}

    static void register(Functions f)
    {
        f.add("fractal_sfs_converge", SearchFunctions::converge);
        f.add("fractal_sfs_converge_debug", SearchFunctions::convergeDebug);
        f.add("fractal_search_explore", SearchFunctions::explore);
    }

    /** A context for searches that no session owns. */
    private static Udf.Body search(Udf.Statement st, Function<CoreContext, Udf.Body> body)
    {
        final CoreContext own = CoreContext.openShared(Tier.MINIMAL);
        st.maybeNull = true;
        st.maxLength = RESULT_BYTES;
        final Udf.Body call = body.apply(own);
        return new Udf.Body() {
            @Override
            public Udf.Value call(Udf.Row row) throws Udf.Failed
            {
                return call.call(row);
            }

            @Override
            public void close()
            {
                own.close();
            }
        };
    }

    private static String outOfRange(String function, int iterations, int population, int diffusion)
    {
        return "fractalsql: " + function + ": params out of range (iterations " + iterations
                + "..10000, population_size " + population + "..10000, diffusion_factor " + diffusion + "..32)";
    }

    private static boolean inRange(int iterations, int population, int diffusion)
    {
        return iterations >= 1 && iterations <= 10000 && population >= 2 && population <= 10000
                && diffusion >= 1 && diffusion <= 32;
    }

    private static boolean tooMuch(int iterations, int population, int diffusion, int dim)
    {
        return (long) iterations * population * diffusion * dim > WorkLimits.searchWork();
    }

    private static byte[] ascii(String s)
    {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    /** The seed entry of the engine's parameters; the engine reads a flag followed by a stray zero as the flag. */
    private static String seedEntry(OptionalLong seed, boolean present)
    {
        return present ? ",\"seed\":" + Long.toUnsignedString(seed.orElse(0)) : "0";
    }

    /** Searches on the session's context when the parameters name one, else on the statement's own. */
    private static Udf.Value run(CoreContext own, long session, double[] corpus, int rows, int dim, double[] query,
            int k, byte[] params) throws Udf.Failed
    {
        CoreContext context = own;
        Sessions.Lease lease = null;
        if (session != 0) {
            lease = Sessions.acquireExclusive(session);
            if (lease.busy()) {
                throw new Udf.Failed();
            }
            // A full registry leaves the search stateless; the query still runs.
            if (lease.context() != null) {
                context = lease.context();
            }
        }
        try {
            return Udf.Value.of(context.searchPtr(corpus, rows, dim, query, k, params));
        } finally {
            if (lease != null && lease.context() != null) {
                Sessions.releaseExclusive(session);
            }
        }
    }

    /** fractal_sfs_converge(vector_csv, query_csv, k, params) */
    private static Udf.Body converge(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(4, "fractal_sfs_converge(vector_csv, query_csv, k, params)");
        final boolean kIsInteger = st.types[2] == INT;
        st.kinds(STRING, STRING, INT, STRING);
        if (kIsInteger && st.constant(2) != null) {
            final long k = Udf.little(st.constant(2));
            if (k < 1 || k > 1_000_000) {
                throw new Udf.Refused("fractal_sfs_converge: k must be 1..1000000");
            }
        }
        return search(st, own -> row -> {
            if (row.isNull(1) || row.isNull(2)) {
                return Udf.Value.NULL;
            }
            if (row.bytes(1).length > MAX_QUERY_BYTES
                    || !row.isNull(0) && row.bytes(0).length > MAX_CORPUS_BYTES) {
                throw new Udf.Failed();
            }
            final double[] query = Parse.vector(row.bytes(1));
            final int dim = query.length;
            Parse.Corpus corpus = new Parse.Corpus(new double[0], 0, dim);
            if (!row.isNull(0) && row.bytes(0).length > 0) {
                corpus = Parse.corpus(row.take(0), dim);
            }
            final long requested = row.integer(2);
            if (requested < 1 || requested > 1_000_000) {
                throw new Udf.Failed();
            }
            int k = (int) requested;
            final int rows = corpus.rows();
            if (rows > 0 && k > rows) {
                k = rows;
            }
            final ParamsJson params = ParamsJson.of(row.bytes(3));
            final int iterations = params.intValue("iterations", 30);
            final int population = params.intValue("population_size", 50);
            final int diffusion = params.intValue("diffusion_factor", 2);
            final double walk = params.doubleValue("walk", 0.5);
            final boolean debug = params.booleanValue("debug", false);
            final long session = params.unsigned("session_id", 0);
            if (!inRange(iterations, population, diffusion)) {
                throw new Udf.Failed(outOfRange("fractal_sfs_converge", iterations, population, diffusion));
            }
            if (tooMuch(iterations, population, diffusion, dim)) {
                throw new Udf.Failed("fractalsql: fractal_sfs_converge: search too large (iterations x "
                        + "population_size x diffusion_factor x dim exceeds " + WorkLimits.searchWork() + ")");
            }
            final String core = "{\"iterations\":" + iterations + ",\"population_size\":" + population
                    + ",\"diffusion_factor\":" + diffusion + ",\"walk\":" + CFormat.general(walk, 6)
                    + ",\"debug\":" + debug + seedEntry(params.unsigned("seed"), params.has("seed")) + "}";
            // With no stored vectors the query stands in as the one row.
            return run(own, session, rows > 0 ? corpus.values() : query, rows > 0 ? rows : 1, dim, query,
                    rows > 0 ? k : 1, ascii(core));
        });
    }

    private static int clamp(long v)
    {
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, v));
    }

    /** fractal_sfs_converge_debug(query_csv [, iterations [, population_size [, diffusion_factor [, seed]]]]) */
    private static Udf.Body convergeDebug(Udf.Statement st) throws Udf.Refused
    {
        if (st.count < 1 || st.count > 5) {
            throw new Udf.Refused("fractal_sfs_converge_debug(query_csv [, iterations [, population_size "
                    + "[, diffusion_factor [, seed]]]]): expected 1 to 5 arguments, got " + st.count);
        }
        st.types[0] = STRING;
        for (int i = 1; i < st.count; i++) {
            st.types[i] = INT;
        }
        return search(st, own -> row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            if (row.bytes(0).length > MAX_QUERY_BYTES) {
                throw new Udf.Failed();
            }
            final double[] query = Parse.vector(row.bytes(0));
            final int dim = query.length;
            final int iterations = row.isNull(1) ? 30 : clamp(row.integer(1));
            final int population = row.isNull(2) ? 50 : clamp(row.integer(2));
            final int diffusion = row.isNull(3) ? 2 : clamp(row.integer(3));
            final boolean seeded = !row.isNull(4);
            // A negative number is not a seed; it falls back to zero.
            final long seed = seeded ? Math.max(0, row.integer(4)) : 0;
            if (!inRange(iterations, population, diffusion)) {
                throw new Udf.Failed(outOfRange("fractal_sfs_converge_debug", iterations, population, diffusion));
            }
            if (tooMuch(iterations, population, diffusion, dim)) {
                throw new Udf.Failed("fractalsql: fractal_sfs_converge_debug: search too large (iterations x "
                        + "population_size x diffusion_factor x dim exceeds " + WorkLimits.searchWork() + ")");
            }
            final String core = "{\"iterations\":" + iterations + ",\"population_size\":" + population
                    + ",\"diffusion_factor\":" + diffusion + ",\"walk\":0.5,\"no_corpus\":true,\"debug\":true"
                    + seedEntry(OptionalLong.of(seed), seeded) + "}";
            return Udf.Value.of(own.searchPtr(query, 0, dim, query, 1, ascii(core)));
        });
    }

    /** fractal_search_explore(corpus_csv, query_csv, params) */
    private static Udf.Body explore(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(3, "fractal_search_explore(corpus_csv, query_csv, params)");
        st.kinds(STRING, STRING, STRING);
        return search(st, own -> row -> {
            if (row.isNull(1)) {
                return Udf.Value.NULL;
            }
            if (row.bytes(1).length > MAX_QUERY_BYTES
                    || !row.isNull(0) && row.bytes(0).length > MAX_CORPUS_BYTES) {
                throw new Udf.Failed();
            }
            final double[] query = Parse.vector(row.bytes(1));
            final int dim = query.length;
            Parse.Corpus corpus = new Parse.Corpus(new double[0], 0, dim);
            if (!row.isNull(0) && row.bytes(0).length > 0) {
                corpus = Parse.corpus(row.take(0), dim);
            }
            if (corpus.rows() == 0) {
                return Udf.Value.NULL;
            }
            final ParamsJson params = ParamsJson.of(row.bytes(2));
            final int iterations = params.intValue("iterations", 15);
            final int population = params.intValue("population_size", 50);
            final int diffusion = params.intValue("diffusion_factor", 2);
            final double walk = params.doubleValue("walk", 0.0);
            final long session = params.unsigned("session_id", 0);
            if (!inRange(iterations, population, diffusion)) {
                throw new Udf.Failed(outOfRange("fractal_search_explore", iterations, population, diffusion));
            }
            if (tooMuch(iterations, population, diffusion, dim)) {
                throw new Udf.Failed("fractalsql: fractal_search_explore: search too large (iterations x "
                        + "population_size x diffusion_factor x dim exceeds " + WorkLimits.searchWork() + ")");
            }
            final String core = "{\"iterations\":" + iterations + ",\"population_size\":" + population
                    + ",\"diffusion_factor\":" + diffusion + ",\"walk\":" + CFormat.general(walk, 6)
                    + ",\"return_population\":true" + seedEntry(params.unsigned("seed"), params.has("seed")) + "}";
            return run(own, session, corpus.values(), corpus.rows(), dim, query, 1, ascii(core));
        });
    }
}
