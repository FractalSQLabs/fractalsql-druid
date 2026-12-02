/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.fractalsqlabs.fractalsql.core.CoreContext;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The extension's engine calls from many threads at once: the numbered functions, the vector functions, the cycle
 * detector, searches on a context per call and the node-wide diversify context under its lock. Every answer must
 * equal the answer one thread gets, and nothing may throw. {@code -Dfsql.stress.rounds} lengthens the run.
 */
public class CoreStressTest {

    private static String calls(int seed) {
        final double[] series = new double[256];
        for (int i = 0; i < series.length; i++) {
            series[i] = Math.sin(i * 0.1 * (1 + seed % 5)) + (i % (3 + seed % 7)) * 0.01;
        }
        final double[] out = new double[FractalFn.OUT_SIZE];
        final StringBuilder said = new StringBuilder();
        for (int fn : new int[]{1, 2, 5, 6, 10}) {
            said.append(Core.callFn(fn, series, series.length, null, 0, null, 0, fn == 2 ? 64 : 32, 8, 0, out));
            said.append(Arrays.hashCode(out)).append(';');
        }
        final double[] mu = {0.1, 0.2, 0.05};
        final double[] cov = {1, 0, 0, 0, 1, 0, 0, 0, 1};
        said.append(Core.callFn(8, mu, 3, cov, 9, null, 0, 1 + seed % 3, 0, 0, out)).append(Arrays.hashCode(out));
        for (int fn = 20; fn <= 27; fn++) {
            said.append(Core.callFn(fn, series, 64, mu.clone(), 3, null, 0, 3, 0, 0, null))
                    .append(Core.callFn(fn, series, 64, series, 64, null, 0, 3, 0, 0, null));
        }
        said.append(Arrays.toString(Core.callVec(31, series, 32, null, 0, null, 0, 0, 0, 0)));
        said.append(Core.cycleDetect(new byte[][]{new byte[8], {1, 2, 3, 4, 5, 6, 7, 8}, new byte[8]}, 64, seed % 3));
        final CoreContext own = Core.newSovereign();
        try {
            final byte[] params = ("{\"seed\":" + (1 + seed) + ",\"no_corpus\":" + (seed % 2 == 0)
                    + ",\"iterations\":4,\"population_size\":6}").getBytes(StandardCharsets.UTF_8);
            final byte[] result = Core.searchPtr(own, series, 32, 8, Arrays.copyOf(series, 8), 8, 5, params);
            said.append(result == null ? Core.lastError(own) : new String(result, StandardCharsets.UTF_8));
        } finally {
            Core.free(own);
        }
        return said.toString();
    }

    @Test
    void manyThreadsAnswerAsOneDoes() throws Exception {
        final int threads = 8;
        final int rounds = Integer.getInteger("fsql.stress.rounds", 25);
        final FractalSqlCore node = new FractalSqlCore();
        final List<String> alone = new ArrayList<>();
        for (int seed = 0; seed < 24; seed++) {
            alone.add(calls(seed));
        }
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            final List<Callable<Integer>> work = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int thread = t;
                work.add(() -> {
                    int different = 0;
                    final double[] corpus = {1, 0, 0, 1, 1, 1};
                    for (int i = 0; i < rounds; i++) {
                        final int seed = (i + thread) % alone.size();
                        if (!calls(seed).equals(alone.get(seed))) {
                            different++;
                        }
                        // The shared context: searches feed the monitor while others switch it on and off.
                        node.locked(c -> i0(Core.searchPtr(c, corpus, 3, 2, new double[]{1, 0.5}, 2, 2, null)));
                        node.locked(Core::diversifyCurrentDq);
                        if (i % 50 == thread) {
                            node.locked(Core::diversifyEnable);
                            node.locked(Core::diversifyDisable);
                        }
                    }
                    return different;
                });
            }
            int different = 0;
            for (Future<Integer> done : pool.invokeAll(work)) {
                different += done.get();
            }
            assertEquals(0, different, "answers that differ from the single-threaded ones");
        } finally {
            pool.shutdown();
        }
    }

    private static int i0(byte[] result) {
        if (result == null) {
            throw new IllegalStateException("the shared context's search failed");
        }
        return result.length;
    }
}
