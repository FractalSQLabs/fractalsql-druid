/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

/**
 * Random mutation of what the server parses: protocol messages, JSON text and vector text.
 *
 * <p>Usage: {@code Fuzz jsonrpc|vectors SECONDS SEED_DIR [SEED]}. Every file of the seed directory is replayed first.
 * A message must always be answered with one JSON document or with nothing; a parser may refuse its input only with its
 * own error. The first input that breaks this is written to {@code crash-<target>} and the run fails.
 */
public final class Fuzz {

    private static final String[] WORDS = {
        "{", "}", "[", "]", ",", ":", "\"", "\\", "\\u", "\\ud800", "null", "true", "false", "-", "+", ".", "e", "E",
        "0", "1", "9223372036854775808", "18446744073709551616", "1e999", "NaN", "inf", "0x", "jsonrpc", "2.0",
        "method", "params", "id", "name", "arguments", "uri", "tools/call", "tools/list", "prompts/get",
        "resources/read", "initialize", "notifications/cancelled", "requestId", "fractal_vector_add",
        "fractal_config_set", "fractalsql://ledger/", "context_id", "auto_execute", " ", "\t", "\r", "é", "\u0000"};

    private Fuzz() {}

    private static Server server()
    {
        final Db.Config config = new Db.Config();
        config.druidUrl = "http://127.0.0.1:1";   // nothing listens: a call that reaches the database fails at once
        final Db db = new Db(config, Main.ENGINE_VERSION);
        return new Server(Main.NAME, Main.VERSION, false, false, Tools.all(db, new Handlers.RowLimits(1000)),
                new Support.Limits(50, 5, 5, 1000), db);
    }

    private static void protocol(Server server, byte[] input)
    {
        final String reply = server.handle(input, "fuzz", new Server.Options());
        if (reply != null) {
            Json.parse(reply);
        }
    }

    private static void parsers(byte[] input)
    {
        final String text = new String(input, StandardCharsets.UTF_8);
        final float[] vector = Vectors.parseText(text);
        if (vector != null && vector.length <= 0xffff && Vectors.unpack(Vectors.pack(vector)) == null) {
            throw new IllegalStateException("a packed vector did not unpack");
        }
        Vectors.unpack(input);
        try {
            Vectors.numbers(input);
        } catch (Support.ToolError e) {
            // refused
        }
        try {
            Vectors.bytes(text, "x");
        } catch (Support.ToolError e) {
            // refused
        }
        Support.sanitizeSecrets(text);
        if (Json.nestsTooDeep(text)) {
            return;
        }
        final Object value;
        try {
            value = Json.parse(input);
        } catch (Json.Malformed e) {
            return;
        }
        final String written = Json.dump(value);
        if (!Json.dump(Json.parse(written)).equals(written)) {
            throw new IllegalStateException("a document changed when it was written and read again");
        }
        try {
            Vectors.text(value, "v");
        } catch (Support.ToolError e) {
            // refused
        }
    }

    private static byte[] mutate(Random random, List<byte[]> seeds)
    {
        byte[] data = seeds.get(random.nextInt(seeds.size()));
        for (int rounds = 1 + random.nextInt(6); rounds > 0; rounds--) {
            final int at = data.length == 0 ? 0 : random.nextInt(data.length + 1);
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(data, 0, at);
            switch (random.nextInt(5)) {
                case 0:
                    out.writeBytes(WORDS[random.nextInt(WORDS.length)].getBytes(StandardCharsets.UTF_8));
                    out.write(data, at, data.length - at);
                    break;
                case 1:
                    if (at < data.length) {
                        out.write(random.nextInt(256));
                        out.write(data, at + 1, data.length - at - 1);
                    }
                    break;
                case 2: {
                    final int skip = Math.min(data.length - at, 1 + random.nextInt(16));
                    out.write(data, at + skip, data.length - at - skip);
                    break;
                }
                case 3: {
                    final byte[] other = seeds.get(random.nextInt(seeds.size()));
                    final int from = other.length == 0 ? 0 : random.nextInt(other.length);
                    out.write(other, from, other.length - from);
                    break;
                }
                default: {
                    final String word = WORDS[random.nextInt(WORDS.length)];
                    out.writeBytes(word.repeat(1 + random.nextInt(random.nextInt(200) == 0 ? 3000 : 8))
                            .getBytes(StandardCharsets.UTF_8));
                    out.write(data, at, data.length - at);
                }
            }
            data = out.toByteArray();
            if (data.length > 1 << 16) {
                data = Arrays.copyOf(data, 1 << 16);
            }
        }
        return data;
    }

    public static void main(String[] args) throws IOException
    {
        final String target = args[0];
        final long seconds = Long.parseLong(args[1]);
        final long seed = args.length > 3 ? Long.parseLong(args[3]) : System.nanoTime();
        final PrintStream report = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        final List<byte[]> seeds = new ArrayList<>();
        try (Stream<Path> files = Files.list(Path.of(args[2]))) {
            for (Path p : (Iterable<Path>) files.sorted()::iterator) {
                if (Files.isRegularFile(p)) {
                    seeds.add(Files.readAllBytes(p));
                }
            }
        }
        seeds.add("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"fractal_vector_norm\",\"arguments\":{\"v\":[1,2]}}}"
                .getBytes(StandardCharsets.UTF_8));
        seeds.add("[1.5, -2e3, 0x1p3, \"4\"]".getBytes(StandardCharsets.UTF_8));
        final Server server = target.equals("jsonrpc") ? server() : null;
        Support.quiet();   // the server's log is not part of the run
        final Random random = new Random(seed);
        final long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        long inputs = 0;
        byte[] input = new byte[0];
        try {
            for (byte[] s : seeds) {
                input = s;
                if (server != null) {
                    protocol(server, s);
                } else {
                    parsers(s);
                }
                inputs++;
            }
            while (System.nanoTime() < deadline) {
                input = mutate(random, seeds);
                if (server != null) {
                    protocol(server, input);
                } else {
                    parsers(input);
                }
                inputs++;
            }
        } catch (Throwable e) {   // whatever escapes is the finding
            Files.write(Path.of("crash-" + target), input);
            report.println(target + " failed after " + inputs + " inputs, seed " + seed + ": " + e);
            e.printStackTrace(report);
            System.exit(1);
        }
        report.println(inputs + " inputs, seed " + seed + " (" + target + ", " + seeds.size() + " seeds): no failure");
        System.exit(0);
    }
}
