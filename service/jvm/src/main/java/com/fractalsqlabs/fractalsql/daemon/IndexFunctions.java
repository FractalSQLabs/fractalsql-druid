/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import static com.fractalsqlabs.fractalsql.daemon.Udf.STRING;

import com.fractalsqlabs.fractalsql.core.CoreException;
import com.fractalsqlabs.fractalsql.core.index.ivf.IvfFormat;
import com.fractalsqlabs.fractalsql.core.index.ivf.IvfIndex;
import com.fractalsqlabs.fractalsql.core.index.ivf.IvfModel;
import com.fractalsqlabs.fractalsql.core.index.ivf.IvfOptions;
import com.fractalsqlabs.fractalsql.core.index.ivf.IvfRecall;
import com.fractalsqlabs.fractalsql.core.index.ivf.IvfTrainer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code fractal_index_op}: the vector index behind the indexed search. Druid
 * keeps the index's cells in a datasource of its own; the daemon trains models,
 * encodes rows and searches the cells it is given. One function carries every
 * step as a JSON request and a JSON answer, and a failure is an answer too,
 * {@code {"error":"..."}}, which the caller raises with that text.
 *
 * <p>A cell may carry a half precision copy of each row's vector. Candidates are
 * then ranked again by their cosine distance to that copy, so the distances of a
 * search are exact to half precision without reading the rows back.
 *
 * <p>{@code fractal_search} is registered here too: the daemon only refuses it,
 * naming the functions that do search.
 */
final class IndexFunctions {

    private static final int MAX_DIM = 8192;
    private static final int MAX_CELLS = 4096;
    private static final int MAX_BATCH_ROWS = 100_000;
    private static final int MIN_CALIBRATION_ROWS = 12;
    private static final int MAX_CALIBRATION_ROWS = 20_000;
    private static final int MAX_REQUEST_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ANSWER_BYTES = 8 * 1024 * 1024;

    private static final String RENAMED = "fractalsql: fractal_search(vector_csv, query_csv, k, params) was renamed "
            + "fractal_sfs_converge(vector_csv, query_csv, k, params); it runs SFS toward the "
            + "query direction and is not a retrieval function. fractal_search is now the "
            + "INDEXED search: fractal_search(table_name, vector_col, query, k, options_json) "
            + "(it reads the datasource and the index's cells).";

    private static final AtomicLong TOKENS = new AtomicLong();
    private static final Map<String, IvfTrainer> TRAINERS = new ConcurrentHashMap<>();
    private static final Map<String, IvfModel> MODELS = new ConcurrentHashMap<>();
    private static final Map<String, Resident> INDEXES = new ConcurrentHashMap<>();

    private IndexFunctions() {}

    /** The half precision vectors of one cell, by row id. */
    private record Cell(Map<Long, Integer> rows, byte[] vectors) {}

    /** An opened index and the vectors its cells came with, the cell loaded last first. */
    private static final class Resident {
        final IvfModel model;
        final IvfIndex index;
        private final LinkedHashMap<Integer, Cell> payloads = new LinkedHashMap<>();

        Resident(IvfModel model)
        {
            this.model = model;
            this.index = new IvfIndex(model);
        }
    }

    /** An operation's refusal, which becomes the answer. */
    private static final class Refusal extends Exception {
        private static final long serialVersionUID = 1L;

        Refusal(String message)
        {
            super(message, null, false, false);
        }
    }

    static void register(Functions f)
    {
        f.add("fractal_index_op", IndexFunctions::open);
        f.add("fractal_search", st -> {
            throw new Udf.Refused(RENAMED);
        });
    }

    private static Udf.Body open(Udf.Statement st) throws Udf.Refused
    {
        st.arguments(1, "fractal_index_op(request_json)");
        st.kinds(STRING);
        st.maybeNull = false;
        st.maxLength = MAX_ANSWER_BYTES;
        return row -> {
            if (row.isNull(0)) {
                return Udf.Value.NULL;
            }
            String answer;
            try {
                answer = run(row.bytes(0));
                if (answer.length() + 1 > MAX_ANSWER_BYTES) {
                    answer = error("fractal_index_op: the response is larger than the " + MAX_ANSWER_BYTES
                            + " byte limit");
                }
            } catch (Refusal | Udf.Failed e) {
                answer = error(e.getMessage());
            } catch (OutOfMemoryError e) {
                answer = error("fractalsql: out of memory");
            }
            return Udf.Value.of(answer);
        };
    }

    private static String error(String message)
    {
        final StringBuilder out = new StringBuilder("{\"error\":\"");
        for (int i = 0; i < message.length(); i++) {
            final char c = message.charAt(i);
            switch (c) {
                case '"', '\\' -> out.append('\\').append(c);
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        return out.append("\"}").toString();
    }

    private static String run(byte[] request) throws Refusal, Udf.Failed
    {
        if (request.length > MAX_REQUEST_BYTES) {
            throw new Refusal("fractal_index_op: the request is too long");
        }
        final FlatJson req = new FlatJson(request);
        final String op = req.string("op", 32);
        if (op == null) {
            throw new Refusal("fractal_index_op: the request has no op");
        }
        return switch (op) {
            case "train_begin" -> trainBegin(req);
            case "train_add" -> trainAdd(req);
            case "train_end" -> trainEnd(req);
            case "encode" -> encode(req);
            case "calibrate" -> calibrate(req);
            case "open" -> openIndex(req);
            case "probe" -> probe(req);
            case "load_cell" -> loadCell(req);
            case "search" -> search(req);
            case "verify" -> verify(req);
            case "close" -> close(req);
            default -> throw new Refusal("fractal_index_op: unknown op '" + op + "'");
        };
    }

    private static String token(FlatJson req, String what) throws Refusal
    {
        final String token = req.string("token", 24);
        if (token == null) {
            throw new Refusal("fractalsql: no " + what);
        }
        return token;
    }

    private static byte[] required(FlatJson req, String key, String what) throws Refusal
    {
        final byte[] v = req.raw(key);
        if (v == null) {
            throw new Refusal("fractalsql: no " + what);
        }
        return v;
    }

    /** Rows as 32 bit floats, one after another. */
    private record Rows(float[] values, int count, int dim) {
        float[] row(int i)
        {
            return java.util.Arrays.copyOfRange(values, i * dim, (i + 1) * dim);
        }
    }

    private static Rows corpus(byte[] text, int dim) throws Refusal, Udf.Failed
    {
        final Parse.Corpus c = Parse.corpus(text, dim);
        if (c.rows() == 0 || c.dim() == 0) {
            throw new Refusal("fractalsql: the corpus is empty");
        }
        if (c.dim() > MAX_DIM) {
            throw new Refusal("fractalsql: dimension " + c.dim() + " exceeds the " + MAX_DIM + " limit");
        }
        final float[] values = new float[c.values().length];
        for (int i = 0; i < values.length; i++) {
            values[i] = (float) c.values()[i];
        }
        return new Rows(values, c.rows(), c.dim());
    }

    private static float[] vector(byte[] text) throws Refusal, Udf.Failed
    {
        final double[] values = Parse.vector(text);
        if (values.length > MAX_DIM) {
            throw new Refusal("fractalsql: the query vector is empty or too wide");
        }
        final float[] v = new float[values.length];
        for (int i = 0; i < v.length; i++) {
            v[i] = (float) values[i];
        }
        return v;
    }

    private static float[] query(byte[] text, int dim) throws Refusal, Udf.Failed
    {
        final float[] q = vector(text);
        if (q.length != dim) {
            throw new Refusal("fractalsql: the query dimension " + q.length + " does not match the index dimension "
                    + dim);
        }
        return q;
    }

    private static String trainBegin(FlatJson req) throws Refusal
    {
        String name = req.string("format", 16);
        name = name == null ? "" : name;
        IvfFormat format = null;
        for (IvfFormat f : IvfFormat.values()) {
            if (f.name().equals(name)) {
                format = f;
            }
        }
        if (format == null) {
            throw new Refusal("fractalsql: vector_format must be INT8, INT4, FP16 or FP32");
        }
        final long dim = req.whole("dim", 0);
        final long lists = req.whole("nlist", 0);
        final long pca = req.whole("pca_dim", 0);
        final long iterations = req.whole("iters", 0);
        final long sample = req.whole("sample", 0);
        final long seed = req.whole("seed", 1);
        if (dim <= 0 || dim > MAX_DIM) {
            throw new Refusal("fractalsql: the index dimension must be 1.." + MAX_DIM);
        }
        if (lists < 0 || lists > MAX_CELLS) {
            throw new Refusal("fractalsql: nlist must be 0.." + MAX_CELLS);
        }
        if (pca < 0 || pca > MAX_DIM) {
            throw new Refusal("fractalsql: pca_dim must be 0.." + MAX_DIM);
        }
        if (iterations < 0 || iterations > 100) {
            throw new Refusal("fractalsql: iters must be 0..100");
        }
        if (sample < 0 || sample > 1_000_000) {
            throw new Refusal("fractalsql: sample must be 0..1000000");
        }
        final boolean reduces = format == IvfFormat.INT8 || format == IvfFormat.INT4;
        final IvfTrainer trainer;
        try {
            trainer = new IvfTrainer(new IvfOptions((int) dim, format, (int) lists, reduces ? (int) pca : 0,
                    (int) iterations, (int) sample, seed <= 0 ? 1 : seed));
        } catch (CoreException e) {
            throw new Refusal("fractalsql: the index options were refused for dimension " + dim
                    + " (INT8/INT4 need dimension <= 4096 and pca_dim <= dimension)");
        }
        final String token = "T" + TOKENS.incrementAndGet();
        TRAINERS.put(token, trainer);
        return "{\"token\":\"" + token + "\"}";
    }

    private static IvfTrainer trainer(String token) throws Refusal
    {
        final IvfTrainer t = TRAINERS.get(token);
        if (t == null) {
            throw new Refusal("fractalsql: no trainer named '" + token + "'");
        }
        return t;
    }

    private static String trainAdd(FlatJson req) throws Refusal, Udf.Failed
    {
        final String token = token(req, "trainer token");
        final byte[] text = required(req, "corpus", "corpus");
        final IvfTrainer trainer = trainer(token);
        final Rows rows = corpus(text, 0);
        if (rows.count() > MAX_BATCH_ROWS) {
            throw new Refusal("fractalsql: a training batch carries more than " + MAX_BATCH_ROWS + " rows");
        }
        try {
            synchronized (trainer) {
                trainer.add(rows.values());
            }
        } catch (CoreException e) {
            throw new Refusal("fractalsql: the trainer refused the batch");
        }
        return "{\"rows\":" + rows.count() + "}";
    }

    private static String shape(IvfModel m)
    {
        return "\"dim\":" + m.dim() + ",\"format\":\"" + m.format().name() + "\",\"nlist\":" + m.lists()
                + ",\"pca_dim\":" + m.pcaDim() + ",\"code_bytes\":" + m.codeBytes();
    }

    private static String trainEnd(FlatJson req) throws Refusal
    {
        final String token = token(req, "trainer token");
        final IvfTrainer trainer = trainer(token);
        final byte[] blob;
        try {
            synchronized (trainer) {
                blob = trainer.finish();
            }
        } catch (CoreException e) {
            throw new Refusal("fractalsql: the trainer could not be finished (no vectors to index?)");
        }
        final IvfModel model;
        try {
            model = IvfModel.load(blob);
        } catch (CoreException e) {
            throw new Refusal("fractalsql: the trained model failed validation");
        }
        final String name = "M" + TOKENS.incrementAndGet();
        MODELS.put(name, model);
        TRAINERS.remove(token);
        return "{\"token\":\"" + name + "\",\"model\":\"" + CFormat.hex(blob) + "\"," + shape(model)
                + ",\"model_bytes\":" + blob.length + "}";
    }

    /** The model of a model token, or of an opened index, which can encode too. */
    private static IvfModel model(String token) throws Refusal
    {
        IvfModel m = MODELS.get(token);
        if (m == null) {
            final Resident r = INDEXES.get(token);
            m = r == null ? null : r.model;
        }
        if (m == null) {
            throw new Refusal("fractalsql: no model named '" + token + "'");
        }
        return m;
    }

    /* The cells and codes are parallel arrays, which the caller joins to its row ids by position. */
    private static String encode(FlatJson req) throws Refusal, Udf.Failed
    {
        final String token = token(req, "model token");
        final byte[] text = required(req, "corpus", "corpus");
        final IvfModel model = model(token);
        final Rows rows = corpus(text, model.dim());
        final StringBuilder cells = new StringBuilder("{\"cells\":[");
        final StringBuilder codes = new StringBuilder("],\"codes\":[");
        final HexFormat hex = HexFormat.of();
        for (int i = 0; i < rows.count(); i++) {
            Cancel.check();
            final IvfModel.Code code;
            try {
                code = model.encode(rows.row(i));
            } catch (CoreException e) {
                throw new Refusal("fractalsql: the encode pass failed on row " + i);
            }
            if (i > 0) {
                cells.append(',');
                codes.append(',');
            }
            cells.append(code.cell());
            codes.append('"').append(hex.formatHex(code.bytes())).append('"');
            if (codes.length() > MAX_ANSWER_BYTES) {
                throw new Refusal("fractal_index_op: the response is larger than the " + MAX_ANSWER_BYTES
                        + " byte limit");
            }
        }
        return cells.append(codes).append("],\"code_bytes\":").append(model.codeBytes()).append(",\"rows\":")
                .append(rows.count()).append('}').toString();
    }

    /** An unsigned 32 bit reading of a number, as the request's counts are taken. */
    private static long unsigned32(long v)
    {
        return v & 0xffffffffL;
    }

    /*
     * Estimates the recall of a model from a sample of the rows: they are encoded into a temporary index,
     * each sampled row is a query (left out of its own true neighbours), and the estimate is made at
     * 1, 2, 4 ... probes. It is an estimate from a sample, not a measurement of the whole table.
     */
    private static String calibrate(FlatJson req) throws Refusal, Udf.Failed
    {
        final String token = token(req, "model token");
        final byte[] text = required(req, "corpus", "corpus");
        final IvfModel model = model(token);
        final Rows rows = corpus(text, model.dim());
        final int n = rows.count();
        final int dim = rows.dim();
        if (n < MIN_CALIBRATION_ROWS || n > MAX_CALIBRATION_ROWS) {
            throw new Refusal("fractalsql: calibration needs " + MIN_CALIBRATION_ROWS + " to " + MAX_CALIBRATION_ROWS
                    + " sample rows (got " + n + ")");
        }
        int k = (int) Math.max(1, Math.min(100, unsigned32(req.whole("k", 10))));
        if (k >= n) {
            k = n - 1;
        }
        double target = req.number("target", 0.95);
        if (target <= 0.0 || target > 1.0) {
            target = 0.95;
        }
        final int samples = (int) Math.min(n, Math.max(20, Math.min(2000, req.whole("samples", 200))));
        long shortlist = unsigned32(req.whole("shortlist", 0));
        if (shortlist < k + 5) {
            shortlist = Math.max(k * 3, k + 5);
        }

        final float[] unit = new float[n * dim];
        final long[] ids = new long[n];
        final int[] cellOf = new int[n];
        final byte[][] codes = new byte[n][];
        final List<List<Integer>> members = new ArrayList<>();
        for (int c = 0; c < model.lists(); c++) {
            members.add(new ArrayList<>());
        }
        for (int i = 0; i < n; i++) {
            Cancel.check();
            ids[i] = i;
            try {
                final float[] row = rows.row(i);
                System.arraycopy(IvfModel.normalise(row), 0, unit, i * dim, dim);
                final IvfModel.Code code = model.encode(row);
                cellOf[i] = code.cell();
                codes[i] = code.bytes();
            } catch (CoreException e) {
                throw new Refusal("fractalsql: the calibration encode failed on sample row " + i);
            }
            members.get(cellOf[i]).add(i);
        }
        final IvfIndex index = new IvfIndex(model);
        final int width = model.codeBytes();
        for (int c = 0; c < model.lists(); c++) {
            final List<Integer> m = members.get(c);
            if (m.isEmpty()) {
                continue;
            }
            final long[] cellIds = new long[m.size()];
            final byte[] cellCodes = new byte[m.size() * width];
            for (int i = 0; i < cellIds.length; i++) {
                cellIds[i] = ids[m.get(i)];
                System.arraycopy(codes[m.get(i)], 0, cellCodes, i * width, width);
            }
            index.setCell(c, cellIds, cellCodes);
        }
        final float[] queries = new float[samples * dim];
        final long[] self = new long[samples];
        final long[] truth = new long[samples * k];
        try {
            final long[] picked = IvfRecall.sampleRows(n, samples, req.whole("seed", 1));
            for (int i = 0; i < samples; i++) {
                Cancel.check();
                final int at = (int) picked[i];
                System.arraycopy(rows.values(), at * dim, queries, i * dim, dim);
                self[i] = ids[at];
                final long[] nearest = IvfRecall.exactTopK(unit, ids,
                        java.util.Arrays.copyOfRange(unit, at * dim, (at + 1) * dim), self[i], k);
                if (nearest.length != k) {
                    throw new Refusal("fractalsql: the calibration ground truth failed");
                }
                System.arraycopy(nearest, 0, truth, i * k, k);
            }
        } catch (CoreException e) {
            throw new Refusal("fractalsql: the calibration ground truth failed");
        }
        final List<Integer> steps = new ArrayList<>();
        for (int c = 1; c < model.lists() && steps.size() < 30; c *= 2) {
            steps.add(c);
        }
        steps.add(model.lists());
        final int[] probes = steps.stream().mapToInt(Integer::intValue).toArray();
        final IvfRecall.Estimate e;
        try {
            e = IvfRecall.estimate(index, queries, self, truth, k, probes,
                    (int) Math.min(shortlist, Integer.MAX_VALUE), target);
        } catch (CoreException refused) {
            throw new Refusal("fractalsql: the recall estimate failed");
        }
        final StringBuilder out = new StringBuilder("{\"samples\":").append(samples).append(",\"k\":").append(k)
                .append(",\"target\":").append(CFormat.general(target, 6)).append(",\"shortlist\":").append(shortlist)
                .append(",\"rows\":").append(n).append(",\"estimates\":[");
        for (int i = 0; i < probes.length; i++) {
            out.append(i > 0 ? "," : "").append("{\"nprobe\":").append(probes[i])
                    .append(",\"recall\":").append(CFormat.fixed(e.mean()[i], 4))
                    .append(",\"se\":").append(CFormat.fixed(e.error()[i], 4))
                    .append(",\"ci95_low\":").append(CFormat.fixed(e.lower()[i], 4))
                    .append(",\"mean_rows_scanned\":").append(CFormat.fixed(e.rowsScanned()[i], 0)).append('}');
        }
        return out.append("],\"recommended_nprobe\":").append(e.recommended()).append(",\"reaches_target\":")
                .append(e.reached()).append('}').toString();
    }

    /** The bytes a hex value spells, or null when it spells none. */
    private static byte[] unhex(byte[] text)
    {
        try {
            return HexFormat.of().parseHex(new String(text, StandardCharsets.ISO_8859_1));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String openIndex(FlatJson req) throws Refusal
    {
        final byte[] blob = unhex(required(req, "model", "model blob"));
        if (blob == null || blob.length == 0) {
            throw new Refusal("fractalsql: the model blob is not valid hex");
        }
        final Resident r;
        try {
            r = new Resident(IvfModel.load(blob));
        } catch (CoreException e) {
            throw new Refusal("fractalsql: the model blob failed validation (corrupt index?)");
        }
        final String name = "I" + TOKENS.incrementAndGet();
        INDEXES.put(name, r);
        return "{\"token\":\"" + name + "\"," + shape(r.model) + "}";
    }

    private static Resident resident(String token) throws Refusal
    {
        final Resident r = INDEXES.get(token);
        if (r == null) {
            throw new Refusal("fractalsql: no index named '" + token + "'");
        }
        return r;
    }

    private static int probes(FlatJson req)
    {
        return (int) Math.max(1, Math.min(MAX_CELLS, req.whole("nprobe", 8)));
    }

    private static String probe(FlatJson req) throws Refusal, Udf.Failed
    {
        final String token = token(req, "index token");
        final byte[] text = required(req, "query", "query vector");
        final int probes = probes(req);
        final Resident r = resident(token);
        final float[] q = query(text, r.model.dim());
        final int[] cells;
        try {
            cells = r.model.probeCells(q, probes);
        } catch (CoreException e) {
            throw new Refusal("fractalsql: the probe failed");
        }
        final StringBuilder out = new StringBuilder("{\"cells\":[");
        for (int i = 0; i < cells.length; i++) {
            out.append(i > 0 ? "," : "").append(cells[i]);
        }
        return out.append("],\"n\":").append(cells.length).append('}').toString();
    }

    private static String loadCell(FlatJson req) throws Refusal, Udf.Failed
    {
        final String token = token(req, "index token");
        final long cell = req.whole("cell", -1);
        if (cell < 0 || cell >= MAX_CELLS) {
            throw new Refusal("fractalsql: the cell number is out of range");
        }
        final byte[] idText = required(req, "ids", "cell ids");
        final byte[] codeText = required(req, "codes", "cell codes");
        final Resident r = resident(token);
        int n = 1;
        for (byte c : idText) {
            if (c == ',') {
                n++;
            }
        }
        final long[] ids = new long[n];
        int p = 0;
        for (int i = 0; i < n; i++) {
            final Parse.Integer64 id = Parse.strtoll(idText, p, idText.length);
            if (id.end() == p) {
                throw new Refusal("fractalsql: the cell ids are malformed");
            }
            ids[i] = id.value();
            p = id.end();
            if (p < idText.length && idText[p] == ',') {
                p++;
            }
        }
        final byte[] codes = unhex(codeText);
        if (codes == null) {
            throw new Refusal("fractalsql: the cell codes are not valid hex");
        }
        if (codes.length != (long) n * r.model.codeBytes()) {
            throw new Refusal("fractalsql: the cell payload is corrupt (" + codes.length + " code bytes for " + n
                    + " rows)");
        }
        synchronized (r) {
            try {
                r.index.setCell((int) cell, ids, codes);
            } catch (CoreException e) {
                throw new Refusal("fractalsql: out of memory loading the cell");
            }
            final byte[] payload = req.raw("payload");
            if (payload != null && payload.length > 0) {
                final byte[] vectors = unhex(payload);
                if (vectors == null) {
                    throw new Refusal("fractalsql: the cell payload is not valid hex");
                }
                final long rowBytes = r.model.dim() * 2L;
                if (vectors.length != n * rowBytes) {
                    throw new Refusal("fractalsql: the cell payload is corrupt (" + vectors.length + " bytes for "
                            + n + " rows of " + rowBytes + " bytes)");
                }
                final Map<Long, Integer> rows = new HashMap<>(n * 2);
                for (int i = 0; i < n; i++) {
                    rows.putIfAbsent(ids[i], i);
                }
                r.payloads.remove((int) cell);
                r.payloads.put((int) cell, new Cell(rows, vectors));
            }
        }
        return "{\"rows\":" + n + ",\"cell\":" + cell + "}";
    }

    /** The value of an IEEE 754 half precision number. */
    private static float widen(int half)
    {
        final int sign = (half & 0x8000) << 16;
        final int exponent = half >> 10 & 0x1f;
        int mantissa = half & 0x3ff;
        if (exponent == 0) {
            if (mantissa == 0) {
                return Float.intBitsToFloat(sign);
            }
            int shift = -1;
            do {
                shift++;
                mantissa <<= 1;
            } while ((mantissa & 0x400) == 0);
            return Float.intBitsToFloat(sign | 127 - 15 - shift << 23 | (mantissa & 0x3ff) << 13);
        }
        if (exponent == 0x1f) {
            return Float.intBitsToFloat(sign | 0x7f800000 | mantissa << 13);
        }
        return Float.intBitsToFloat(sign | exponent + 127 - 15 << 23 | mantissa << 13);
    }

    /** The cosine distance, accumulated in double precision; 1 when either vector is zero. */
    private static double distance(float[] a, float[] b)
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
        return x == 0.0 || y == 0.0 ? 1.0 : 1.0 - d / (Math.sqrt(x) * Math.sqrt(y));
    }

    /** The stored vector of a row, or null when no cell brought one. */
    private static float[] stored(List<Cell> newestFirst, long id, int dim)
    {
        for (Cell c : newestFirst) {
            final Integer at = c.rows().get(id);
            if (at != null) {
                final float[] v = new float[dim];
                final int from = at * dim * 2;
                for (int k = 0; k < dim; k++) {
                    v[k] = widen(c.vectors()[from + 2 * k] & 0xff | (c.vectors()[from + 2 * k + 1] & 0xff) << 8);
                }
                return v;
            }
        }
        return null;
    }

    private record Candidate(long id, double distance) {}

    private static boolean after(Candidate a, Candidate b)
    {
        return a.distance() > b.distance() || a.distance() == b.distance() && a.id() > b.id();
    }

    private static String search(FlatJson req) throws Refusal, Udf.Failed
    {
        final String token = token(req, "index token");
        final byte[] text = required(req, "query", "query vector");
        final int probes = probes(req);
        final int shortlist = (int) Math.max(1, Math.min(100_000, req.whole("shortlist", 30)));
        final Resident r = resident(token);
        final float[] q = query(text, r.model.dim());
        final IvfIndex.Candidates found;
        final List<Cell> payloads;
        synchronized (r) {
            try {
                found = r.index.search(q, probes, shortlist);
            } catch (CoreException e) {
                throw new Refusal("fractalsql: the index search failed");
            }
            payloads = new ArrayList<>(r.payloads.values());
        }
        java.util.Collections.reverse(payloads);
        final List<Candidate> candidates = new ArrayList<>(found.ids().length);
        final boolean verified = !payloads.isEmpty();
        for (int i = 0; i < found.ids().length; i++) {
            final long id = found.ids()[i];
            if (!verified) {
                candidates.add(new Candidate(id, found.distances()[i]));
                continue;
            }
            Cancel.check();
            // A candidate that cannot be verified is dropped, not returned with an approximate distance.
            final float[] v = stored(payloads, id, r.model.dim());
            if (v != null) {
                candidates.add(new Candidate(id, distance(v, q)));
            }
        }
        if (verified) {
            // By distance, then row id. The approximate order is close to the final one, so this does little work.
            for (int i = 1; i < candidates.size(); i++) {
                final Candidate next = candidates.get(i);
                int j = i;
                for (; j > 0 && after(candidates.get(j - 1), next); j--) {
                    candidates.set(j, candidates.get(j - 1));
                }
                candidates.set(j, next);
            }
        }
        final StringBuilder out = new StringBuilder("{\"candidates\":[");
        for (int i = 0; i < candidates.size(); i++) {
            out.append(i > 0 ? "," : "").append("{\"doc_id\":").append(candidates.get(i).id())
                    .append(",\"distance\":").append(CFormat.general(candidates.get(i).distance(), 17)).append('}');
        }
        return out.append("],\"rows_scanned\":").append(found.rowsScanned()).append(",\"cells_probed\":")
                .append(found.cellsProbed()).append(",\"cells_missing\":").append(found.cellsMissing())
                .append(",\"n\":").append(candidates.size()).append(",\"verified\":").append(verified ? 1 : 0)
                .append(",\"precision\":\"").append(verified ? "fp16" : "approximate").append("\"}").toString();
    }

    /* The exact distances of rows read from the table, narrowed to float as the index build narrows them. */
    private static String verify(FlatJson req) throws Refusal, Udf.Failed
    {
        final byte[] queryText = required(req, "query", "query vector");
        final byte[] corpusText = required(req, "corpus", "corpus");
        final byte[] idText = required(req, "ids", "ids");
        final float[] q = vector(queryText);
        final Rows rows = corpus(corpusText, q.length);
        final StringBuilder distances = new StringBuilder("{\"distances\":[");
        int p = 0;
        for (int i = 0; i < rows.count(); i++) {
            Cancel.check();
            final Parse.Integer64 id = Parse.strtoll(idText, p, idText.length);
            if (id.end() == p) {
                break;
            }
            distances.append(i > 0 ? "," : "").append(CFormat.general(distance(rows.row(i), q), 17));
            p = id.end();
            if (p < idText.length && idText[p] == ',') {
                p++;
            }
        }
        return distances.append("],\"rows\":").append(rows.count()).append('}').toString();
    }

    private static String close(FlatJson req) throws Refusal
    {
        final String token = token(req, "token");
        INDEXES.remove(token);
        MODELS.remove(token);
        return "{\"ok\":1}";
    }
}
