/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.CoreException;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Runs one request: the control opcodes and the function calls. */
final class Dispatcher {

    static final String VERSION = "2.1.2";

    private final HandleTable handles = new HandleTable();
    private final IdempotencyCache cache = new IdempotencyCache();
    private final Functions functions = Functions.all();
    private final AtomicReference<DaemonConfig> config;
    private final Path configPath;

    Dispatcher(AtomicReference<DaemonConfig> config, Path configPath)
    {
        this.config = config;
        this.configPath = configPath;
    }

    /** The reply to a request: a status, the adapter's return code, a body. */
    private static IdempotencyCache.Reply text(int status, String text)
    {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        if (b.length >= Protocol.MSG_MAX) {
            b = java.util.Arrays.copyOf(b, Protocol.MSG_MAX - 1);
        }
        return new IdempotencyCache.Reply(status, 0, b);
    }

    private static final byte[] NONE = new byte[0];

    /** A request's payload, which is let go as soon as it has been taken apart. */
    static final class Inbound {
        byte[] payload;

        Inbound(byte[] payload)
        {
            this.payload = payload;
        }
    }

    /**
     * Runs one request.
     *
     * @param conn the connection it arrived on
     * @param user the user id of that connection's peer
     */
    IdempotencyCache.Reply dispatch(long conn, int user, Protocol.Header h, Inbound in)
    {
        final byte[] payload = in.payload;
        switch (h.opcode()) {
            case Protocol.OP_PING: {
                final byte[] v = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
                        .putShort((short) Protocol.VERSION).array();
                return new IdempotencyCache.Reply(Protocol.OK, 0, v);
            }
            case Protocol.OP_VERSION:
                return text(Protocol.OK, "fractalsqld " + VERSION + " protocol " + Protocol.VERSION);
            case Protocol.OP_UDF_INIT:
                return init(conn, in);
            case Protocol.OP_UDF_CALL:
                return call(conn, user, h.context(), in);
            case Protocol.OP_UDF_DEINIT:
                return deinit(conn, payload);
            case Protocol.OP_CANCEL:
                return cancel(payload);
            case Protocol.OP_RELOAD:
                if (payload.length != 0) {
                    return text(Protocol.ERR_ARGS, "RELOAD takes no payload");
                }
                return reload();
            default:
                return text(Protocol.ERR_NOTSUP, "");
        }
    }

    /** One argument off the wire. */
    private record Arg(int type, boolean isNull, byte[] bytes) {}

    private static Arg[] parseArgs(byte[] p, int off, int nargs)
    {
        final Arg[] out = new Arg[nargs];
        for (int i = 0; i < nargs; i++) {
            if (p.length - off < 6) {
                return null;
            }
            final int type = p[off] & 0xff;
            final boolean isNull = p[off + 1] != 0;
            final long len = Protocol.u32(p, off + 2);
            off += 6;
            if (p.length - off < len) {
                return null;
            }
            out[i] = new Arg(type, isNull, java.util.Arrays.copyOfRange(p, off, off + (int) len));
            off += (int) len;
        }
        return off == p.length ? out : null;
    }

    private static int wireToKind(int t)
    {
        switch (t) {
            case Protocol.T_INT: return Udf.INT;
            case Protocol.T_REAL: return Udf.REAL;
            case Protocol.T_DECIMAL: return Udf.DECIMAL;
            default: return Udf.STRING;
        }
    }

    private static int kindToWire(int t)
    {
        switch (t) {
            case Udf.INT: return Protocol.T_INT;
            case Udf.REAL: return Protocol.T_REAL;
            case Udf.DECIMAL: return Protocol.T_DECIMAL;
            default: return Protocol.T_STRING;
        }
    }

    private static boolean numeric(int kind)
    {
        return kind == Udf.INT || kind == Udf.REAL;
    }

    private IdempotencyCache.Reply init(long conn, Inbound request)
    {
        final byte[] p = request.payload;
        final IdempotencyCache.Reply bad = text(Protocol.ERR_ARGS, "malformed init request");
        if (p.length < 1) {
            return bad;
        }
        final int namelen = p[0] & 0xff;
        if (p.length < 1 + namelen + 4) {
            return bad;
        }
        final String name = new String(p, 1, namelen, StandardCharsets.UTF_8);
        final long n = Protocol.u32(p, 1 + namelen);
        if (n > Protocol.MAX_ARGS) {
            return bad;
        }
        final int nargs = (int) n;
        final Arg[] in = parseArgs(p, 1 + namelen + 4, nargs);
        if (in == null) {
            return bad;
        }
        // The arguments have their own copies now.
        request.payload = null;
        final Functions.Entry function = functions.get(name);
        if (function == null) {
            return text(Protocol.ERR_NOTSUP, "unknown function");
        }
        final int[] types = new int[nargs];
        final byte[][] consts = new byte[nargs][];
        for (int i = 0; i < nargs; i++) {
            types[i] = wireToKind(in[i].type());
            if (in[i].isNull()) {
                continue;
            }
            if (numeric(types[i]) && in[i].bytes().length != 8) {
                return bad;
            }
            consts[i] = in[i].bytes();
        }
        final Udf.Statement st = new Udf.Statement(types, consts);
        final Udf.Body statement;
        try {
            statement = function.opener().open(st);
        } catch (Udf.Refused e) {
            return text(Protocol.ERR_ARGS, e.getMessage());
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.error(name + ": " + e);
            return text(Protocol.ERR_ARGS, "initialization failed");
        }
        final long id = handles.allocateId();
        final ByteBuffer body = ByteBuffer.allocate(17 + nargs).order(ByteOrder.LITTLE_ENDIAN);
        body.putLong(id);
        body.putInt((int) st.maxLength);
        body.put((byte) (st.maybeNull ? 1 : 0));
        body.putInt(nargs);
        for (int i = 0; i < nargs; i++) {
            body.put((byte) kindToWire(st.types[i]));
        }
        handles.add(new HandleTable.Handle(id, name, function.kind(), statement, st.types, st.maxLength, conn));
        return new IdempotencyCache.Reply(Protocol.OK, 0, body.array());
    }

    private static IdempotencyCache.Reply tlv(int type, boolean isNull, byte[] bytes)
    {
        final ByteBuffer b = ByteBuffer.allocate(6 + bytes.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) type);
        b.put((byte) (isNull ? 1 : 0));
        b.putInt(bytes.length);
        b.put(bytes);
        return new IdempotencyCache.Reply(Protocol.OK, 0, b.array());
    }

    private IdempotencyCache.Reply call(long conn, int user, long token, Inbound request)
    {
        final byte[] p = request.payload;
        final IdempotencyCache.Reply bad = text(Protocol.ERR_ARGS, "");
        if (p.length < 1) {
            return bad;
        }
        final int namelen = p[0] & 0xff;
        if (p.length < 1 + namelen + 12) {
            return bad;
        }
        final String name = new String(p, 1, namelen, StandardCharsets.UTF_8);
        final long id = Protocol.u64(p, 1 + namelen);
        final long n = Protocol.u32(p, 1 + namelen + 8);
        if (n > Protocol.MAX_ARGS) {
            return bad;
        }
        final Arg[] in = parseArgs(p, 1 + namelen + 12, (int) n);
        if (in == null) {
            return bad;
        }

        // A resend is answered before the handle is looked up: it arrives on a
        // new connection, and the handle died with the old one.
        if (token != 0) {
            final IdempotencyCache.Reply cached = cache.replay(token, user, name);
            if (cached != null) {
                Log.info("UDF_CALL replayed from the idempotency cache (token "
                        + Long.toUnsignedString(token) + ", " + cached.body().length + " bytes)");
                return cached;
            }
        }

        final HandleTable.Handle h = handles.find(id, conn);
        if (h == null || !h.name.equals(name) || h.types.length != in.length) {
            return bad;
        }
        // A cancel that arrived between calls stops the next one.
        if (h.cancelled.getAndSet(false)) {
            return text(Protocol.ERR_BUSY, "cancelled");
        }
        final byte[][] vals = new byte[in.length][];
        for (int i = 0; i < in.length; i++) {
            if (in[i].isNull()) {
                continue;
            }
            if (numeric(h.types[i]) && in[i].bytes().length != 8) {
                return bad;
            }
            vals[i] = in[i].bytes();
        }
        // Only the row refers to the values from here, so a function that has read one can let it go.
        request.payload = null;
        java.util.Arrays.fill(in, null);

        final Udf.Value result = run(h, new Udf.Row(h.types, vals));
        if (result == null) {
            // A cancel that arrived while the call ran is what stopped it.
            if (h.cancelled.getAndSet(false)) {
                Log.info(h.name + ": cancelled mid-call");
                return text(Protocol.ERR_BUSY, "cancelled");
            }
            Log.warn(h.name + ": the function reported an error for this call");
            final IdempotencyCache.Reply failed = text(Protocol.ERR_CORE, "");
            if (token != 0) {
                cache.put(token, user, h.name, failed);
            }
            return failed;
        }

        final IdempotencyCache.Reply out;
        if (h.kind == Udf.Kind.STR) {
            if (result.isNull) {
                out = tlv(Protocol.T_STRING, true, NONE);
            } else if (result.string.length > h.maxLength) {
                return text(Protocol.ERR_LIMIT, "");
            } else {
                out = tlv(Protocol.T_STRING, false, result.string);
            }
        } else {
            final byte[] number = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(result.bits).array();
            out = tlv(h.kind == Udf.Kind.INT ? Protocol.T_INT : Protocol.T_REAL, result.isNull, number);
        }
        if (token != 0) {
            cache.put(token, user, h.name, out);
        }
        return out;
    }

    /** Runs one call on this thread; null when it failed. */
    private static Udf.Value run(HandleTable.Handle h, Udf.Row row)
    {
        Cancel.enter(h.cancelled);
        try {
            return h.body.call(row);
        } catch (Udf.Failed e) {
            if (e.getMessage() != null) {
                Log.warn(e.getMessage());
            }
        } catch (CoreException e) {
            Log.warn(h.name + ": " + e.getMessage());
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
            Log.error(h.name + ": " + e);
        } finally {
            Cancel.leave();
        }
        return null;
    }

    private IdempotencyCache.Reply deinit(long conn, byte[] p)
    {
        if (p.length < 8) {
            return text(Protocol.ERR_ARGS, "");
        }
        final HandleTable.Handle h = handles.remove(Protocol.u64(p, 0), conn);
        if (h != null) {
            h.body.close();
        }
        return text(Protocol.OK, "");
    }

    private IdempotencyCache.Reply cancel(byte[] p)
    {
        if (p.length < 8) {
            return text(Protocol.ERR_ARGS, "");
        }
        return handles.cancel(Protocol.u64(p, 0))
                ? text(Protocol.OK, "") : text(Protocol.ERR_ARGS, "unknown handle");
    }

    /** Frees every handle a connection still holds, as its deinit would. */
    void releaseOwner(long conn)
    {
        final List<HandleTable.Handle> list = handles.removeOwner(conn);
        for (HandleTable.Handle h : list) {
            h.body.close();
        }
        if (!list.isEmpty()) {
            Log.info("released " + list.size() + " statement handle(s) from connection " + conn);
        }
    }

    /** Re-reads the config file and swaps it in, all or nothing. */
    private IdempotencyCache.Reply reload()
    {
        final DaemonConfig cur = config.get();
        final DaemonConfig next;
        try {
            next = DaemonConfig.load(configPath);
        } catch (DaemonConfig.ConfigException e) {
            Log.warn("reload: re-reading " + configPath + " failed; keeping the running configuration");
            return text(Protocol.ERR_ARGS, "reload failed: config file unreadable");
        }
        if (!next.socketPath.equals(cur.socketPath) || !next.keyPath.equals(cur.keyPath)) {
            Log.warn("reload: socket_path/hmac_key_file changed in " + configPath + "; that requires a restart");
            return text(Protocol.ERR_ARGS, "socket_path and hmac_key_file changes require a restart");
        }
        if (!next.validatePlatform(configPath)) {
            Log.warn("reload: the new configuration would be refused at startup; keeping the running configuration");
            return text(Protocol.ERR_ARGS, "reload failed: key/config file permissions rejected");
        }
        if (!next.checkProvider()) {
            Log.warn("reload: provider settings rejected; keeping the running configuration");
            return text(Protocol.ERR_ARGS, "reload failed: provider settings rejected (see the daemon log)");
        }
        if (!next.applyProvider()) {
            Log.warn("reload: applying provider settings failed; keeping the running configuration");
            return text(Protocol.ERR_ARGS, "reload failed: applying provider settings (see the daemon log)");
        }
        config.set(next);
        WorkLimits.apply(Settings.current());
        Log.info("reload: configuration reloaded (max_connections=" + next.maxConnections
                + ", idle_timeout_secs=" + next.idleTimeoutSecs + ", allowed=" + next.allowedUids.size() + ")");
        return text(Protocol.OK, "reloaded");
    }
}
