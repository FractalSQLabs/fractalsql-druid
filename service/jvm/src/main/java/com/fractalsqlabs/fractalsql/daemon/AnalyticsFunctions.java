/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import static com.fractalsqlabs.fractalsql.daemon.CFormat.f10;
import static com.fractalsqlabs.fractalsql.daemon.SearchFunctions.MAX_CORPUS_BYTES;
import static com.fractalsqlabs.fractalsql.daemon.SearchFunctions.MAX_QUERY_BYTES;
import static com.fractalsqlabs.fractalsql.daemon.Udf.INT;
import static com.fractalsqlabs.fractalsql.daemon.Udf.REAL;
import static com.fractalsqlabs.fractalsql.daemon.Udf.STRING;

import com.fractalsqlabs.fractalsql.core.Core;
import com.fractalsqlabs.fractalsql.core.dim.CorticalFolding;
import com.fractalsqlabs.fractalsql.core.dim.DimensionDrift;
import com.fractalsqlabs.fractalsql.core.dim.Morphology;
import com.fractalsqlabs.fractalsql.core.dim.NervePlexus;
import com.fractalsqlabs.fractalsql.core.dim.Periodogram;
import com.fractalsqlabs.fractalsql.core.dim.PersistenceDiagram;
import com.fractalsqlabs.fractalsql.core.dim.VascularNetwork;
import com.fractalsqlabs.fractalsql.core.diversify.CycleDetector;
import com.fractalsqlabs.fractalsql.core.optimize.Allocation;
import com.fractalsqlabs.fractalsql.core.optimize.Portfolio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** The stateless functions: series, geometry, optimisation, and the two informational ones. */
final class AnalyticsFunctions {

    private static final String VERSION = "2.1.0";
    private static final int PERIODOGRAM_MAX_SAMPLES = 1 << 20;
    private static final long SUBSET_MAX_WORK = 1L << 24;
    private static final int MAX_ASSETS = 8192;
    /** A fingerprint is reported as up to four characters a byte, inside a 16 MiB document. */
    private static final long FINGERPRINT_MAX_BITS = (16L * 1024 * 1024 - 4) / 4 * 8;
    private static final long FINGERPRINT_MAX_WORK = 1L << 28;

    private AnalyticsFunctions() {}

    static void register(Functions f)
    {
        f.add("fractal_version", st -> information(st, "fractal_version", VERSION));
        f.add("fractal_edition", st -> information(st, "fractal_edition", "Community"));
        f.add("fractal_dimension_dfa", AnalyticsFunctions::dfa);
        f.add("fractal_dimension_boxcount", AnalyticsFunctions::boxcount);
        f.add("fractal_dimension_drift", AnalyticsFunctions::drift);
        f.add("fractal_change_point_detect", AnalyticsFunctions::changePoint);
        f.add("fractal_periodogram", AnalyticsFunctions::periodogram);
        f.add("fractal_spectrogram_entropy", AnalyticsFunctions::spectrogram);
        f.add("fractal_state_fingerprint", AnalyticsFunctions::fingerprint);
        f.add("fractal_cycle_detect", AnalyticsFunctions::cycle);
        f.add("fractal_tda_persistence_diagram", AnalyticsFunctions::persistence);
        f.add("fractal_optimize_portfolio", AnalyticsFunctions::portfolio);
        f.add("fractal_optimize_subset", AnalyticsFunctions::subset);
        f.add("fractal_vascular_network", AnalyticsFunctions::vascular);
        f.add("fractal_cortical_folding", AnalyticsFunctions::cortical);
        f.add("fractal_nerve_plexus_metric", AnalyticsFunctions::nerve);
        f.add("fractal_morphological_complexity", AnalyticsFunctions::morphology);
    }

    private static void within(byte[] text, int limit) throws Udf.Failed
    {
        if (text != null && text.length > limit) {
            throw new Udf.Failed();
        }
    }

    private static boolean anyNull(Udf.Row row, int arguments)
    {
        for (int i = 0; i < arguments; i++) {
            if (row.isNull(i)) {
                return true;
            }
        }
        return false;
    }

    private static void require(boolean ok) throws Udf.Failed
    {
        if (!ok) {
            throw new Udf.Failed();
        }
    }

    /** A positive size an array of {@code length} values can be cut into. */
    private static int divisor(long dim, int length) throws Udf.Failed
    {
        require(dim > 0 && dim <= length && length % dim == 0);
        return (int) dim;
    }

    /** The room for a result: what was asked for, and no more than there can be. */
    private static int capacity(long requested, int most) throws Udf.Failed
    {
        require(requested > 0 && most > 0);
        return (int) Math.min(requested, most);
    }

    private static int[] narrow(long[] indexes, int nodes) throws Udf.Failed
    {
        final int[] out = new int[indexes.length];
        for (int i = 0; i < indexes.length; i++) {
            Cancel.check();
            require(indexes[i] < nodes);
            out[i] = (int) indexes[i];
        }
        return out;
    }

    private static void numbers(StringBuilder out, double[] values) throws Udf.Failed
    {
        for (int i = 0; i < values.length; i++) {
            Cancel.check();
            if (i > 0) {
                out.append(',');
            }
            out.append(f10(values[i]));
        }
    }

    private static Udf.Body information(Udf.Statement st, String function, String answer) throws Udf.Refused
    {
        if (st.count != 0) {
            throw new Udf.Refused(function + "(): expected 0 arguments");
        }
        st.maybeNull = false;
        st.maxLength = 32;
        return row -> Udf.Value.of(answer);
    }

    private static Udf.Body dfa(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_dimension_dfa(series_csv)");
        st.kinds(STRING);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            return Udf.Value.real(Core.dimensionDfa(Parse.vector(row.bytes(0))));
        };
    }

    private static Udf.Body boxcount(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_dimension_boxcount(points_csv, dim)");
        st.kinds(STRING, INT);
        st.maybeNull = true;
        return row -> {
            if (anyNull(row, 2)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            final long dim = row.integer(1);
            require(dim > 0);
            final double[] points = Parse.vector(row.bytes(0));
            return Udf.Value.real(Core.dimensionBoxcount(points, divisor(dim, points.length)));
        };
    }

    private static Udf.Body drift(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_dimension_drift(series_csv, win)");
        st.kinds(STRING, INT);
        st.document();
        return row -> {
            if (anyNull(row, 2)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            final long window = row.integer(1);
            require(window > 0);
            final double[] series = Parse.vector(row.bytes(0));
            require(window <= series.length);
            final DimensionDrift d = Core.dimensionDrift(series, (int) window);
            return Udf.Value.of("{\"drift\":" + f10(d.drift()) + ",\"recent_alpha\":" + f10(d.recentAlpha())
                    + ",\"baseline_alpha\":" + f10(d.baselineAlpha()) + "}");
        };
    }

    private static Udf.Body changePoint(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(4, "fractal_change_point_detect(series_csv, window, threshold, max_points)");
        st.kinds(STRING, INT, REAL, INT);
        st.document();
        return row -> {
            if (anyNull(row, 4)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            final long window = row.integer(1);
            final double threshold = row.real(2);
            final long maxPoints = row.integer(3);
            require(window > 0 && !(threshold <= 0.0) && maxPoints > 0);
            final double[] series = Parse.vector(row.bytes(0));
            final int room = capacity(maxPoints, series.length);
            require(window <= series.length);
            final int[] found = Core.changePointDetect(series, (int) window, threshold, room);
            final StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < found.length; i++) {
                Cancel.check();
                if (i > 0) {
                    out.append(',');
                }
                out.append(found[i]);
            }
            return Udf.Value.of(out.append(']').toString());
        };
    }

    private static Udf.Body periodogram(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_periodogram(series_csv, max_peaks)");
        st.kinds(STRING, INT);
        st.document();
        return row -> {
            if (anyNull(row, 2)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            final long maxPeaks = row.integer(1);
            require(maxPeaks > 0);
            final double[] series = Parse.vector(row.bytes(0));
            require(series.length <= PERIODOGRAM_MAX_SAMPLES);
            final Periodogram p = Core.periodogram(series, capacity(maxPeaks, series.length / 2));
            final StringBuilder out = new StringBuilder("{\"freqs\":[");
            numbers(out, p.frequencies());
            out.append("],\"power\":[");
            numbers(out, p.power());
            return Udf.Value.of(out.append("]}").toString());
        };
    }

    private static Udf.Body spectrogram(Udf.Statement st) throws Udf.Refused
    {
        if (st.count < 1 || st.count > 4) {
            throw new Udf.Refused("fractal_spectrogram_entropy(series_csv [, window [, hop [, max_frames]]]): "
                    + "expected 1 to 4 arguments, got " + st.count);
        }
        st.types[0] = STRING;
        for (int i = 1; i < st.count; i++) {
            st.types[i] = INT;
        }
        st.document();
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            final long window = row.isNull(1) ? 64 : row.integer(1);
            final long hop = row.isNull(2) ? 32 : row.integer(2);
            final long maxFrames = row.isNull(3) ? 4096 : row.integer(3);
            require(window >= 8 && window <= 512 && hop >= 1 && maxFrames >= 1 && maxFrames <= 4096);
            final double[] series = Parse.vector(row.bytes(0));
            require(series.length >= window);
            final long frames = (series.length - window) / hop + 1;
            final double[] entropy = Core.spectrogramEntropy(series, (int) window,
                    (int) Math.min(hop, Integer.MAX_VALUE), capacity(maxFrames, (int) frames));
            final StringBuilder out = new StringBuilder("[");
            numbers(out, entropy);
            return Udf.Value.of(out.append(']').toString());
        };
    }

    private static Udf.Body fingerprint(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(3, "fractal_state_fingerprint(vec_csv, n_bits, seed)");
        st.kinds(STRING, INT, REAL);
        st.document();
        return row -> {
            if (anyNull(row, 3)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_QUERY_BYTES);
            final long bits = row.integer(1);
            final double seed = row.real(2);
            require(bits > 0 && bits <= FINGERPRINT_MAX_BITS);
            final double[] v = Parse.vector(row.bytes(0));
            require(bits <= FINGERPRINT_MAX_WORK / v.length);
            final byte[] print = Core.stateFingerprint(v, (int) bits, seed);
            final StringBuilder out = new StringBuilder(print.length * 4 + 4).append('[');
            for (int i = 0; i < print.length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(print[i] & 0xff);
            }
            return Udf.Value.of(out.append(']').toString());
        };
    }

    private static byte[] byteArray(byte[] text) throws Udf.Failed
    {
        final double[] values = Parse.vector(text);
        final byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            final double v = values[i];
            if (v < 0.0 || v > 255.0 || v != (double) (int) v) {
                throw new Udf.Failed("fractalsql: byte array element " + i + " out of range [0,255]");
            }
            out[i] = (byte) (int) v;
        }
        return out;
    }

    private static Udf.Body cycle(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(3, "fractal_cycle_detect(fingerprints_csv, n_bytes, hamming_threshold)");
        st.kinds(STRING, INT, INT);
        st.document();
        return row -> {
            if (anyNull(row, 3)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            final long width = row.integer(1);
            final long threshold = row.integer(2);
            require(width > 0 && threshold >= 0);
            final byte[] flat = byteArray(row.bytes(0));
            final int size = divisor(width, flat.length);
            final CycleDetector detector = Core.cycleDetector(size, threshold);
            for (int i = 0; i < flat.length / size; i++) {
                final long length = detector.feed(Arrays.copyOfRange(flat, i * size, (i + 1) * size));
                if (length != 0) {
                    return Udf.Value.of("{\"detected\":true,\"cycle_len\":" + length + ",\"at_index\":" + i + "}");
                }
            }
            return Udf.Value.of("{\"detected\":false}");
        };
    }

    private static Udf.Body persistence(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(5, "fractal_tda_persistence_diagram(points_csv, dim, max_dim, max_thresh, max_h0_bars)");
        st.kinds(STRING, INT, INT, REAL, INT);
        st.document();
        return row -> {
            if (anyNull(row, 5)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            final long dim = row.integer(1);
            final long maxDim = row.integer(2);
            final double threshold = row.real(3);
            final long maxBars = row.integer(4);
            require(dim > 0 && (maxDim == 0 || maxDim == 1) && !(threshold <= 0.0) && maxBars > 0);
            final double[] points = Parse.vector(row.bytes(0));
            final int size = divisor(dim, points.length);
            final PersistenceDiagram d = Core.tdaPersistenceDiagram(points, size, (int) maxDim, threshold,
                    capacity(maxBars, points.length / size));
            final StringBuilder out = new StringBuilder("{\"h0_bars\":[");
            for (int i = 0; i < d.births().length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append("{\"birth\":").append(f10(d.births()[i])).append(",\"death\":")
                        .append(f10(d.deaths()[i])).append('}');
            }
            out.append("],\"n_h0_bars\":").append(d.births().length).append(",\"betti1\":");
            out.append(maxDim == 1 ? Long.toString(d.betti1()) : "null");
            return Udf.Value.of(out.append('}').toString());
        };
    }

    /** Records a portfolio decision in the enterprise audit log, when one is there; the answer never depends on it. */
    private static void audit(double[] returns, double[] covariance, int k, long seed, Portfolio result)
    {
        if (!Enterprise.loaded()) {
            return;
        }
        final ByteBuffer inputs = ByteBuffer.allocate((returns.length + covariance.length) * 8)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (double v : returns) {
            inputs.putDouble(v);
        }
        for (double v : covariance) {
            inputs.putDouble(v);
        }
        final String hash;
        try {
            hash = CFormat.hex(MessageDigest.getInstance("SHA-256").digest(inputs.array()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        final StringBuilder entry = new StringBuilder("{\"type\":\"portfolio_optimize\",\"entry\":{\"seed\":")
                .append(Long.toUnsignedString(seed)).append(",\"n_assets\":").append(returns.length)
                .append(",\"k\":").append(k).append(",\"sharpe\":").append(f10(result.sharpe()))
                .append(",\"inputs_hash\":\"").append(hash).append("\",\"weights\":[");
        final double[] weights = result.weights();
        for (int i = 0; i < weights.length; i++) {
            if (i > 0) {
                entry.append(',');
            }
            entry.append(f10(weights[i]));
        }
        Enterprise.auditBestEffort(entry.append("]}}").toString()
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static Udf.Body portfolio(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(4, "fractal_optimize_portfolio(mu_csv, cov_csv, k, params)");
        st.kinds(STRING, STRING, INT, STRING);
        st.document();
        return row -> {
            if (anyNull(row, 3)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            within(row.bytes(1), MAX_CORPUS_BYTES);
            final long k = row.integer(2);
            final double[] returns = Parse.vector(row.bytes(0));
            final double[] covariance = Parse.vector(row.bytes(1));
            final int n = returns.length;
            require(n <= MAX_ASSETS && covariance.length == (long) n * n);
            require(k > 0 && k <= n);
            final ParamsJson params = ParamsJson.of(row.bytes(3));
            final long seed = params.unsigned("seed", 0);
            final boolean opposition = params.booleanValue("use_obl", false);
            final String mode = params.stringValue("diffusion_mode", 16);
            if (mode != null && !mode.equals("gaussian") && !mode.equals("levy")) {
                throw new Udf.Failed("fractalsql: diffusion_mode must be 'gaussian' or 'levy' (got '" + mode + "')");
            }
            final Portfolio result = Core.optimizePortfolioEx(returns, covariance, (int) k, seed, opposition,
                    "levy".equals(mode));
            audit(returns, covariance, (int) k, seed, result);
            final StringBuilder out = new StringBuilder("{\"sharpe\":").append(f10(result.sharpe()))
                    .append(",\"weights\":[");
            numbers(out, result.weights());
            return Udf.Value.of(out.append("]}").toString());
        };
    }

    private static Udf.Body subset(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(4, "fractal_optimize_subset(item_values_csv, upper_bounds_csv, k, params)");
        st.kinds(STRING, STRING, INT, STRING);
        st.document();
        return row -> {
            if (row.isNull(0) || row.isNull(2)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            within(row.bytes(1), MAX_CORPUS_BYTES);
            within(row.bytes(3), MAX_QUERY_BYTES);
            final long k = row.integer(2);
            require(k > 0);
            final double[] values = Parse.vector(row.bytes(0));
            double[] upper = null;
            if (!row.isNull(1) && row.bytes(1).length > 0) {
                upper = Parse.vector(row.bytes(1));
                require(upper.length == values.length);
            }
            require(k <= values.length);
            require(values.length * k <= SUBSET_MAX_WORK);
            final long seed = ParamsJson.of(row.bytes(3)).unsigned("seed", 0);
            // The engine minimises, so the value to be maximised is negated, and negated back in the answer.
            final Allocation best = Core.optimizeSubset(weights -> {
                double sum = 0.0;
                for (int i = 0; i < values.length; i++) {
                    sum += weights[i] * values[i];
                }
                return -sum;
            }, values.length, (int) k, null, upper, null, 0.0, seed);
            final StringBuilder out = new StringBuilder("{\"score\":").append(f10(-best.score()))
                    .append(",\"weights\":[");
            numbers(out, best.weights());
            return Udf.Value.of(out.append("]}").toString());
        };
    }

    private static Udf.Body vascular(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(3, "fractal_vascular_network(node_coords_csv, edges_csv, edge_arc_length_csv)");
        st.kinds(STRING, STRING, STRING);
        st.document();
        return row -> {
            if (anyNull(row, 3)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            within(row.bytes(1), MAX_CORPUS_BYTES);
            within(row.bytes(2), MAX_CORPUS_BYTES);
            final double[] nodes = Parse.vector(row.bytes(0));
            final long[] edges = Parse.indexes(row.bytes(1));
            final double[] lengths = Parse.vector(row.bytes(2));
            require(nodes.length % 3 == 0 && edges.length % 2 == 0 && lengths.length == edges.length / 2);
            final VascularNetwork n = Core.vascularNetwork(nodes, narrow(edges, nodes.length / 3), lengths);
            return Udf.Value.of("{\"mean_tortuosity\":" + f10(n.meanTortuosity()) + ",\"branch_density\":"
                    + f10(n.branchDensity()) + ",\"fractal_dimension\":" + f10(n.fractalDimension()) + "}");
        };
    }

    private static Udf.Body cortical(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_cortical_folding(vertices_csv, faces_csv)");
        st.kinds(STRING, STRING);
        st.document();
        return row -> {
            if (anyNull(row, 2)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            within(row.bytes(1), MAX_CORPUS_BYTES);
            final double[] vertices = Parse.vector(row.bytes(0));
            final long[] faces = Parse.indexes(row.bytes(1));
            require(vertices.length % 3 == 0 && faces.length % 3 == 0);
            final CorticalFolding c = Core.corticalFolding(vertices, narrow(faces, vertices.length / 3));
            return Udf.Value.of("{\"mesh_area\":" + f10(c.meshArea()) + ",\"hull_area\":" + f10(c.hullArea())
                    + ",\"gyrification_index\":" + f10(c.gyrification()) + "}");
        };
    }

    private static Udf.Body nerve(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(3, "fractal_nerve_plexus_metric(node_coords_csv, dim, edges_csv)");
        st.kinds(STRING, INT, STRING);
        st.document();
        return row -> {
            if (anyNull(row, 3)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            within(row.bytes(2), MAX_CORPUS_BYTES);
            final long dim = row.integer(1);
            require(dim > 0);
            final double[] nodes = Parse.vector(row.bytes(0));
            final long[] edges = Parse.indexes(row.bytes(2));
            final int size = divisor(dim, nodes.length);
            require(edges.length % 2 == 0);
            final NervePlexus n = Core.nervePlexusMetric(nodes, size, narrow(edges, nodes.length / size));
            return Udf.Value.of("{\"fiber_length_density\":" + f10(n.fiberLengthDensity()) + ",\"branch_density\":"
                    + f10(n.branchDensity()) + ",\"fractal_dimension\":" + f10(n.fractalDimension()) + "}");
        };
    }

    private static Udf.Body morphology(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_morphological_complexity(points_csv, dim)");
        st.kinds(STRING, INT);
        st.document();
        return row -> {
            if (anyNull(row, 2)) {
                return Udf.Value.NULL;
            }
            within(row.bytes(0), MAX_CORPUS_BYTES);
            final long dim = row.integer(1);
            require(dim > 0);
            final double[] points = Parse.vector(row.bytes(0));
            final Morphology m = Core.morphologicalComplexity(points, divisor(dim, points.length));
            return Udf.Value.of("{\"dimension\":" + f10(m.dimension()) + ",\"lacunarity\":" + f10(m.lacunarity())
                    + "}");
        };
    }
}
