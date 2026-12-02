/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Random mutation of what the daemon reads without having chosen it: vectors,
 * corpora, parameter and index requests, statements to be checked, audit records,
 * the configuration file, request payloads on the wire and the ledger file. A
 * reader may refuse an input in the way it documents; any other exception, thrown
 * or logged, is a finding.
 *
 * <p>usage: Fuzz [seconds [seed]]
 */
public final class Fuzz {

    private static final String[] SEEDS = {
        "[1,2,3]", "[[1,2],[3,4]]", "1,2,3;4,5,6", "[1e309,nan,-inf]", "0x1.8p3,.5,5.", "[[1,2],[3]]",
        "{\"iterations\":3,\"walk\":0.5,\"seed\":18446744073709551615,\"session_id\":7,\"debug\":true}",
        "{\"note\":\"\\\"seed\\\":1\",\"a\":{\"seed\":2},\"seed\":3}",
        "{\"op\":\"load_cell\",\"token\":\"I1\",\"cell\":3,\"ids\":\"1,2,3\",\"codes\":\"00ff\",\"payload\":\"0000\"}",
        "WITH x AS (SELECT 1) SELECT * FROM x", "((SELECT 1))", "SELECT \"a\"\"b\"(1) -- c\n", "SELECT /*! 1 */ 2",
        "SELECT SLE/**/EP(1); INSERT INTO t VALUES (1)", "SELECT 1 INTO /* */ OUTFILE '/tmp/x'",
        "{\"question\":\"q\\ud83d\\ude00\",\"rows\":[[1,\"a\"]],\"n\":1.5e3,\"b\":true,\"z\":null}",
        "[[[[{\"a\":{\"sql\":\"x\"}}]]]]", "socket_path = /tmp/s\nhmac_key_file = /tmp/k\nallowed_uids = 1,2\n",
        "0,1,2", "-1", "999999999999999999999",
    };
    private static final String ALPHABET = "{}[]()\"'`\\,:;.+-eE0123456789 \t\n\r/*!M#_=aAnftrulsx\u0000\u0080\u00ff";

    private Fuzz() {}

    private static byte[] mutate(Random r, byte[] in)
    {
        byte[] b = in.clone();
        for (int n = 1 + r.nextInt(6); n > 0; n--) {
            final int at = b.length == 0 ? 0 : r.nextInt(b.length);
            switch (r.nextInt(5)) {
                case 0 -> {
                    if (b.length > 0) {
                        b[at] = (byte) ALPHABET.charAt(r.nextInt(ALPHABET.length()));
                    }
                }
                case 1 -> {
                    if (b.length > 0) {
                        b[at] = (byte) r.nextInt(256);
                    }
                }
                case 2 -> b = Arrays.copyOf(b, at);
                case 3 -> {
                    final byte[] more = SEEDS[r.nextInt(SEEDS.length)].getBytes(StandardCharsets.UTF_8);
                    final byte[] out = new byte[b.length + more.length];
                    System.arraycopy(b, 0, out, 0, at);
                    System.arraycopy(more, 0, out, at, more.length);
                    System.arraycopy(b, at, out, at + more.length, b.length - at);
                    b = out;
                }
                default -> {
                    if (b.length > 0 && b.length < 20_000) {
                        final byte[] out = Arrays.copyOf(b, b.length * 2);
                        System.arraycopy(b, 0, out, b.length, b.length);
                        b = out;
                    }
                }
            }
        }
        return b;
    }

    @FunctionalInterface
    private interface Reader {
        void read(byte[] input) throws Exception;
    }

    public static void main(String[] args) throws Exception
    {
        final long seconds = args.length > 0 ? Long.parseLong(args[0]) : 30;
        final long seed = args.length > 1 ? Long.parseLong(args[1]) : System.nanoTime();
        final Functions functions = Functions.all();
        final Path config = Files.createTempFile("fsqld-fuzz", ".conf");
        final Wire wire = new Wire(functions);
        final Ledger ledger = new Ledger();
        final ByteArrayOutputStream log = new ByteArrayOutputStream();
        final PrintStream console = System.err;
        System.setErr(new PrintStream(log, true, "UTF-8"));
        final Reader[] readers = {
            Parse::vector,
            b -> Parse.corpus(b, 0),
            b -> Parse.corpus(b, 3),
            Parse::indexes,
            b -> {
                final ParamsJson p = ParamsJson.of(b);
                p.intValue("iterations", 1);
                p.doubleValue("walk", 1);
                p.unsigned("seed", 0);
                p.booleanValue("debug", false);
                p.stringValue("note", 16);
                p.has("session_id");
            },
            b -> {
                final FlatJson j = new FlatJson(b);
                j.string("op", 32);
                j.string("token", 24);
                j.raw("corpus");
                j.number("target", 1);
                j.whole("cell", 1);
            },
            b -> {
                SqlGate.refusal(b, true);
                SqlGate.refusal(b, false);
            },
            AuditRedaction::apply,
            b -> {
                Files.write(config, b);
                try {
                    DaemonConfig.load(config);
                } catch (DaemonConfig.ConfigException refused) {
                    // A configuration that cannot be used.
                }
            },
            b -> VectorFunctions.load(b),
            b -> call(functions, "fractal_index_op", b),
            b -> call(functions, "fractal_config_set", b, b),
            b -> call(functions, "fractal_t2s_check_allowlist", b),
            wire::request,
            wire::request,
            wire::request,
            ledger::damaged,
        };
        final Random r = new Random(seed);
        final long end = System.nanoTime() + seconds * 1_000_000_000L;
        long runs = 0;
        try {
            while (System.nanoTime() < end) {
                final byte[] input = mutate(r, SEEDS[r.nextInt(SEEDS.length)].getBytes(StandardCharsets.UTF_8));
                final Reader reader = readers[(int) (runs % readers.length)];
                final String where = "finding with seed " + seed + " at run " + runs + ", input (hex) "
                        + CFormat.hex(input);
                log.reset();
                try {
                    reader.read(input);
                } catch (Udf.Failed | Udf.Refused refused) {
                    // The documented refusal.
                } catch (Exception | StackOverflowError finding) {
                    console.println(where);
                    keep(where);
                    throw finding;
                }
                // What the server catches to stay up it logs with the exception's class.
                final String logged = log.toString("UTF-8");
                if (logged.contains(" ERROR ") && logged.contains("java.lang.")) {
                    console.println(where);
                    console.print(logged);
                    throw new AssertionError("an exception was logged");
                }
                runs++;
            }
        } finally {
            System.setErr(console);
            Files.deleteIfExists(config);
            ledger.delete();
        }
        System.out.println(runs + " inputs, seed " + seed + ", no findings");
    }

    /**
     * The finding, kept where the run can collect it. The console line is easy to lose in a long
     * log, and the input is what makes a finding reproducible.
     */
    private static void keep(String where)
    {
        final String file = System.getenv("FSQL_FUZZ_FINDING");
        if (file == null || file.isEmpty()) {
            return;
        }
        try {
            Files.writeString(Path.of(file), where + System.lineSeparator(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            // The finding is in the log either way.
        }
    }

    /** Requests as they arrive after authentication: a statement opened, called and closed, with bytes changed. */
    private static final class Wire {
        private final Dispatcher dispatcher = new Dispatcher(new AtomicReference<>(new DaemonConfig()),
                Path.of("/nonexistent/fractalsqld.conf"));
        private final String[] names;
        private final Random r = new Random(1);

        /** The argument counts each function accepts, found by asking it. */
        private final int[][] counts;

        Wire(Functions functions)
        {
            names = new String[FunctionTable.ROWS.length];
            counts = new int[names.length][];
            for (int i = 0; i < names.length; i++) {
                names[i] = FunctionTable.ROWS[i][0];
                final List<Integer> accepted = new ArrayList<>();
                for (int n = 0; n <= 16; n++) {
                    try {
                        functions.get(names[i]).opener()
                                .open(new Udf.Statement(new int[n], new byte[n][])).close();
                        accepted.add(n);
                    } catch (Udf.Refused refused) {
                        // Not this many.
                    }
                }
                counts[i] = accepted.stream().mapToInt(Integer::intValue).toArray();
            }
        }

        /** Arguments of the given wire types, as an init or a call carries them. */
        private byte[] arguments(int[] types, byte[] text)
        {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.writeBytes(le(4).putInt(types.length).array());
            for (int type : types) {
                final boolean isNull = r.nextInt(14) == 0;
                final long[] numbers = {0, 1, -1, 2, 7, 64, 4096, Integer.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE};
                final byte[] value;
                if (isNull) {
                    value = new byte[0];
                } else if (type == Protocol.T_INT) {
                    value = le(8).putLong(numbers[r.nextInt(numbers.length)]).array();
                } else if (type == Protocol.T_REAL) {
                    value = le(8).putDouble(r.nextInt(5) == 0 ? Double.NaN : r.nextInt(100) - 3.5).array();
                } else {
                    value = r.nextBoolean() ? text : SEEDS[r.nextInt(SEEDS.length)].getBytes(StandardCharsets.UTF_8);
                }
                out.writeBytes(le(6).put((byte) type).put((byte) (isNull ? 1 : 0)).putInt(value.length).array());
                out.writeBytes(value);
            }
            return out.toByteArray();
        }

        private static ByteBuffer le(int n)
        {
            return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
        }

        private IdempotencyCache.Reply send(int opcode, long token, byte[] payload)
        {
            final byte[] header = Protocol.encode(opcode, 0, 1, token, payload.length);
            return dispatcher.dispatch(1, 1000, Protocol.decode(header), new Dispatcher.Inbound(payload));
        }

        void request(byte[] input)
        {
            final int which = r.nextInt(names.length);
            final byte[] name = names[which].getBytes(StandardCharsets.UTF_8);
            final int n = r.nextInt(10) == 0 || counts[which].length == 0 ? r.nextInt(8)
                    : counts[which][r.nextInt(counts[which].length)];
            final int[] types = new int[n];
            for (int i = 0; i < n; i++) {
                types[i] = 1 + r.nextInt(3);
            }
            final byte[] first = arguments(types, input);
            byte[] init = le(1 + name.length + first.length).put((byte) name.length).put(name).put(first).array();
            if (r.nextInt(16) == 0) {
                init = mutate(r, init);
            }
            final IdempotencyCache.Reply opened = send(Protocol.OP_UDF_INIT, 0, init);
            if (opened.status() != Protocol.OK) {
                return;
            }
            // The reply names the types the function wants its values in.
            final long id = Protocol.u64(opened.body(), 0);
            final int[] wanted = new int[(int) Protocol.u32(opened.body(), 13)];
            for (int i = 0; i < wanted.length; i++) {
                wanted[i] = opened.body()[17 + i];
            }
            final byte[] args = arguments(wanted, input);
            byte[] call = le(1 + name.length + 8 + args.length).put((byte) name.length).put(name).putLong(id)
                    .put(args).array();
            if (r.nextInt(10) == 0) {
                call = mutate(r, call);
            }
            send(Protocol.OP_UDF_CALL, r.nextInt(4), call);
            if (r.nextInt(16) == 0) {
                final int[] others = {Protocol.OP_PING, Protocol.OP_VERSION, Protocol.OP_UDF_DEINIT,
                    Protocol.OP_CANCEL, Protocol.OP_RELOAD, 0x7777};
                send(others[r.nextInt(others.length)], 0, r.nextBoolean() ? new byte[0] : input);
            }
            send(Protocol.OP_UDF_DEINIT, 0, le(8).putLong(id).array());
            dispatcher.releaseOwner(1);
        }
    }

    /** A ledger with a few records, damaged in the file or its head, then read, checked and appended to. */
    private static final class Ledger {
        private final Path dir;
        private final Path file;
        private final Random r = new Random(2);

        Ledger() throws IOException
        {
            dir = Files.createTempDirectory("fsqld-fuzz-ledger");
            file = dir.resolve("ledger.dat");
        }

        private void settings(boolean keyed) throws IOException
        {
            final DaemonConfig c = new DaemonConfig();
            c.enterpriseLedgerPath = file.toString();
            c.enterpriseLedgerKey = keyed ? "fuzz-key" : "";
            c.present = DaemonConfig.P_ENT_LEDGER_PATH | DaemonConfig.P_ENT_LEDGER_KEY;
            Settings.apply(c);
        }

        void delete() throws IOException
        {
            try (var files = Files.list(dir)) {
                for (Path p : files.toList()) {
                    Files.delete(p);
                }
            }
            Files.delete(dir);
        }

        void damaged(byte[] input) throws IOException
        {
            settings(r.nextBoolean());
            try (var files = Files.list(dir)) {
                for (Path p : files.toList()) {
                    Files.delete(p);
                }
            }
            for (int i = r.nextInt(4); i >= 0; i--) {
                LedgerFile.INSTANCE.writeEntry(1 + r.nextInt(2), input);
            }
            final List<Path> written;
            try (var files = Files.list(dir)) {
                written = files.toList();
            }
            final Path victim = written.get(r.nextInt(written.size()));
            Files.write(victim, mutate(r, Files.readAllBytes(victim)));
            settings(r.nextBoolean());
            final int kind = 1 + r.nextInt(3);
            LedgerFile.INSTANCE.verify(kind);
            LedgerFile.INSTANCE.latestIsSound(kind);
            try {
                LedgerFile.INSTANCE.readEntry(kind);
                LedgerFile.INSTANCE.writeEntry(kind, input);
            } catch (IOException refused) {
                // A ledger that cannot be used says so.
            }
            LedgerFile.INSTANCE.verify(kind);
        }
    }

    /** One call of a function, with the arguments it asks for taken from the inputs and zero otherwise. */
    private static void call(Functions functions, String name, byte[]... inputs) throws Udf.Refused, Udf.Failed
    {
        final int arguments = name.equals("fractal_config_set") ? 3 : 1;
        final Udf.Statement st = new Udf.Statement(new int[arguments], new byte[arguments][]);
        final Udf.Body body = functions.get(name).opener().open(st);
        final byte[][] values = new byte[arguments][];
        for (int i = 0; i < arguments; i++) {
            values[i] = i < inputs.length ? inputs[i] : new byte[8];
        }
        try {
            body.call(new Udf.Row(st.types, values));
        } finally {
            body.close();
        }
    }
}
