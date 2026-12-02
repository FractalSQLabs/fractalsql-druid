/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.ctl;

import com.fractalsqlabs.fractalsql.daemon.CFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * fsqlctl: control-plane command line and conformance client for fractalsqld.
 *
 * <p>It speaks FSQ protocol v2 as written in {@code protocol/SPEC.md} and shares no protocol code with the daemon, so
 * the two check each other. Only the C-style number formatting is common to both.
 *
 * <p>Usage: {@code fsqlctl [-s socket] [-k keyfile] COMMAND [ARGS...]}. Call arguments are {@code s:TEXT} (string),
 * {@code i:N} (integer), {@code r:X} (real) or {@code NULL}; a plain word is a string. Exit status: 0 success,
 * 1 failure reported by the daemon or the transport, 2 usage, 3 authentication or a closed connection, 4 unknown
 * function.
 */
public final class Fsqlctl {

    private static final int HDR = 32;
    private static final int TAG = 32;
    private static final int MAX_PAYLOAD = 80 * 1024 * 1024;
    private static final int MAX_ARGS = 64;
    private static final int MAX_FN_NAME = 63;
    private static final short VERSION = 2;
    private static final int MAX_KEY = 64;
    private static final int KEY_TEXT = 1024;
    private static final int SOCKET_PATH_LIMIT =
            System.getProperty("os.name", "").startsWith("Mac") ? 104 : 108;

    private static final short OP_PING = 0x0001;
    private static final short OP_VERSION = 0x0002;
    private static final short OP_INIT = 0x0010;
    private static final short OP_CALL = 0x0011;
    private static final short OP_DEINIT = 0x0012;
    private static final short OP_CANCEL = 0x0013;
    private static final short OP_RELOAD = 0x0014;

    private static final byte T_STRING = 1;
    private static final byte T_INT = 2;
    private static final byte T_REAL = 3;

    private static final int EXIT_OK = 0;
    private static final int EXIT_FAIL = 1;
    private static final int EXIT_USAGE = 2;
    private static final int EXIT_AUTH = 3;
    private static final int EXIT_NOFN = 4;

    private static final String DEFAULT_SOCKET = "/run/fractalsql/fractalsqld.sock";
    private static final String DEFAULT_KEY = "/etc/fractalsql/hmac.key";

    private static final Pattern DECIMAL = Pattern.compile("(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?");
    private static final Pattern HEX = Pattern.compile("0[xX]([0-9a-fA-F]+(\\.[0-9a-fA-F]*)?|\\.[0-9a-fA-F]+)([pP][+-]?\\d+)?");

    private final FileOutputStream out = new FileOutputStream(FileDescriptor.out);
    private final FileOutputStream err = new FileOutputStream(FileDescriptor.err);
    private String socket;
    private String keyFile;
    private byte[] key;
    private int nextId = 1;

    private Fsqlctl() {}

    /** A transport failure, already described by its exit status and message. */
    private static final class Failed extends Exception {
        private static final long serialVersionUID = 1L;
        final int exit;

        Failed(int exit, String message)
        {
            super(message, null, false, false);
            this.exit = exit;
        }
    }

    private static final class Reply {
        final long status;
        final byte[] body;

        Reply(long status, byte[] body)
        {
            this.status = status;
            this.body = body;
        }
    }

    public static void main(String[] args)
    {
        final Fsqlctl ctl = new Fsqlctl();
        int code;
        try {
            code = ctl.run(rawArguments(args));
        } catch (IOException e) {
            code = EXIT_FAIL;   // standard output or error is gone, so there is nothing to say it on
        }
        System.exit(code);
    }

    /*
     * The arguments as bytes. Java decodes them with the locale's character set, which loses bytes in a plain C locale,
     * so where the system shows a process its own command line they are read from there.
     */
    private static List<byte[]> rawArguments(String[] args)
    {
        try {
            final byte[] line = Files.readAllBytes(Path.of("/proc/self/cmdline"));
            final List<byte[]> all = new ArrayList<>();
            for (int i = 0, from = 0; i < line.length; i++) {
                if (line[i] == 0) {
                    all.add(Arrays.copyOfRange(line, from, i));
                    from = i + 1;
                }
            }
            if (all.size() >= args.length) {
                return new ArrayList<>(all.subList(all.size() - args.length, all.size()));
            }
        } catch (IOException e) {
            // no such view on this system
        }
        final List<byte[]> decoded = new ArrayList<>();
        for (String a : args) {
            decoded.add(a.getBytes(StandardCharsets.UTF_8));
        }
        return decoded;
    }

    private static String text(byte[] b)
    {
        return new String(b, StandardCharsets.UTF_8);
    }

    private void print(String line) throws IOException
    {
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private void complain(String line) throws IOException
    {
        err.write((line + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private void usage(FileOutputStream to) throws IOException
    {
        to.write(("usage: fsqlctl [-s socket] [-k keyfile] COMMAND [ARGS...]\n"
                + "  ping                      check that the daemon answers\n"
                + "  version                   print the daemon version\n"
                + "  check                     check the key file and the socket, then ping\n"
                + "  call FUNCTION [ARG...]    run a function; args are s:TEXT, i:N, r:X, NULL\n"
                + "  cancel HANDLE_ID          mark a handle: its running in-repo work stops, its next call fails with BUSY (one-shot)\n"
                + "  reload                    re-read the daemon's config file (socket_path/hmac_key_file changes refused)\n"
                + "defaults: socket " + DEFAULT_SOCKET + " (env FSQLCTL_SOCKET), key " + DEFAULT_KEY + " (env FSQLCTL_KEY)\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    private int run(List<byte[]> args) throws IOException
    {
        socket = System.getenv().getOrDefault("FSQLCTL_SOCKET", DEFAULT_SOCKET);
        keyFile = System.getenv().getOrDefault("FSQLCTL_KEY", DEFAULT_KEY);

        // Options may stand anywhere before "--", as with the usual system option parser.
        final List<byte[]> words = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            final String a = text(args.get(i));
            if (a.equals("--")) {
                words.addAll(args.subList(i + 1, args.size()));
                break;
            }
            if (a.length() < 2 || a.charAt(0) != '-') {
                words.add(args.get(i));
                continue;
            }
            for (int j = 1; j < a.length(); j++) {
                final char option = a.charAt(j);
                if (option == 'h') {
                    usage(out);
                    return EXIT_OK;
                }
                if (option != 's' && option != 'k') {
                    complain("fsqlctl: invalid option -- '" + option + "'");
                    usage(err);
                    return EXIT_USAGE;
                }
                final String value;
                if (j + 1 < a.length()) {
                    value = a.substring(j + 1);
                } else if (i + 1 < args.size()) {
                    value = text(args.get(++i));
                } else {
                    complain("fsqlctl: option requires an argument -- '" + option + "'");
                    usage(err);
                    return EXIT_USAGE;
                }
                if (option == 's') {
                    socket = value;
                } else {
                    keyFile = value;
                }
                break;
            }
        }
        if (words.isEmpty()) {
            usage(err);
            return EXIT_USAGE;
        }
        final String command = text(words.get(0));
        if (command.equals("check")) {
            return check();
        }
        key = loadKey(keyFile);
        if (key == null) {
            complain("fsqlctl: cannot read a hex key from " + keyFile);
            return EXIT_FAIL;
        }
        try (SocketChannel channel = connect()) {
            if (channel == null) {
                return EXIT_FAIL;
            }
            switch (command) {
                case "ping":
                    return ping(channel);
                case "version":
                    return version(channel);
                case "call":
                    if (words.size() < 2) {
                        complain("fsqlctl: call needs a function name");
                        return EXIT_USAGE;
                    }
                    return call(channel, text(words.get(1)), words.subList(2, words.size()));
                case "cancel":
                    if (words.size() < 2) {
                        complain("fsqlctl: cancel needs a handle id");
                        return EXIT_USAGE;
                    }
                    return cancel(channel, text(words.get(1)));
                case "reload":
                    return reload(channel);
                default:
                    complain("fsqlctl: unknown command " + command);
                    usage(err);
                    return EXIT_USAGE;
            }
        }
    }

    // -- key file and socket -------------------------------------------

    /** The key in a hex file, whitespace ignored; null when the file does not hold one. */
    private static byte[] loadKey(String path)
    {
        final StringBuilder hex = new StringBuilder();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            for (int c = in.read(); c >= 0; c = in.read()) {
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    continue;
                }
                if (hex.length() == KEY_TEXT) {
                    return null;
                }
                hex.append((char) c);
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        final int n = hex.length();
        if (n == 0 || n % 2 != 0 || n / 2 > MAX_KEY) {
            return null;
        }
        final byte[] bytes = new byte[n / 2];
        for (int i = 0; i < n; i++) {
            final char c = hex.charAt(i);
            final int v = c < 128 ? Character.digit(c, 16) : -1;
            if (v < 0) {
                return null;
            }
            bytes[i / 2] = (byte) ((bytes[i / 2] << 4) | v);
        }
        return bytes;
    }

    private static String reason(Exception e)
    {
        if (e instanceof NoSuchFileException) {
            return "No such file or directory";
        }
        if (e instanceof AccessDeniedException) {
            return "Permission denied";
        }
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private SocketChannel connect() throws IOException
    {
        if (socket.getBytes(StandardCharsets.UTF_8).length >= SOCKET_PATH_LIMIT) {
            complain("fsqlctl: socket path is too long: " + socket);
            return null;
        }
        SocketChannel channel = null;
        try {
            channel = SocketChannel.open(StandardProtocolFamily.UNIX);
            channel.connect(UnixDomainSocketAddress.of(socket));
            return channel;
        } catch (IOException | RuntimeException e) {
            if (channel != null) {
                channel.close();
            }
            complain("fsqlctl: cannot reach fractalsqld at " + socket + ": " + reason(e));
            return null;
        }
    }

    // -- frames ----------------------------------------------------------

    /** Tag = HMAC-SHA256(key, header || payload). */
    private byte[] tag(byte[] header, byte[] payload) throws Failed
    {
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(header);
            mac.update(payload);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new Failed(EXIT_FAIL, "cannot compute a frame tag: " + e.getMessage());
        }
    }

    private static ByteBuffer little(int size)
    {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static byte[] read(SocketChannel channel, int n) throws Failed
    {
        final ByteBuffer buffer = ByteBuffer.allocate(n);
        try {
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw closed();
                }
            }
        } catch (IOException e) {
            throw closed();
        }
        return buffer.array();
    }

    private static Failed closed()
    {
        return new Failed(EXIT_AUTH, "the daemon closed the connection (authentication failed or bad frame)");
    }

    private static Failed malformed()
    {
        return new Failed(EXIT_FAIL, "malformed response from fractalsqld");
    }

    /* One request and its response. The daemon closes the connection on a bad frame or a bad tag. */
    private Reply roundtrip(SocketChannel channel, short opcode, byte[] request) throws Failed
    {
        final int id = nextId++;
        final ByteBuffer header = little(HDR);
        header.put("FSQ1".getBytes(StandardCharsets.US_ASCII)).putShort(VERSION).putShort(opcode)
                .putInt(0).putInt(id).putLong(0).putInt(TAG).putInt(request.length);
        if (request.length > MAX_PAYLOAD) {
            throw new Failed(EXIT_FAIL, "I/O error: the request is too large");
        }
        final ByteBuffer[] frame = {
            ByteBuffer.wrap(header.array()), ByteBuffer.wrap(tag(header.array(), request)), ByteBuffer.wrap(request)};
        try {
            while (frame[0].hasRemaining() || frame[1].hasRemaining() || frame[2].hasRemaining()) {
                channel.write(frame);
            }
        } catch (IOException e) {
            throw new Failed(EXIT_FAIL, "I/O error: " + reason(e));
        }

        final byte[] head = read(channel, HDR);
        final ByteBuffer h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        final long length = Integer.toUnsignedLong(h.getInt(28));
        if (!new String(head, 0, 4, StandardCharsets.US_ASCII).equals("FSQ1") || h.getShort(4) != VERSION
                || h.getInt(24) != TAG || length > MAX_PAYLOAD || (h.getInt(8) & 1) == 0 || h.getInt(12) != id) {
            throw malformed();
        }
        final byte[] theirs = read(channel, TAG);
        final byte[] payload = read(channel, (int) length);
        if (!MessageDigest.isEqual(theirs, tag(head, payload))) {
            throw new Failed(EXIT_AUTH, "response authentication failed (check the key file)");
        }
        if (payload.length < 8) {
            throw malformed();
        }
        final long status = Integer.toUnsignedLong(
                ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).getInt(0));
        return new Reply(status, Arrays.copyOfRange(payload, 8, payload.length));
    }

    private int transportFail(Failed f, String what) throws IOException
    {
        complain("fsqlctl: " + what + ": " + f.getMessage());
        return f.exit;
    }

    private static String statusName(long status)
    {
        final String[] names = {"OK", "ARGS", "LIMIT", "CORE", "NOT_LICENSED", "AUTH", "INTERNAL", "NOTSUP", "BUSY"};
        return status < names.length ? names[(int) status] : "UNKNOWN";
    }

    /** The bytes up to the first NUL. */
    private static byte[] printable(byte[] b, int from, int to)
    {
        int end = from;
        while (end < to && b[end] != 0) {
            end++;
        }
        return Arrays.copyOfRange(b, from, end);
    }

    /** {@code EXIT_OK} for an OK response, otherwise an exit status after printing the daemon's message. */
    private int statusFail(Reply r, String what) throws IOException
    {
        if (r.status == 0) {
            return EXIT_OK;
        }
        final ByteArrayOutputStream line = new ByteArrayOutputStream();
        line.writeBytes(("fsqlctl: " + what + " failed: " + statusName(r.status)
                + (r.status == 7 ? " (unknown opcode or function)" : "")).getBytes(StandardCharsets.UTF_8));
        if (r.body.length > 0) {
            line.writeBytes(": ".getBytes(StandardCharsets.UTF_8));
            line.writeBytes(printable(r.body, 0, r.body.length));
        }
        line.write('\n');
        err.write(line.toByteArray());
        return EXIT_FAIL;
    }

    // -- commands --------------------------------------------------------

    private static int protocolOf(Reply r)
    {
        return (r.body[0] & 0xff) | (r.body[1] & 0xff) << 8;
    }

    private int ping(SocketChannel channel) throws IOException
    {
        try {
            final Reply r = roundtrip(channel, OP_PING, new byte[0]);
            if (r.status != 0 || r.body.length != 2) {
                final int code = statusFail(r, "ping");
                return code != EXIT_OK ? code : EXIT_FAIL;
            }
            print("pong: protocol " + protocolOf(r));
            return EXIT_OK;
        } catch (Failed f) {
            return transportFail(f, "ping");
        }
    }

    private int version(SocketChannel channel) throws IOException
    {
        try {
            final Reply r = roundtrip(channel, OP_VERSION, new byte[0]);
            if (r.status != 0) {
                return statusFail(r, "version");
            }
            out.write(printable(r.body, 0, r.body.length));
            out.write('\n');
            return EXIT_OK;
        } catch (Failed f) {
            return transportFail(f, "version");
        }
    }

    private int check() throws IOException
    {
        final int mode;
        try {
            mode = (Integer) Files.getAttribute(Path.of(keyFile), "unix:mode");
        } catch (IOException | RuntimeException e) {
            complain("fsqlctl: key file " + keyFile + ": " + reason(e));
            return EXIT_FAIL;
        }
        if ((mode & 077) != 0) {
            complain(String.format("fsqlctl: warning: key file %s is readable by group or others (mode %03o)",
                    keyFile, mode & 0777));
        }
        key = loadKey(keyFile);
        if (key == null) {
            complain("fsqlctl: key file " + keyFile + " is not a hex key of 2 to 128 digits");
            return EXIT_FAIL;
        }
        print("key file: ok (" + key.length + " bytes)");
        try (SocketChannel channel = connect()) {
            if (channel == null) {
                return EXIT_FAIL;
            }
            print("socket: ok (" + socket + ")");
            try {
                final Reply r = roundtrip(channel, OP_PING, new byte[0]);
                if (r.status != 0) {
                    return statusFail(r, "check");
                }
                if (r.body.length != 2) {
                    complain("fsqlctl: check: malformed ping reply");
                    return EXIT_FAIL;
                }
                print("ping: ok (protocol " + protocolOf(r) + ")");
                return EXIT_OK;
            } catch (Failed f) {
                return transportFail(f, "check");
            }
        }
    }

    /** One argument as it goes on the wire: type, null flag, length, bytes. */
    private static final class Argument {
        byte type = T_STRING;
        boolean isNull;
        byte[] value = new byte[0];
    }

    private static boolean space(char c)
    {
        return c == ' ' || (c >= '\t' && c <= '\r');
    }

    /** A signed 64-bit integer in base 10, or null. */
    private static Long integer(String s)
    {
        int i = 0;
        while (i < s.length() && space(s.charAt(i))) {
            i++;
        }
        final String rest = s.substring(i);
        if (!rest.matches("[+-]?[0-9]+")) {
            return null;
        }
        final BigInteger v = new BigInteger(rest);
        return v.bitLength() < 64 ? v.longValue() : null;
    }

    /** A real number as C reads one, or null when it is not a number or does not fit. */
    private static Double real(String s)
    {
        int i = 0;
        while (i < s.length() && space(s.charAt(i))) {
            i++;
        }
        boolean negative = false;
        if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
            negative = s.charAt(i++) == '-';
        }
        final String body = s.substring(i);
        final String word = body.toLowerCase(java.util.Locale.ROOT);
        double v;
        if (word.equals("inf") || word.equals("infinity")) {
            v = Double.POSITIVE_INFINITY;
        } else if (word.matches("nan(\\([a-z0-9_]*\\))?")) {
            v = Double.NaN;
        } else {
            final boolean hex = HEX.matcher(body).matches();
            if (!hex && !DECIMAL.matcher(body).matches()) {
                return null;
            }
            // Java requires the binary exponent that C leaves optional.
            v = Double.parseDouble(hex && body.indexOf('p') < 0 && body.indexOf('P') < 0 ? body + "p0" : body);
            final String mantissa = hex ? body.substring(2).split("[pP]")[0] : body.split("[eE]")[0];
            final boolean zero = mantissa.chars().allMatch(c -> c == '0' || c == '.');
            if (Double.isInfinite(v) || (!zero && v < Double.MIN_NORMAL)) {
                return null;
            }
        }
        return negative ? -v : v;
    }

    private int call(SocketChannel channel, String name, List<byte[]> words) throws IOException
    {
        if (!Arrays.asList(FunctionNames.NAMES).contains(name)) {
            complain("fsqlctl: unknown function " + name);
            return EXIT_NOFN;
        }
        final byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        if (nameBytes.length > MAX_FN_NAME) {
            complain("fsqlctl: function name is too long");
            return EXIT_USAGE;
        }
        if (words.size() > MAX_ARGS) {
            complain("fsqlctl: at most " + MAX_ARGS + " arguments");
            return EXIT_USAGE;
        }
        final ByteArrayOutputStream tlvs = new ByteArrayOutputStream();
        for (int i = 0; i < words.size(); i++) {
            final byte[] word = words.get(i);
            final Argument a = new Argument();
            if (Arrays.equals(word, "NULL".getBytes(StandardCharsets.US_ASCII))) {
                a.isNull = true;
            } else if (word.length >= 2 && word[1] == ':' && (word[0] == 's' || word[0] == 'i' || word[0] == 'r')) {
                final byte[] rest = Arrays.copyOfRange(word, 2, word.length);
                if (word[0] == 's') {
                    a.value = rest;
                } else if (word[0] == 'i') {
                    final Long v = integer(new String(rest, StandardCharsets.ISO_8859_1));
                    if (v == null) {
                        complain("fsqlctl: argument " + (i + 1) + ": integer argument is not a valid integer");
                        return EXIT_USAGE;
                    }
                    a.type = T_INT;
                    a.value = little(8).putLong(v).array();
                } else {
                    final Double v = real(new String(rest, StandardCharsets.ISO_8859_1));
                    if (v == null) {
                        complain("fsqlctl: argument " + (i + 1) + ": real argument is not a valid number");
                        return EXIT_USAGE;
                    }
                    a.type = T_REAL;
                    a.value = little(8).putLong(Double.doubleToRawLongBits(v)).array();
                }
            } else {
                a.value = word;
            }
            tlvs.writeBytes(little(6).put(a.type).put((byte) (a.isNull ? 1 : 0)).putInt(a.value.length).array());
            tlvs.writeBytes(a.value);
        }

        // UDF_INIT: name length, name, argument count, TLVs. The daemon takes the declared types from these TLVs.
        final byte[] arguments = tlvs.toByteArray();
        final Reply init;
        try {
            init = roundtrip(channel, OP_INIT, little(1 + nameBytes.length + 4 + arguments.length)
                    .put((byte) nameBytes.length).put(nameBytes).putInt(words.size()).put(arguments).array());
        } catch (Failed f) {
            return transportFail(f, "init");
        }
        if (init.status != 0) {
            return statusFail(init, "init");
        }
        if (init.body.length < 17) {
            complain("fsqlctl: malformed init reply");
            return EXIT_FAIL;
        }
        final ByteBuffer reply = ByteBuffer.wrap(init.body).order(ByteOrder.LITTLE_ENDIAN);
        final long handle = reply.getLong(0);
        final long results = Integer.toUnsignedLong(reply.getInt(13));
        if (results != words.size() || init.body.length != 17 + results) {
            complain("fsqlctl: init reply does not match the argument count");
            return EXIT_FAIL;
        }
        try {
            // UDF_CALL: name length, name, handle, count, TLVs.
            final Reply r = roundtrip(channel, OP_CALL, little(1 + nameBytes.length + 12 + arguments.length)
                    .put((byte) nameBytes.length).put(nameBytes).putLong(handle).putInt(words.size())
                    .put(arguments).array());
            return r.status != 0 ? statusFail(r, "call") : result(r.body);
        } catch (Failed f) {
            return transportFail(f, "call");
        } finally {
            try {
                roundtrip(channel, OP_DEINIT, little(8).putLong(handle).array());
            } catch (Failed ignored) {
                // the result has been reported; the daemon drops the handle with the connection
            }
        }
    }

    private int result(byte[] body) throws IOException
    {
        final ByteBuffer b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        if (body.length < 6 || body.length != 6 + Integer.toUnsignedLong(b.getInt(2))) {
            complain("fsqlctl: malformed call reply");
            return EXIT_FAIL;
        }
        final int length = body.length - 6;
        if (body[1] != 0) {
            print("NULL");
        } else if (body[0] == T_INT && length == 8) {
            print(Long.toString(b.getLong(6)));
        } else if (body[0] == T_REAL && length == 8) {
            print(CFormat.general(Double.longBitsToDouble(b.getLong(6)), 17));
        } else {
            out.write(printable(body, 6, body.length));
            out.write('\n');
        }
        return EXIT_OK;
    }

    private int cancel(SocketChannel channel, String idText) throws IOException
    {
        int i = 0;
        while (i < idText.length() && space(idText.charAt(i))) {
            i++;
        }
        final String rest = idText.substring(i);
        BigInteger magnitude = null;
        if (rest.matches("[+-]?[0-9]+")) {
            magnitude = new BigInteger(rest).abs();
        }
        if (magnitude == null || magnitude.bitLength() > 64) {
            complain("fsqlctl: cancel: '" + idText + "' is not a valid handle id");
            return EXIT_USAGE;
        }
        // A leading minus wraps around, as an unsigned conversion does.
        final long id = rest.startsWith("-") ? -magnitude.longValue() : magnitude.longValue();
        try {
            final Reply r = roundtrip(channel, OP_CANCEL, little(8).putLong(id).array());
            final int code = statusFail(r, "cancel");
            if (code == EXIT_OK) {
                print("cancelled: handle " + Long.toUnsignedString(id));
            }
            return code;
        } catch (Failed f) {
            return transportFail(f, "cancel");
        }
    }

    private int reload(SocketChannel channel) throws IOException
    {
        try {
            final int code = statusFail(roundtrip(channel, OP_RELOAD, new byte[0]), "reload");
            if (code == EXIT_OK) {
                print("reloaded: configuration swapped in");
            }
            return code;
        } catch (Failed f) {
            return transportFail(f, "reload");
        }
    }
}
