/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.fractalsqlabs.fractalsql.core.CoreContext;
import com.fractalsqlabs.fractalsql.core.CoreException;
import com.fractalsqlabs.fractalsql.core.Precision;
import com.fractalsqlabs.fractalsql.core.Tier;
import com.fractalsqlabs.fractalsql.core.dim.CorticalFolding;
import com.fractalsqlabs.fractalsql.core.dim.DimensionDrift;
import com.fractalsqlabs.fractalsql.core.dim.Morphology;
import com.fractalsqlabs.fractalsql.core.dim.NervePlexus;
import com.fractalsqlabs.fractalsql.core.dim.Periodogram;
import com.fractalsqlabs.fractalsql.core.dim.PersistenceDiagram;
import com.fractalsqlabs.fractalsql.core.dim.VascularNetwork;
import com.fractalsqlabs.fractalsql.core.diversify.CycleDetector;
import com.fractalsqlabs.fractalsql.core.diversify.DiversifyParams;
import com.fractalsqlabs.fractalsql.core.optimize.Allocation;
import com.fractalsqlabs.fractalsql.core.optimize.Portfolio;
import com.fractalsqlabs.fractalsql.core.vector.Int8Vector;
import com.fractalsqlabs.fractalsql.core.vector.VectorOps;

import java.util.Arrays;

/**
 * The extension's calls into the engine.
 *
 * <p>The SQL functions are dispatched by number ({@code FN_*} in {@link FractalFn}). The widest common shape of the
 * engine's functions is passed to {@link #callFn}: three arrays with their lengths, three scalars and a scratch array
 * for the secondary outputs. A call the engine refuses answers NaN, or {@code null} for a vector result.
 *
 * <p>Arguments arrive from SQL as doubles. A count or size that is negative, not a number or too large is passed as a
 * size no input can satisfy, so it is refused rather than wrapped.
 */
final class Core {

    private static final int MAX_PEAKS = 8;
    private static final int MAX_FRAMES = 32;
    private static final int MAX_BARS = 16;
    private static final int MAX_CHANGE_POINTS = 64;

    static {
        // The work limits are read once, here, and the engine is told them: every client of this
        // broker shares them, and the bound the extension checks and the bound the engine checks
        // are one number.
        WorkLimits.apply();
    }

    private Core() {
    }

    // -- informational ---------------------------------------------------

    static String edition() {
        return com.fractalsqlabs.fractalsql.core.Core.edition();
    }

    static String storage() {
        return com.fractalsqlabs.fractalsql.core.Core.storage();
    }

    static String version() {
        return com.fractalsqlabs.fractalsql.core.Core.version();
    }

    static String abiVersion() {
        return com.fractalsqlabs.fractalsql.core.Core.abiVersion();
    }

    // -- contexts and search ---------------------------------------------

    /** A context of the calling thread's own, for its searches. */
    static CoreContext newSovereign() {
        return CoreContext.open(Tier.SOVEREIGN);
    }

    static void free(CoreContext context) {
        if (context != null) {
            context.close();
        }
    }

    /** The context's last error text, or "". */
    static String lastError(CoreContext context) {
        return context == null ? "" : context.lastError();
    }

    /**
     * The result document of a search over a corpus of {@code nRows} rows of {@code dim} values, or {@code null} if
     * the sizes do not fit the arrays or the engine refuses the call (its reason is then the context's last error).
     */
    static byte[] searchPtr(CoreContext context, double[] corpus, int nRows, int dim, double[] query, int queryDim,
                            int k, byte[] params) {
        if (context == null || corpus == null || query == null || nRows <= 0 || dim <= 0 || queryDim <= 0
                || corpus.length < (long) nRows * dim || query.length < queryDim) {
            return null;
        }
        final double[] q = query.length == queryDim ? query : Arrays.copyOf(query, queryDim);
        try {
            return context.searchPtr(corpus, nRows, dim, q, k, params);
        } catch (CoreException refused) {
            return null;
        }
    }

    /** As {@link #searchPtr}, with the corpus and the query written as text. */
    static byte[] searchText(CoreContext context, byte[] corpus, byte[] query, int k, byte[] params) {
        if (context == null || corpus == null || query == null) {
            return null;
        }
        try {
            return context.searchText(corpus, query, k, params);
        } catch (CoreException refused) {
            return null;
        }
    }

    // -- the Diversify monitor -------------------------------------------

    /** 0, or the engine's status code. */
    static int diversifyEnable(CoreContext context) {
        return status(context, CoreContext::diversifyEnable);
    }

    static int diversifyDisable(CoreContext context) {
        return status(context, CoreContext::diversifyDisable);
    }

    static int diversifySetParams(CoreContext context, int windowN, double stallThreshold, double repulsionSigma,
                                  double repulsionWeight, int maxShadows, int tailBufferCap) {
        // The counts are unsigned in the engine, so a negative one is out of range.
        final DiversifyParams params = new DiversifyParams(windowN & 0xffffffffL, stallThreshold, repulsionSigma,
                repulsionWeight, maxShadows & 0xffffffffL, tailBufferCap & 0xffffffffL);
        return status(context, c -> c.diversifySetParams(params));
    }

    static double diversifyCurrentDq(CoreContext context) {
        return context == null ? Double.NaN : context.diversifyCurrentDq();
    }

    static double diversifyOverheadP99(CoreContext context) {
        return context == null ? Double.NaN : context.diversifyOverheadP99Micros();
    }

    private static int status(CoreContext context, java.util.function.Consumer<CoreContext> call) {
        if (context == null) {
            return CoreException.INVALID;
        }
        try {
            call.accept(context);
            return 0;
        } catch (CoreException refused) {
            return refused.code();
        }
    }

    // -- vectors ---------------------------------------------------------

    /**
     * Cosine distance between two equal-length vectors, accumulated in {@code double}; 1.0 if they differ in length,
     * are empty, or either has zero norm.
     *
     * <p>This is the search ranking's distance. It is not {@code fractal_vector_cosine_distance}, which rounds its
     * inputs to {@code float} first.
     */
    static double cosineDistance(double[] a, double[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) {
            return 1.0;
        }
        double dot = 0.0;
        double na = 0.0;
        double nb = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0.0 || nb == 0.0) {
            return 1.0;
        }
        return Precision.oneNaN(1.0 - dot / (Math.sqrt(na) * Math.sqrt(nb)));
    }

    // -- the numbered functions ------------------------------------------

    /**
     * A function with a number as its result. {@code out}, when given, comes back cleared apart from what the
     * function writes.
     */
    static double callFn(int fnId,
                         double[] a, int aLen,
                         double[] b, int bLen,
                         double[] c, int cLen,
                         double p1, double p2, double p3,
                         double[] out) {
        if (out != null) {
            Arrays.fill(out, 0.0);
        }
        try {
            if (fnId >= 20 && fnId <= 27 || fnId == 33 || fnId == 34) {
                return vectorFn(fnId, a, aLen, b, bLen, p1, out);
            }
            return seriesFn(fnId, prefix(a, aLen), aLen, prefix(b, bLen), bLen, prefix(c, cLen), cLen,
                    p1, p2, p3, out);
        } catch (CoreException refused) {
            return Double.NaN;
        }
    }

    private static CoreException refused() {
        return CoreException.invalid("fractalsql: the arguments are not usable");
    }

    private static double seriesFn(int fnId, double[] a, int aLen, double[] b, int bLen, double[] c, int cLen,
                                   double p1, double p2, double p3, double[] out) {
        switch (fnId) {
            case 1:
                return com.fractalsqlabs.fractalsql.core.Core.dimensionDfa(a);
            case 2: {
                final DimensionDrift drift = com.fractalsqlabs.fractalsql.core.Core.dimensionDrift(a, count(p1));
                put(out, 0, drift.recentAlpha());
                put(out, 1, drift.baselineAlpha());
                return drift.drift();
            }
            case 3: {
                final int points = points(aLen, p1);
                if (points < 8) {
                    throw refused();
                }
                return com.fractalsqlabs.fractalsql.core.Core.dimensionBoxcount(
                        first(a, points * count(p1)), count(p1));
            }
            case 4: {
                final int[] found = com.fractalsqlabs.fractalsql.core.Core.changePointDetect(a, count(p1), p2,
                        MAX_CHANGE_POINTS);
                for (int i = 0; i < found.length && out != null && i + 1 < out.length; i++) {
                    out[i] = found[i];
                }
                return found.length;
            }
            case 5: {
                // The result is the frequency of the strongest peak; the whole list goes to out.
                put(out, 0, 0);
                final Periodogram peaks = com.fractalsqlabs.fractalsql.core.Core.periodogram(a, MAX_PEAKS);
                final double[] frequencies = peaks.frequencies();
                final double[] power = peaks.power();
                final int n = frequencies.length;
                put(out, 0, n);
                for (int i = 0; i < n; i++) {
                    put(out, 1 + i, frequencies[i]);
                    put(out, 1 + n + i, power[i]);
                }
                if (n == 0) {
                    return 0.0;
                }
                int best = 0;
                for (int i = 1; i < n; i++) {
                    if (power[i] > power[best]) {
                        best = i;
                    }
                }
                return frequencies[best];
            }
            case 6: {
                // The result is the mean entropy; the per-frame values go to out.
                final double[] entropy = com.fractalsqlabs.fractalsql.core.Core.spectrogramEntropy(a, count(p1),
                        count(p2), MAX_FRAMES);
                put(out, 0, entropy.length);
                double sum = 0.0;
                for (int i = 0; i < entropy.length; i++) {
                    sum += entropy[i];
                    put(out, 1 + i, entropy[i]);
                }
                return entropy.length == 0 ? 0.0 : Precision.oneNaN(sum / entropy.length);
            }
            case 7: {
                final int points = points(aLen, p1);
                if (points == 0) {
                    throw refused();
                }
                final Morphology m = com.fractalsqlabs.fractalsql.core.Core.morphologicalComplexity(
                        first(a, points * count(p1)), count(p1));
                put(out, 0, m.lacunarity());
                return m.dimension();
            }
            case 8:
            case 14: {
                // The covariance arrives flattened, so the asset count follows from its length.
                final int assets = b == null ? 0 : (int) Math.round(Math.sqrt(bLen));
                if (assets <= 0 || a == null || aLen < assets || bLen < (long) assets * assets) {
                    throw refused();
                }
                put(out, 0, assets);
                final Portfolio p = com.fractalsqlabs.fractalsql.core.Core.optimizePortfolioEx(first(a, assets), b,
                        count(p1), 0L, fnId == 14 && (int) p2 != 0, fnId == 14 && (int) p3 == 1);
                final double[] weights = p.weights();
                for (int i = 0; i < assets; i++) {
                    put(out, 1 + i, weights[i]);
                }
                return p.sharpe();
            }
            case 9: {
                final int points = points(aLen, p1);
                if (points == 0) {
                    throw refused();
                }
                final PersistenceDiagram d = com.fractalsqlabs.fractalsql.core.Core.tdaPersistenceDiagram(
                        first(a, points * count(p1)), count(p1), (int) (long) p2, p3, MAX_BARS);
                final double[] births = d.births();
                final double[] deaths = d.deaths();
                put(out, 0, births.length);
                for (int i = 0; i < births.length; i++) {
                    put(out, 1 + 2 * i, births[i]);
                    put(out, 2 + 2 * i, deaths[i]);
                }
                return d.betti1();
            }
            case 10: {
                // out receives the byte count and then the bytes.
                final byte[] print = fingerprint(a, fingerprintBits(p1, aLen), p2);
                put(out, 0, print.length);
                for (int i = 0; i < print.length; i++) {
                    put(out, 1 + i, print[i] & 0xff);
                }
                return print.length;
            }
            case 11: {
                if (a == null || b == null || c == null || bLen % 2 != 0 || cLen != bLen / 2) {
                    throw refused();
                }
                final VascularNetwork v = com.fractalsqlabs.fractalsql.core.Core.vascularNetwork(
                        first(a, aLen / 3 * 3), indices(b, b.length), c);
                put(out, 0, v.branchDensity());
                put(out, 1, v.fractalDimension());
                return v.meanTortuosity();
            }
            case 12: {
                if (a == null || b == null) {
                    throw refused();
                }
                final CorticalFolding folding = com.fractalsqlabs.fractalsql.core.Core.corticalFolding(
                        first(a, aLen / 3 * 3), indices(b, bLen / 3 * 3));
                put(out, 0, folding.hullArea());
                put(out, 1, folding.gyrification());
                return folding.meshArea();
            }
            case 13: {
                if (a == null || b == null) {
                    throw refused();
                }
                final int dim = count(p1) == 0 ? 2 : count(p1);
                if (dim < 0 || dim > aLen) {
                    throw refused();
                }
                final NervePlexus nerve = com.fractalsqlabs.fractalsql.core.Core.nervePlexusMetric(
                        first(a, aLen / dim * dim), dim, indices(b, bLen / 2 * 2));
                put(out, 0, nerve.branchDensity());
                put(out, 1, nerve.fractalDimension());
                return nerve.fiberLengthDensity();
            }
            case 15: {
                // How many bits of two states' fingerprints differ.
                final int bits = fingerprintBits(p1, Math.max(aLen, bLen));
                if (a == null || b == null || bits == 0) {
                    throw refused();
                }
                final byte[] first = fingerprint(a, bits, 0.0);
                final byte[] second = fingerprint(b, bits, 0.0);
                int distance = 0;
                for (int i = 0; i < first.length; i++) {
                    distance += Integer.bitCount((first[i] ^ second[i]) & 0xff);
                }
                return distance;
            }
            case 77: {
                // Maximises the value-weighted sum of the chosen items; the weights go to out.
                final int items = aLen;
                if (a == null || b == null || items <= 0 || bLen != items || out == null || items + 1 > out.length
                        || c != null && cLen != items) {
                    throw refused();
                }
                put(out, 0, items);
                final double[] values = a;
                final Allocation best = com.fractalsqlabs.fractalsql.core.Core.optimizeSubset(weights -> {
                    double sum = 0.0;
                    for (int i = 0; i < weights.length; i++) {
                        sum += weights[i] * values[i];
                    }
                    return -sum;
                }, items, count(p1), null, b, c, p2, (long) p3);
                final double[] weights = best.weights();
                for (int i = 0; i < items; i++) {
                    put(out, 1 + i, weights[i]);
                }
                return Precision.oneNaN(-best.score());
            }
            default:
                throw refused();
        }
    }

    private static double vectorFn(int fnId, double[] a, int aLen, double[] b, int bLen, double p1, double[] out) {
        if (fnId == 34) {
            return aLen;
        }
        final float[] x = floats(a, aLen);
        if (x == null) {
            return Double.NaN;
        }
        final float[] y = floats(b, bLen);
        if (fnId != 25 && fnId != 33 && (y == null || y.length != x.length)) {
            return Double.NaN;
        }
        switch (fnId) {
            case 20:
                return VectorOps.l2(x, y);
            case 21:
                return VectorOps.l2Squared(x, y);
            case 22:
                return VectorOps.cosineDistance(x, y);
            case 23:
                return VectorOps.cosineSimilarity(x, y);
            case 24:
                return -VectorOps.dot(x, y);
            case 25:
                return VectorOps.norm(x);
            case 26:
                return VectorOps.lpDistance(x, y, (float) p1);
            case 27:
                return VectorOps.hammingDistance(VectorOps.quantizeBinary(x), VectorOps.quantizeBinary(y));
            case 33:
                return quantizeInt8(x, out);
            default:
                throw refused();
        }
    }

    /** A function with a vector as its result, or {@code null} if it is refused. */
    static double[] callVec(int fnId,
                            double[] a, int aLen,
                            double[] b, int bLen,
                            double[] c, int cLen,
                            double p1, double p2, double p3) {
        try {
            if (fnId == 10) {
                // The fingerprint's bytes, one per component.
                final byte[] print = fingerprint(prefix(a, aLen), fingerprintBits(p1 > 0 ? p1 : 0, aLen), p2);
                final double[] bytes = new double[print.length];
                for (int i = 0; i < bytes.length; i++) {
                    bytes[i] = print[i] & 0xff;
                }
                return bytes;
            }
            if (fnId < 28 || fnId > 32) {
                return null;
            }
            final float[] x = floats(a, aLen);
            if (x == null) {
                return null;
            }
            switch (fnId) {
                case 28:
                case 29: {
                    final float[] y = floats(b, bLen);
                    if (y == null || y.length != x.length) {
                        return null;
                    }
                    return doubles(fnId == 28 ? VectorOps.add(x, y) : VectorOps.subtract(x, y));
                }
                case 30:
                    return doubles(VectorOps.scale(x, (float) p1));
                case 31:
                    return doubles(VectorOps.normalize(x));
                case 32: {
                    // One value per bit of the packed form, most significant first.
                    final byte[] packed = VectorOps.quantizeBinary(x);
                    final double[] bits = new double[packed.length * 8];
                    for (int i = 0; i < bits.length; i++) {
                        bits[i] = (packed[i / 8] >> (7 - i % 8)) & 1;
                    }
                    return bits;
                }
                default:
                    return null;
            }
        } catch (CoreException refused) {
            return null;
        }
    }

    /**
     * The loop detector over a sequence of state fingerprints of {@code nBits} bits (64 if not positive), as a JSON
     * document, or {@code null} if a fingerprint has another width.
     */
    static String cycleDetect(byte[][] fingerprints, int nBits, int hammingThreshold) {
        final int n = fingerprints == null ? 0 : fingerprints.length;
        final long bits = nBits > 0 ? nBits : 64;
        final int bytes = (int) ((bits + 7) / 8);
        boolean detected = false;
        long length = 0;
        long start = -1;
        try {
            final CycleDetector detector = com.fractalsqlabs.fractalsql.core.Core.cycleDetector(bytes,
                    Math.max(hammingThreshold, 0));
            for (int i = 0; i < n; i++) {
                if (fingerprints[i] == null) {
                    continue;
                }
                if (fingerprints[i].length != bytes) {
                    return null;
                }
                final long closed = detector.feed(fingerprints[i]);
                if (closed > 0) {
                    detected = true;
                    length = closed;
                    start = i;
                    break;
                }
            }
        } catch (CoreException refused) {
            return null;
        }
        return "{\"cycle_detected\":" + detected + ",\"cycle_length\":" + length + ",\"cycle_start\":" + start
                + ",\"n_states\":" + n + ",\"n_bits\":" + bits + ",\"hamming_threshold\":" + hammingThreshold + "}";
    }

    // -- argument shapes -------------------------------------------------

    /*
     * A count or size given as a double. One that is negative, not a number or too large comes back as -1, which the
     * engine reads as a size larger than any input.
     */
    private static int count(double value) {
        return value > -1.0 && value <= Integer.MAX_VALUE ? (int) value : -1;
    }

    /** The whole points in {@code length} values of {@code dim} each; 0 if there is no such dimension. */
    private static int points(int length, double dim) {
        final int d = count(dim);
        return d > 0 && length > 0 ? length / d : 0;
    }

    /** The first {@code n} values, or null if there is no array. */
    private static double[] first(double[] values, int n) {
        return values == null || values.length == n ? values : Arrays.copyOf(values, n);
    }

    /** The first {@code len} values, or null if there is no such prefix. */
    private static double[] prefix(double[] values, int len) {
        return values == null || len <= 0 || len > values.length ? null : first(values, len);
    }

    /* Index lists (edges, faces) arrive as doubles. */
    private static int[] indices(double[] values, int n) {
        final int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = count(values[i]);
        }
        return out;
    }

    /*
     * The width of a state fingerprint comes straight from a SQL argument and sizes an array, so it is bounded: 1 MiB
     * bits at most and within the fingerprint work limit times the dimension. Zero means 64; 0 is returned for a width
     * to refuse.
     */
    private static int fingerprintBits(double requested, int dim) {
        if (!(requested >= 0.0 && requested <= 1048576.0) || dim <= 0) {
            return 0;
        }
        final int bits = (int) requested == 0 ? 64 : (int) requested;
        return bits > WorkLimits.fingerprintWork() / dim ? 0 : bits;
    }

    private static byte[] fingerprint(double[] state, int bits, double seed) {
        return com.fractalsqlabs.fractalsql.core.Core.stateFingerprint(state, bits, seed);
    }

    private static void put(double[] out, int at, double value) {
        if (out != null && at < out.length) {
            out[at] = value;
        }
    }

    /** {@code out} receives the scale, the dimension and then the codes, as far as it has room. */
    private static double quantizeInt8(float[] x, double[] out) {
        final Int8Vector q = VectorOps.quantizeInt8(x);
        if (out != null) {
            put(out, 0, q.scale());
            put(out, 1, x.length);
            final byte[] codes = q.codes();
            for (int i = 0; i < codes.length && i + 2 < out.length; i++) {
                out[i + 2] = codes[i];
            }
        }
        return 0.0;
    }

    /** The first {@code len} values as floats, or null if there is no such prefix. */
    private static float[] floats(double[] values, int len) {
        if (values == null || len <= 0 || len > values.length) {
            return null;
        }
        final float[] f = new float[len];
        for (int i = 0; i < len; i++) {
            f[i] = (float) values[i];
        }
        return f;
    }

    private static double[] doubles(float[] values) {
        final double[] d = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            d[i] = values[i];
        }
        return d;
    }
}
