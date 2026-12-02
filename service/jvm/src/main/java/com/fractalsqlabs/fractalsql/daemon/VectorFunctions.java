/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import static com.fractalsqlabs.fractalsql.daemon.Udf.INT;
import static com.fractalsqlabs.fractalsql.daemon.Udf.REAL;
import static com.fractalsqlabs.fractalsql.daemon.Udf.STRING;

import com.fractalsqlabs.fractalsql.core.Core;
import com.fractalsqlabs.fractalsql.core.vector.Int8Vector;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.function.BiFunction;

/**
 * The vector functions. A vector is a JSON or comma separated list of numbers,
 * or the canonical form: a 16 bit dimension, 16 reserved bits and the elements
 * as 32 bit floats, all little-endian, written as lowercase hex.
 *
 * <p>Distances, dot products and norms are accumulated in double precision, in
 * order, and returned as doubles, so a pair of vectors gives the same bits
 * wherever it is computed.
 */
final class VectorFunctions {

    private static final int MAX_BYTES = 4 * 1024 * 1024;
    /** The largest dimension the canonical form encodes; the text form is held to it too. */
    private static final int MAX_DIM = 32767;
    private static final int HEADER = 4;

    private VectorFunctions() {}

    static void register(Functions f)
    {
        f.add("fractal_vector", VectorFunctions::zero);
        f.add("fractal_vector_from_text", st -> text(st, "fractal_vector_from_text(text)",
                v -> canonical(v)));
        f.add("fractal_vector_to_json", st -> text(st, "fractal_vector_to_json(vec)", VectorFunctions::json));
        f.add("fractal_vector_from_float8_array", st -> text(st, "fractal_vector_from_float8_array(vec)",
                VectorFunctions::json));
        f.add("fractal_vector_to_float8_array", st -> text(st, "fractal_vector_to_float8_array(vec)",
                VectorFunctions::json));
        f.add("fractal_vector_normalize", st -> text(st, "fractal_vector_normalize(vec)",
                v -> json(normalize(v))));
        f.add("fractal_vector_dims", VectorFunctions::dims);
        f.add("fractal_vector_norm", VectorFunctions::norm);
        f.add("fractal_vector_add", st -> combine(st, "fractal_vector_add", Core::vectorAdd));
        f.add("fractal_vector_sub", st -> combine(st, "fractal_vector_sub", Core::vectorSub));
        f.add("fractal_vector_scale", VectorFunctions::scale);
        f.add("fractal_vector_l2_distance", st -> pair(st, "fractal_vector_l2_distance",
                (a, b) -> Math.sqrt(squaredDistance(a, b))));
        f.add("fractal_vector_l2_squared", st -> pair(st, "fractal_vector_l2_squared",
                VectorFunctions::squaredDistance));
        f.add("fractal_vector_cosine_distance", st -> pair(st, "fractal_vector_cosine_distance",
                (a, b) -> cosine(a, b, true)));
        f.add("fractal_vector_cosine_similarity", st -> pair(st, "fractal_vector_cosine_similarity",
                (a, b) -> cosine(a, b, false)));
        f.add("fractal_vector_negative_inner_product", st -> pair(st, "fractal_vector_negative_inner_product",
                (a, b) -> -dot(a, b)));
        f.add("fractal_vector_lp_distance", VectorFunctions::lp);
        f.add("fractal_vector_quantize_int8", VectorFunctions::int8);
        f.add("fractal_vector_quantize_binary", VectorFunctions::binary);
        f.add("fractal_vector_hamming_distance", VectorFunctions::hamming);
    }

    /* ---- reading ---- */

    private static boolean looksCanonical(byte[] s)
    {
        if (s.length < HEADER * 2 || s.length % 2 != 0) {
            return false;
        }
        for (byte c : s) {
            if (Character.digit((char) (c & 0xff), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    /** The elements of a canonical vector, or null when the header does not describe the payload. */
    private static float[] canonicalElements(byte[] s) throws Udf.Failed
    {
        final byte[] bytes = HexFormat.of().parseHex(new String(s, StandardCharsets.US_ASCII));
        final ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        final int dim = b.getShort(0) & 0xffff;
        if (dim < 1 || dim > MAX_DIM || b.getShort(2) != 0 || bytes.length != HEADER + dim * 4) {
            return null;
        }
        final float[] v = new float[dim];
        for (int i = 0; i < dim; i++) {
            v[i] = b.getFloat(HEADER + i * 4);
            if (!Float.isFinite(v[i])) {
                throw new Udf.Failed("fractal_vector: canonical vector element " + i
                        + " is not a finite number (NaN or infinity)");
            }
        }
        return v;
    }

    /** A vector argument in either form. */
    static float[] load(byte[] s) throws Udf.Failed
    {
        if (looksCanonical(s)) {
            final float[] v = canonicalElements(s);
            if (v != null) {
                return v;
            }
            // Text of a canonical vector's length that does not decode is a broken one, not a list of digits.
            if (s.length >= 16 && s.length % 8 == 0) {
                throw new Udf.Failed("fractal_vector: malformed canonical vector (the header's dimension does not "
                        + "agree with the payload length)");
            }
        }
        final double[] values = Parse.vector(s);
        if (values.length > MAX_DIM) {
            throw new Udf.Failed("fractal_vector: dimension " + values.length + " exceeds maximum " + MAX_DIM);
        }
        final float[] v = new float[values.length];
        for (int i = 0; i < v.length; i++) {
            v[i] = (float) values[i];
            if (!Float.isFinite(v[i])) {
                throw new Udf.Failed("fractal_vector: element " + i + " is not a finite number (NaN or infinity)");
            }
        }
        return v;
    }

    private static float[] argument(Udf.Row row, int i, String function) throws Udf.Failed
    {
        sized(row, i, function);
        return load(row.bytes(i));
    }

    private static void sized(Udf.Row row, int i, String function) throws Udf.Failed
    {
        if (row.bytes(i).length > MAX_BYTES) {
            throw new Udf.Failed(function + ": the argument exceeds the 4 MiB limit");
        }
    }

    /** Two vectors of one dimension; both arguments are checked for size before either is read. */
    private static float[][] pairOf(Udf.Row row, String function) throws Udf.Failed
    {
        sized(row, 0, function);
        sized(row, 1, function);
        final float[] a = load(row.bytes(0));
        final float[] b = load(row.bytes(1));
        if (a.length != b.length) {
            throw new Udf.Failed("fractal_vector: dimension mismatch (" + a.length + " vs " + b.length + ")");
        }
        return new float[][] {a, b};
    }

    /* ---- writing ---- */

    private static String json(float[] v)
    {
        final StringBuilder out = new StringBuilder(v.length * 12 + 2).append('[');
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(CFormat.general(v[i], 9));
        }
        return out.append(']').toString();
    }

    private static String canonical(float[] v)
    {
        final ByteBuffer b = ByteBuffer.allocate(HEADER + v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) v.length).putShort((short) 0);
        for (float x : v) {
            b.putInt(Float.floatToRawIntBits(x));
        }
        return CFormat.hex(b.array());
    }

    /* ---- the shared arithmetic ---- */

    private static double squaredDistance(float[] a, float[] b)
    {
        double s = 0.0;
        for (int i = 0; i < a.length; i++) {
            final double t = (double) a[i] - (double) b[i];
            s += t * t;
        }
        return s;
    }

    private static double dot(float[] a, float[] b)
    {
        double d = 0.0;
        for (int i = 0; i < a.length; i++) {
            d += (double) a[i] * (double) b[i];
        }
        return d;
    }

    /** One minus the cosine, or the cosine; a zero vector is at distance 1 and similarity 0. */
    private static double cosine(float[] a, float[] b, boolean distance)
    {
        double d = 0.0;
        double x = 0.0;
        double y = 0.0;
        for (int i = 0; i < a.length; i++) {
            final double p = a[i];
            final double q = b[i];
            d += p * q;
            x += p * p;
            y += q * q;
        }
        if (x == 0.0 || y == 0.0) {
            return distance ? 1.0 : 0.0;
        }
        final double similarity = d / (Math.sqrt(x) * Math.sqrt(y));
        return distance ? 1.0 - similarity : similarity;
    }

    private static double length(float[] v)
    {
        double s = 0.0;
        for (float x : v) {
            final double p = x;
            s += p * p;
        }
        return Math.sqrt(s);
    }

    /** The unit vector, rounded to float once, at the end; a zero vector stays as it is. */
    private static float[] normalize(float[] v)
    {
        final double norm = length(v);
        if (!(norm > 0.0)) {
            return v;
        }
        final float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            out[i] = (float) (v[i] / norm);
        }
        return out;
    }

    /* ---- the functions ---- */

    @FunctionalInterface
    private interface Render {
        String of(float[] v);
    }

    /** A function of one vector that answers with text. */
    private static Udf.Body text(Udf.Statement st, String signature, Render render) throws Udf.Refused
    {
        st.arguments(1, signature);
        st.kinds(STRING);
        st.document();
        final String name = signature.substring(0, signature.indexOf('('));
        return row -> row.isNull(0) ? Udf.Value.NULL : Udf.Value.of(render.of(argument(row, 0, name)));
    }

    private static Udf.Body zero(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_vector(dim)");
        st.kinds(INT);
        st.document();
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final long dim = row.integer(0);
            if (dim < 1 || dim > MAX_DIM) {
                throw new Udf.Failed("fractal_vector: dimension " + dim + " is out of range 1.." + MAX_DIM);
            }
            return Udf.Value.of(canonical(new float[(int) dim]));
        };
    }

    private static Udf.Body dims(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_vector_dims(vec)");
        st.kinds(STRING);
        st.maybeNull = true;
        return row -> row.isNull(0) ? Udf.Value.NULL
                : Udf.Value.integer(argument(row, 0, "fractal_vector_dims").length);
    }

    private static Udf.Body norm(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_vector_norm(vec)");
        st.kinds(STRING);
        st.maybeNull = true;
        return row -> row.isNull(0) ? Udf.Value.NULL
                : Udf.Value.real(length(argument(row, 0, "fractal_vector_norm")));
    }

    private static Udf.Body combine(Udf.Statement st, String function, BiFunction<float[], float[], float[]> op)
            throws Udf.Refused
    {
        st.arguments(2, function + "(a, b)");
        st.kinds(STRING, STRING);
        st.document();
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            final float[][] v = pairOf(row, function);
            return Udf.Value.of(json(op.apply(v[0], v[1])));
        };
    }

    @FunctionalInterface
    private interface Scalar {
        double of(float[] a, float[] b);
    }

    private static Udf.Body pair(Udf.Statement st, String function, Scalar op) throws Udf.Refused
    {
        st.arguments(2, function + "(a, b)");
        st.kinds(STRING, STRING);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            final float[][] v = pairOf(row, function);
            return Udf.Value.real(op.of(v[0], v[1]));
        };
    }

    private static Udf.Body scale(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_vector_scale(vec, scalar)");
        st.kinds(STRING, REAL);
        st.document();
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            final double scalar = row.real(1);
            final float[] v = argument(row, 0, "fractal_vector_scale");
            return Udf.Value.of(json(Core.vectorScale(v, (float) scalar)));
        };
    }

    private static Udf.Body lp(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(3, "fractal_vector_lp_distance(a, b, p)");
        st.kinds(STRING, STRING, REAL);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0) || row.isNull(1) || row.isNull(2)) {
                return Udf.Value.NULL;
            }
            sized(row, 0, "fractal_vector_lp_distance");
            sized(row, 1, "fractal_vector_lp_distance");
            final double p = row.real(2);
            if (!Double.isFinite(p) || p <= 0.0) {
                throw new Udf.Failed("fractal_vector_lp_distance: p must be a finite number greater than 0");
            }
            final float[][] v = pairOf(row, "fractal_vector_lp_distance");
            return Udf.Value.real(Core.vectorLpDistance(v[0], v[1], (float) p));
        };
    }

    private static Udf.Body int8(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_vector_quantize_int8(vec)");
        st.kinds(STRING);
        st.document();
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final Int8Vector q = Core.vectorQuantizeInt8(argument(row, 0, "fractal_vector_quantize_int8"));
            final StringBuilder out = new StringBuilder("{\"scale\":").append(CFormat.general(q.scale(), 10))
                    .append(",\"values\":[");
            final byte[] values = q.codes();
            for (int i = 0; i < values.length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(values[i]);
            }
            return Udf.Value.of(out.append("]}").toString());
        };
    }

    private static Udf.Body binary(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_vector_quantize_binary(vec)");
        st.kinds(STRING);
        st.document();
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            final byte[] bits = Core.vectorQuantizeBinary(argument(row, 0, "fractal_vector_quantize_binary"));
            final StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < bits.length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(bits[i] & 0xff);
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
                throw new Udf.Failed("fractal_vector: byte array element " + i + " out of range [0,255]");
            }
            out[i] = (byte) (int) v;
        }
        return out;
    }

    private static Udf.Body hamming(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(2, "fractal_vector_hamming_distance(a_bytes, b_bytes)");
        st.kinds(STRING, STRING);
        st.maybeNull = true;
        return row -> {
            if (row.isNull(0) || row.isNull(1)) {
                return Udf.Value.NULL;
            }
            sized(row, 0, "fractal_vector_hamming_distance");
            sized(row, 1, "fractal_vector_hamming_distance");
            final byte[] a = byteArray(row.bytes(0));
            final byte[] b = byteArray(row.bytes(1));
            if (a.length != b.length) {
                throw new Udf.Failed();
            }
            return Udf.Value.integer(Core.vectorHammingDistance(a, b));
        };
    }
}
