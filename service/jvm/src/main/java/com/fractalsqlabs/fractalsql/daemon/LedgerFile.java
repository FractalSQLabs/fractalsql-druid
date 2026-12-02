/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.StorageVfs;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The ledger on disk: one append-only file holding a hash chain per kind of
 * record (1 is the feedback ledger, 2 the decision audit).
 *
 * <p>A record's hash covers the hash of the record before it of the same kind,
 * its bytes and, when a ledger key is set, an HMAC of its bytes. A record that
 * is rewritten or removed breaks the next one's link. A chain cannot show that
 * its newest records were cut off, so a head file beside the ledger keeps the
 * number of records each chain ever had, and the head can be published off the
 * host as well ({@code FSQL_LEDGER_ANCHOR_LOG=stderr|syslog}). A CSV mirror of
 * the records is written for querying; the chain is the authority.
 *
 * <p>The file layout is the same on every platform: a 9 byte header, then each
 * record as kind (u32), length (u32), has-MAC (u8), sealed (u8), 2 reserved
 * bytes, MAC, previous hash and own hash (32 bytes each), the time in seconds
 * (i64) and the bytes, little-endian.
 */
final class LedgerFile implements StorageVfs {

    static final LedgerFile INSTANCE = new LedgerFile();

    private static final byte[] HEADER = {'F', 'S', 'Q', 'L', 'L', 'D', 'G', 'R', 1};
    private static final int HASH = 32;
    private static final int RECORD_HEADER = 12 + 3 * HASH + 8;
    private static final int MAX_BLOB = 64 * 1024 * 1024;
    private static final int MAX_KIND = 16;
    private static final int MAX_HEAD_RECORDS = MAX_KIND + 1;
    private static final long DEFAULT_MAX_BYTES = 1L << 30;
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    /** One writer or reader of the files at a time, as one process shares them among all connections. */
    private final Object lock = new Object();

    private LedgerFile() {}

    private static String path()
    {
        final String p = Settings.current().ledgerPath();
        return p == null || p.isEmpty() ? "fractalsql_ledger.dat" : p;
    }

    private static byte[] key()
    {
        final String k = Settings.current().ledgerKey();
        return k == null || k.isEmpty() ? null : k.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] sha256(byte[]... parts)
    {
        try {
            final MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) {
                d.update(p);
            }
            return d.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static byte[] hmac(byte[] key, byte[] message)
    {
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /* ---- files readable by their owner only ---- */

    private static void tighten(Path p)
    {
        try {
            if (Files.isRegularFile(p) && !Files.getPosixFilePermissions(p).equals(OWNER_ONLY)) {
                Files.setPosixFilePermissions(p, OWNER_ONLY);
            }
        } catch (IOException | UnsupportedOperationException e) {
            // The permissions are tightened where the file system allows it.
        }
    }

    private static FileChannel reading(Path p) throws IOException
    {
        final FileChannel c = FileChannel.open(p, StandardOpenOption.READ);
        tighten(p);
        return c;
    }

    private static FileChannel writing(Path p, StandardOpenOption... options) throws IOException
    {
        // A device accepts writes and keeps none of them, so a ledger must be a real file.
        if (Files.exists(p) && !Files.isRegularFile(p)) {
            throw new IOException(p + " is not a regular file");
        }
        final Set<StandardOpenOption> set = new java.util.HashSet<>(Arrays.asList(options));
        set.add(StandardOpenOption.WRITE);
        final FileChannel c = FileChannel.open(p, set, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        tighten(p);
        return c;
    }

    private static boolean read(FileChannel c, long at, ByteBuffer into) throws IOException
    {
        while (into.hasRemaining()) {
            final int n = c.read(into, at);
            if (n < 0) {
                return false;
            }
            at += n;
        }
        return true;
    }

    private static void write(FileChannel c, ByteBuffer from) throws IOException
    {
        while (from.hasRemaining()) {
            c.write(from);
        }
    }

    private static boolean headerIsRight(FileChannel c) throws IOException
    {
        final ByteBuffer h = ByteBuffer.allocate(HEADER.length);
        return read(c, 0, h) && Arrays.equals(h.array(), HEADER);
    }

    /* ---- walking the records ---- */

    /** A record's fixed fields, and where its bytes are. */
    private record Entry(long start, int kind, int length, boolean hasMac, byte[] mac, byte[] previous, byte[] hash) {
        long blobAt()
        {
            return start + RECORD_HEADER;
        }

        long end()
        {
            return blobAt() + length;
        }
    }

    /** A walk over the records from the first. */
    private static final class Walk {
        private final FileChannel c;
        private final long size;
        /** Where the next record starts: the end of the last complete one. */
        long next = HEADER.length;
        /** Why the walk stopped before the end of the file, or null. */
        String broken;

        Walk(FileChannel c) throws IOException
        {
            this.c = c;
            this.size = c.size();
        }

        /** The next record, or null at the end of the file or at a record that cannot be read. */
        Entry next() throws IOException
        {
            // Fewer bytes than a kind needs are taken as the end of the file.
            if (size - next < 4) {
                return null;
            }
            final ByteBuffer h = ByteBuffer.allocate(RECORD_HEADER).order(ByteOrder.LITTLE_ENDIAN);
            if (size - next < RECORD_HEADER || !read(c, next, h)) {
                broken = "truncated or corrupt record";
                return null;
            }
            h.flip();
            final int kind = h.getInt();
            final int length = h.getInt();
            final boolean hasMac = h.get() != 0;
            h.position(12);
            final byte[] mac = new byte[HASH];
            final byte[] previous = new byte[HASH];
            final byte[] hash = new byte[HASH];
            h.get(mac).get(previous).get(hash);
            // The length is checked before it sizes anything.
            if (length < 0 || length > MAX_BLOB) {
                broken = "record blob length out of range";
                return null;
            }
            if (size - next - RECORD_HEADER < length) {
                broken = "truncated blob";
                return null;
            }
            final Entry e = new Entry(next, kind, length, hasMac, mac, previous, hash);
            next = e.end();
            return e;
        }

        byte[] bytes(Entry e) throws IOException
        {
            final ByteBuffer b = ByteBuffer.allocate(e.length());
            if (!read(c, e.blobAt(), b)) {
                throw new IOException("the ledger changed while it was read");
            }
            return b.array();
        }
    }

    /** The last two records of a kind, with the counts of records seen. */
    private record Tail(Entry latest, Entry prior, long records, long ofKind, long end) {}

    /** The tail of a chain, or null when a record cannot be read. */
    private static Tail tail(Walk walk, int kind) throws IOException
    {
        Entry latest = null;
        Entry prior = null;
        long records = 0;
        long ofKind = 0;
        for (Entry e = walk.next(); e != null; e = walk.next()) {
            records++;
            if (e.kind() == kind) {
                ofKind++;
                prior = latest;
                latest = e;
            }
        }
        return walk.broken != null ? null : new Tail(latest, prior, records, ofKind, walk.next);
    }

    /** Cuts the file after its last complete record: what a crash in the middle of an append leaves behind. */
    private static void repair(Path p) throws IOException
    {
        final long end;
        try (FileChannel c = reading(p)) {
            if (!headerIsRight(c)) {
                throw new IOException("bad ledger header");
            }
            final Walk walk = new Walk(c);
            while (walk.next() != null) {
                // Walking to the first record that cannot be read.
            }
            if (walk.broken == null) {
                return;
            }
            end = walk.next;
        }
        try (FileChannel c = writing(p)) {
            c.truncate(end);
        }
    }

    /* ---- writing ---- */

    private static long maxBytes()
    {
        final String v = System.getenv("FRACTALSQL_LEDGER_MAX_BYTES");
        if (v != null && !v.isEmpty()) {
            final byte[] b = v.getBytes(StandardCharsets.UTF_8);
            final Parse.Integer64 n = Parse.strtoll(b, 0, b.length);
            if (n.end() == b.length && n.value() >= 0) {
                return n.value();
            }
        }
        return DEFAULT_MAX_BYTES;
    }

    /** Appends a record to a kind's chain, and returns once it is on disk. */
    @Override
    public void writeEntry(int kind, byte[] payload) throws IOException
    {
        // A record under a kind nothing reads would never be verified, and one the readers refuse would be cut off.
        if (kind < 1 || kind > MAX_KIND) {
            throw failed("kind out of range", null);
        }
        if (payload.length > MAX_BLOB) {
            throw failed("oversize blob", null);
        }
        synchronized (lock) {
            try {
                append(kind, payload);
            } catch (IOException e) {
                throw failed(e.getMessage(), e);
            }
        }
    }

    private static IOException failed(String where, IOException cause)
    {
        Log.error("ledger: write failed: " + where);
        return cause != null ? cause : new IOException(where);
    }

    private static void append(int kind, byte[] payload) throws IOException
    {
        final Path p = Path.of(path());
        // An empty file is a ledger that never got its header, not a damaged one.
        try (FileChannel c = writing(p, StandardOpenOption.CREATE, StandardOpenOption.READ)) {
            final long size = c.size();
            final long limit = maxBytes();
            if (limit > 0 && size >= limit && size > 0) {
                throw new IOException("ledger full (FRACTALSQL_LEDGER_MAX_BYTES)");
            }
            if (size == 0) {
                write(c, ByteBuffer.wrap(HEADER));
            } else if (!headerIsRight(c)) {
                throw new IOException("bad ledger header");
            }
        }
        Tail tail;
        try (FileChannel c = reading(p)) {
            tail = tail(new Walk(c), kind);
        }
        if (tail == null) {
            repair(p);
            try (FileChannel c = reading(p)) {
                tail = tail(new Walk(c), kind);
            }
            if (tail == null) {
                throw new IOException("rescan after repair");
            }
        }
        final byte[] previous = tail.latest() == null ? new byte[HASH] : tail.latest().hash();
        final byte[] key = key();
        final byte[] mac = key == null ? null : hmac(key, payload);
        final byte[] hash = mac == null ? sha256(previous, payload) : sha256(previous, payload, mac);
        final byte[] macField = mac == null ? new byte[HASH] : mac;
        final long now = System.currentTimeMillis() / 1000;
        final ByteBuffer record = ByteBuffer.allocate(RECORD_HEADER + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        record.putInt(kind).putInt(payload.length).put((byte) (mac == null ? 0 : 1)).put((byte) 0).putShort((short) 0);
        record.put(macField).put(previous).put(hash).putLong(now).put(payload).flip();
        try (FileChannel c = writing(p, StandardOpenOption.APPEND)) {
            // Bytes too few to be a record must not be left in front of the new one.
            if (c.size() > tail.end()) {
                try (FileChannel cut = writing(p)) {
                    cut.truncate(tail.end());
                }
            }
            write(c, record);
            c.force(true);
        }
        mirror(kind, payload, mac, previous, hash, now, tail.records());
        long rows = updateHead(kind, tail.ofKind());
        if (rows < 0) {
            rows = tail.ofKind() + 1;
        }
        publish(kind, rows, hash);
    }

    /* The mirror is a convenience: its failure leaves the chain whole and is not the caller's. */
    private static void mirror(int kind, byte[] payload, byte[] mac, byte[] previous, byte[] hash, long updated,
            long records)
    {
        final String name = path();
        if (name.getBytes(StandardCharsets.UTF_8).length + 4 >= 4096) {
            return;
        }
        final Path p = Path.of(name + ".csv");
        try {
            // The id is the record's place in the chain, and never one the mirror has used.
            long lines = 0;
            if (Files.isRegularFile(p)) {
                try (var in = Files.newInputStream(p)) {
                    final byte[] buffer = new byte[65536];
                    for (int n = in.read(buffer); n > 0; n = in.read(buffer)) {
                        for (int i = 0; i < n; i++) {
                            if (buffer[i] == '\n') {
                                lines++;
                            }
                        }
                    }
                }
            }
            final String line = Math.max(records + 1, lines + 1) + "," + kind + ","
                    + Base64.getEncoder().encodeToString(payload) + "," + (mac == null ? "" : CFormat.hex(mac)) + ","
                    + CFormat.hex(previous) + "," + CFormat.hex(hash) + ",0," + updated + "\n";
            try (FileChannel c = writing(p, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                write(c, ByteBuffer.wrap(line.getBytes(StandardCharsets.US_ASCII)));
            }
        } catch (IOException e) {
            Log.warn("ledger: the CSV mirror was not written: " + e.getMessage());
        }
    }

    /* ---- the head file ---- */

    /** The number of rows a kind's chain ever had, and an HMAC of that when a key is set. */
    private static final class Head {
        int kind = -1;
        long rows = -1;
        byte[] mac;
    }

    private static Path headPath()
    {
        return Path.of(path() + ".head");
    }

    private static int skipBlank(byte[] s, int p)
    {
        while (p < s.length && (s[p] == ' ' || s[p] == '\t')) {
            p++;
        }
        return p;
    }

    private static boolean ends(byte[] s, int p)
    {
        return p >= s.length || s[p] == 0 || s[p] == '\n' || s[p] == '\r';
    }

    private static boolean starts(byte[] s, int p, String word)
    {
        if (s.length - p < word.length()) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            if (s[p + i] != word.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** A head line: {@code kind=<n> rows=<n> [mac=<hex>]}, or the two numbers alone; null when it is neither. */
    private static Head parse(byte[] s)
    {
        final Head h = new Head();
        int p = skipBlank(s, 0);
        if (p < s.length && s[p] >= '0' && s[p] <= '9') {
            final Parse.Integer64 k = Parse.strtoll(s, p, s.length);
            p = skipBlank(s, k.end());
            if (p >= s.length || s[p] < '0' || s[p] > '9') {
                return null;
            }
            final Parse.Integer64 rows = Parse.strtoll(s, p, s.length);
            if (!ends(s, skipBlank(s, rows.end()))) {
                return null;
            }
            h.kind = (int) k.value();
            h.rows = rows.value();
            return h;
        }
        while (p < s.length && s[p] != 0) {
            p = skipBlank(s, p);
            if (ends(s, p)) {
                break;
            }
            if (starts(s, p, "kind=") || starts(s, p, "rows=")) {
                final boolean kind = s[p] == 'k';
                p += 5;
                final Parse.Integer64 n = Parse.strtoll(s, p, s.length);
                if (n.end() == p) {
                    return null;
                }
                if (kind) {
                    h.kind = (int) n.value();
                } else {
                    h.rows = n.value();
                }
                p = n.end();
            } else if (starts(s, p, "mac=")) {
                p += 4;
                if (s.length - p < HASH * 2) {
                    return null;
                }
                final byte[] mac = new byte[HASH];
                for (int i = 0; i < HASH; i++) {
                    final int hi = Character.digit((char) (s[p + 2 * i] & 0xff), 16);
                    final int lo = Character.digit((char) (s[p + 2 * i + 1] & 0xff), 16);
                    if (hi < 0 || lo < 0) {
                        return null;
                    }
                    mac[i] = (byte) (hi << 4 | lo);
                }
                h.mac = mac;
                p += HASH * 2;
            } else {
                return null;
            }
        }
        return h.kind >= 0 && h.rows >= 0 ? h : null;
    }

    /** The head records; none when there is no head file, null when it is damaged. */
    private static List<Head> readHead()
    {
        final List<Head> out = new ArrayList<>();
        final byte[] text;
        try (FileChannel c = reading(headPath())) {
            final ByteBuffer b = ByteBuffer.allocate((int) Math.min(c.size(), 65536));
            read(c, 0, b);
            text = b.array();
        } catch (IOException e) {
            return out;
        }
        int from = 0;
        while (from < text.length && out.size() < MAX_HEAD_RECORDS) {
            int to = from;
            while (to < text.length && to - from < 511 && text[to] != '\n') {
                to++;
            }
            if (to < text.length && text[to] == '\n') {
                to++;
            }
            final byte[] line = Arrays.copyOfRange(text, from, to);
            from = to;
            final int q = skipBlank(line, 0);
            if (ends(line, q) || line[q] == '#') {
                continue;
            }
            final Head h = parse(line);
            if (h == null) {
                return null;
            }
            out.add(h);
        }
        return out;
    }

    private static byte[] headMac(byte[] key, int kind, long rows)
    {
        return hmac(key, ("kind=" + kind + " rows=" + rows).getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * Counts the record just appended in the head file, which only ever counts up,
     * so a chain cut short cannot take the count down with it. Returns the count,
     * or -1 when the file has no room for the kind.
     */
    private static long updateHead(int kind, long chainRows)
    {
        List<Head> heads = readHead();
        if (heads == null) {
            // The head is derived from the chain, so a damaged one is replaced.
            heads = new ArrayList<>();
        }
        Head h = null;
        for (Head x : heads) {
            if (x.kind == kind) {
                h = x;
                break;
            }
        }
        if (h == null) {
            if (heads.size() >= MAX_HEAD_RECORDS) {
                return -1;
            }
            h = new Head();
            h.kind = kind;
            h.rows = 0;
            heads.add(h);
        }
        h.rows = Math.max(h.rows, chainRows + 1);
        final byte[] key = key();
        h.mac = key == null ? null : headMac(key, kind, h.rows);

        final StringBuilder text = new StringBuilder();
        for (Head x : heads) {
            text.append("kind=").append(x.kind).append(" rows=").append(x.rows);
            if (x.mac != null) {
                text.append(" mac=").append(CFormat.hex(x.mac));
            }
            text.append('\n');
        }
        final Path target = headPath();
        final Path staged = Path.of(target + ".tmp");
        try {
            // The name is predictable, so whatever is there goes, and the file is created anew.
            Files.deleteIfExists(staged);
            try (FileChannel c = writing(staged, StandardOpenOption.CREATE_NEW)) {
                write(c, ByteBuffer.wrap(text.toString().getBytes(StandardCharsets.US_ASCII)));
                c.force(true);
            }
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Log.warn("ledger: could not update the head file " + target + ": " + e.getMessage());
            try {
                Files.deleteIfExists(staged);
            } catch (IOException ignored) {
                // Nothing more to tidy.
            }
        }
        return h.rows;
    }

    /** Why the head file disagrees with the key in use, or null. */
    private static String checkHead(int kind)
    {
        final List<Head> heads = readHead();
        if (heads == null) {
            return "the head file is corrupt or was edited by hand";
        }
        for (Head h : heads) {
            if (h.kind != kind) {
                continue;
            }
            final byte[] key = key();
            if (key != null) {
                if (h.mac == null) {
                    return "the head record has no MAC (it was written before the ledger key was set)";
                }
                if (!MessageDigest.isEqual(headMac(key, h.kind, h.rows), h.mac)) {
                    return "the head record's MAC does not match its contents (the head was edited by hand)";
                }
            }
            break;
        }
        return null;
    }

    private static long recordedRows(long kind)
    {
        if (kind < 1 || kind > MAX_KIND) {
            return 0;
        }
        final List<Head> heads = readHead();
        if (heads != null) {
            for (Head h : heads) {
                if (h.kind == kind) {
                    return h.rows;
                }
            }
        }
        return 0;
    }

    /** Forgets the counts, after a reset that is meant to start the ledger over. */
    void clearHead()
    {
        synchronized (lock) {
            try {
                Files.deleteIfExists(headPath());
            } catch (IOException e) {
                Log.warn("ledger: could not remove the head file: " + e.getMessage());
            }
        }
    }

    /* ---- publishing the head ---- */

    private static final String ANCHOR = String.valueOf(System.getenv("FSQL_LEDGER_ANCHOR_LOG"));

    private static void publish(int kind, long rows, byte[] hash)
    {
        final boolean stderr = ANCHOR.equalsIgnoreCase("stderr");
        final boolean syslog = ANCHOR.equalsIgnoreCase("syslog");
        if (!stderr && !syslog) {
            return;
        }
        final String line = "{\"event\":\"ledger_head\",\"kind\":" + kind + ",\"rows\":" + rows + ",\"hash\":\""
                + CFormat.hex(hash) + "\"}";
        if (syslog) {
            // Java cannot reach the system log's socket itself; the system's own tool can.
            try {
                final Process logger = new ProcessBuilder("logger", "-t", "fractalsqld", "-p", "user.info", "--", line)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                if (logger.waitFor() == 0) {
                    return;
                }
            } catch (IOException e) {
                // Reported below.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Log.warn("ledger: the system log could not be written");
        }
        System.err.println(line);
    }

    /* ---- reading ---- */

    /** The latest record of a kind. */
    @Override
    public byte[] readEntry(int kind) throws IOException
    {
        if (kind < 1 || kind > MAX_KIND) {
            throw new IOException("kind out of range");
        }
        synchronized (lock) {
            try (FileChannel c = reading(Path.of(path()))) {
                if (!headerIsRight(c)) {
                    throw new IOException("bad ledger header");
                }
                final Walk walk = new Walk(c);
                final Tail tail = tail(walk, kind);
                if (tail == null || tail.latest() == null) {
                    throw new IOException("no ledger record");
                }
                return walk.bytes(tail.latest());
            }
        }
    }

    @Override
    public void seal()
    {
        // Every write is already on disk.
    }

    /**
     * Checks the latest record of a kind before it is loaded: its hash, its link
     * to the record before it, and its MAC when a key is set. A missing or empty
     * chain passes.
     */
    boolean latestIsSound(int kind)
    {
        synchronized (lock) {
            try (FileChannel c = reading(Path.of(path()))) {
                if (!headerIsRight(c)) {
                    return false;
                }
                final Walk walk = new Walk(c);
                final Tail tail = tail(walk, kind);
                if (tail == null) {
                    return false;
                }
                final Entry latest = tail.latest();
                if (latest == null) {
                    return true;
                }
                final byte[] blob = walk.bytes(latest);
                final byte[] key = key();
                if (key != null && (!latest.hasMac() || !MessageDigest.isEqual(hmac(key, blob), latest.mac()))) {
                    return false;
                }
                final byte[] hash = latest.hasMac() ? sha256(latest.previous(), blob, latest.mac())
                        : sha256(latest.previous(), blob);
                final byte[] expected = tail.prior() == null ? new byte[HASH] : tail.prior().hash();
                return Arrays.equals(hash, latest.hash()) && Arrays.equals(latest.previous(), expected);
            } catch (NoSuchFileException e) {
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    private static String report(long firstFailure, String reason)
    {
        return "{\"ok\":false,\"first_failure_id\":" + firstFailure + ",\"reason\":\"" + reason + "\"}";
    }

    private static String verified(long rows)
    {
        return "{\"ok\":true,\"rows_verified\":" + rows + "}";
    }

    /**
     * Walks a whole chain and reports the first thing wrong with it. The record
     * number reported is the one in the file, counting every kind.
     *
     * @param kind the chain, read as an unsigned 32 bit number
     */
    String verify(int kind)
    {
        synchronized (lock) {
            final Path p = Path.of(path());
            try (FileChannel c = reading(p)) {
                if (Files.isDirectory(p) || !headerIsRight(c)) {
                    return report(0, "bad ledger file header");
                }
                final Walk walk = new Walk(c);
                final String result = walkChain(walk, kind);
                if (walk.broken == null || !cutUnreadableTail(p, kind)) {
                    return result;
                }
                // The tail was a write that was in flight when the daemon died: it was never answered, so
                // it was never part of the chain. It is cut now, and the chain that is left is checked.
                try (FileChannel again = reading(p)) {
                    return walkChain(new Walk(again), kind);
                }
            } catch (NoSuchFileException | java.nio.file.AccessDeniedException e) {
                return recordedRows(kind & 0xffffffffL) > 0
                        ? report(0, "ledger file is missing but rows were recorded (wiped or replaced)")
                        : verified(0);
            } catch (IOException e) {
                return report(0, "bad ledger file header");
            }
        }
    }

    /**
     * Cuts a tail that cannot be read, when the head file shows that nothing it counted is missing. A
     * record that cannot be read was never answered, so it was never in the chain, and cutting it leaves
     * the chain whole. A tail that was cut short after it was counted is damage: the head file counts
     * rows the chain no longer holds, and that is what is reported, so nothing is cut then.
     *
     * @return whether the tail was cut
     */
    private static boolean cutUnreadableTail(Path p, int kind) throws IOException
    {
        final long end;
        long rows = 0;
        try (FileChannel c = reading(p)) {
            final Walk walk = new Walk(c);
            for (Entry e = walk.next(); e != null; e = walk.next()) {
                if (e.kind() == kind) {
                    rows++;
                }
            }
            if (walk.broken == null) {
                return false;
            }
            if (rows < recordedRows(kind & 0xffffffffL)) {
                // The head file counts rows the chain does not hold: that is damage, not a torn tail.
                return false;
            }
            end = walk.next;
        }
        try (FileChannel c = writing(p)) {
            c.truncate(end);
        }
        return true;
    }

    private static String walkChain(Walk walk, int kind) throws IOException
    {
        final byte[] key = key();
        byte[] expected = new byte[HASH];
        long rows = 0;
        long record = 0;
        long failure = 0;
        String reason = null;
        for (Entry e = walk.next(); e != null; e = walk.next()) {
            record++;
            if (e.kind() != kind) {
                continue;
            }
            rows++;
            final byte[] blob = walk.bytes(e);
            if (key != null && !e.hasMac()) {
                reason = "row has no MAC but a ledger key is configured";
            } else if (key != null && !MessageDigest.isEqual(hmac(key, blob), e.mac())) {
                reason = "HMAC mismatch";
            } else if (!Arrays.equals(e.hasMac() ? sha256(e.previous(), blob, e.mac()) : sha256(e.previous(), blob),
                    e.hash())) {
                reason = "entry_hash mismatch (structural tamper)";
            } else if (!Arrays.equals(e.previous(), expected)) {
                reason = "chain-link break (prev_hash does not match predecessor -- row rewritten, reordered, "
                        + "or deleted)";
            }
            if (reason != null) {
                failure = record;
                break;
            }
            expected = e.hash();
        }
        if (reason == null && walk.broken != null) {
            reason = walk.broken;
            // A record that cannot be read at all is the one after the last complete one.
            failure = record + 1;
        }
        final long recorded = recordedRows(kind & 0xffffffffL);
        final String head = checkHead(kind);
        if (reason == null && head != null) {
            reason = head;
            failure = 0;
        } else if (reason == null && rows < recorded) {
            // The head counts every row the chain ever held.
            reason = "chain holds fewer rows than were recorded (rows removed, or the ledger was replaced)";
            failure = rows + 1;
        }
        return reason != null ? report(failure, reason) : verified(rows);
    }
}
