/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The dispatcher must not trust the lengths it is given: a count comes from one argument and the values it counts from
 * another. Each case here gives lengths that disagree and requires a refusal (NaN, or null) instead of a read past
 * an array.
 */
public class CoreBoundsTest {

    private static double[] ramp(int n)
    {
        final double[] d = new double[n];
        for (int i = 0; i < n; i++) {
            d[i] = (i % 7) * 0.25 + i * 0.01;
        }
        return d;
    }

    @Test
    void cycleDetectRefusesAFingerprintShorterThanTheWidth()
    {
        // 64 bits is 8 bytes; the fingerprint is 1 byte.
        assertNull(Core.cycleDetect(new byte[][]{{0}}, 64, 3));
        // The first is right, the second is short.
        assertNull(Core.cycleDetect(new byte[][]{new byte[8], new byte[3]}, 64, 3));
        // Longer than the width is a mismatch too.
        assertNull(Core.cycleDetect(new byte[][]{new byte[8], new byte[9]}, 64, 3));
    }

    @Test
    void cycleDetectStillWorksWithMatchingFingerprints()
    {
        final byte[] a = {1, 2, 3, 4, 5, 6, 7, 8};
        final byte[] b = {8, 7, 6, 5, 4, 3, 2, 1};
        final String verdict = Core.cycleDetect(new byte[][]{a, b, a, b, a, b}, 64, 0);
        assertTrue(verdict != null && verdict.contains("cycle_detected"), String.valueOf(verdict));
    }

    @Test
    void vascularNetworkRefusesAnEdgeCountThatDisagreesWithTheEdges()
    {
        final double[] nodes = ramp(9);          // three nodes
        final double[] edges = {0, 1};           // one edge
        final double[] arcs = ramp(1000);        // a thousand arc lengths
        final double[] out = new double[4];
        assertTrue(Double.isNaN(Core.callFn(11, nodes, nodes.length, edges, edges.length, arcs, arcs.length, 0, 0, 0, out)),
                "arc lengths for 1000 edges, edges for 1");
        // an odd number of edge indices
        assertTrue(Double.isNaN(Core.callFn(11, nodes, nodes.length, new double[]{0, 1, 2}, 3, ramp(1), 1, 0, 0, 0, out)));
    }

    @Test
    void portfolioRefusesAnExpectedReturnVectorShorterThanTheAssetCount()
    {
        final double[] mu = {1.0};               // one asset
        final double[] cov = ramp(36);           // six assets
        final double[] out = new double[16];
        assertTrue(Double.isNaN(Core.callFn(8, mu, mu.length, cov, cov.length, null, 0, 2, 0, 0, out)));
        assertTrue(Double.isNaN(Core.callFn(14, mu, mu.length, cov, cov.length, null, 0, 2, 0, 0, out)));
    }

    @Test
    void vectorFunctionsOfTwoVectorsRefuseDifferentLengths()
    {
        final double[] a = ramp(1000);
        final double[] b = ramp(1);
        final double[] out = new double[8];
        for (int fn : new int[]{20, 21, 22, 23, 24, 26, 27}) {
            // the second vector shorter, longer and absent
            assertTrue(Double.isNaN(Core.callFn(fn, a, a.length, b, b.length, null, 0, 3, 0, 0, out)), "fn " + fn);
            assertTrue(Double.isNaN(Core.callFn(fn, b, b.length, a, a.length, null, 0, 3, 0, 0, out)), "fn " + fn);
            assertTrue(Double.isNaN(Core.callFn(fn, a, a.length, null, 0, null, 0, 3, 0, 0, out)), "fn " + fn);
        }
        for (int fn : new int[]{28, 29}) {
            assertNull(Core.callVec(fn, a, a.length, b, b.length, null, 0, 0, 0, 0), "fn " + fn);
            assertNull(Core.callVec(fn, b, b.length, a, a.length, null, 0, 0, 0, 0), "fn " + fn);
        }
    }

    @Test
    void vectorFunctionsStillWorkWithEqualLengthsAndOnOneVector()
    {
        final double[] a = {3, 4};
        final double[] b = {0, 0};
        final double[] out = new double[8];
        assertEquals(5.0, Core.callFn(20, a, 2, b, 2, null, 0, 0, 0, 0, out));
        assertEquals(5.0, Core.callFn(25, a, 2, null, 0, null, 0, 0, 0, 0, out));
        assertArrayEquals(new double[]{3, 4}, Core.callVec(28, a, 2, b, 2, null, 0, 0, 0, 0));
        // scaling takes no second vector
        assertArrayEquals(new double[]{6, 8}, Core.callVec(30, a, 2, null, 0, null, 0, 2, 0, 0));
    }

    @Test
    void aRefusedCountIsNullInSqlAndNotZero()
    {
        final FractalFn.Spec hamming = FractalFn.byName("FRACTAL_VECTOR_HAMMING_DISTANCE");
        final Object[] three = {1.0, -2.0, 3.0};
        // zero would read as "the same vector"
        assertNull(FractalExpr.evaluate(hamming, new Object[]{three, new Object[]{1.0}}).value());
        assertEquals(0L, FractalExpr.evaluate(hamming, new Object[]{three, three}).value());
    }

    @Test
    void aClaimedLengthBeyondTheArrayIsRefused()
    {
        final double[] out = new double[8];
        assertTrue(Double.isNaN(Core.callFn(25, ramp(1), 1000, null, 0, null, 0, 0, 0, 0, out)));
    }

    @Test
    void searchRefusesARowCountAndWidthWhoseProductWraps()
    {
        final com.fractalsqlabs.fractalsql.core.CoreContext ctx = Core.newSovereign();
        try {
            final double[] query = ramp(16);
            // 65536 x 65536 is zero in 32 bits
            assertNull(Core.searchPtr(ctx, ramp(1), 65536, 65536, query, query.length, 1, null));
        } finally {
            Core.free(ctx);
        }
    }

    @Test
    void stateDistanceAndTheFingerprintVectorRefuseAnOversizedWidth()
    {
        final double[] v = {1.0, 2.0, 3.0};
        final double[] out = new double[8];
        assertTrue(Double.isNaN(Core.callFn(15, v, 3, v, 3, null, 0, 2147483647.0, 0, 0, out)));
        assertTrue(Double.isNaN(Core.callFn(15, v, 3, v, 3, null, 0, -8.0, 0, 0, out)));
        assertNull(Core.callVec(10, v, 3, null, 0, null, 0, 2147483647.0, 0, 0));
    }

    @Test
    void stateFingerprintRefusesAWidthBeyondTheCoresLimitBeforeAllocating()
    {
        final double[] v = {1.0, 2.0, 3.0};
        final double[] out = new double[8];
        final long t0 = System.nanoTime();
        // 2^30 bits would be a 128 MiB buffer.
        assertTrue(Double.isNaN(Core.callFn(10, v, v.length, null, 0, null, 0, 1073741824.0, 0, 0, out)));
        assertTrue(Double.isNaN(Core.callFn(10, v, v.length, null, 0, null, 0, 2147483647.0, 0, 0, out)));
        assertTrue(Double.isNaN(Core.callFn(10, v, v.length, null, 0, null, 0, -8.0, 0, 0, out)));
        assertTrue((System.nanoTime() - t0) < 2_000_000_000L, "a refused width must not cost an allocation");
    }
}
