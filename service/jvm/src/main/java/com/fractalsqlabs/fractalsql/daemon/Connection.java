/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.io.IOException;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.UserPrincipal;
import java.util.Set;

import javax.crypto.Mac;

/** One client connection: vetting, then a request loop until it ends. */
final class Connection implements Runnable {

    private final SocketChannel channel;
    private final long id;
    private final DaemonConfig cfg;
    private final Dispatcher dispatcher;
    private final Set<Connection> registry;
    private final Runnable onClosed;
    private volatile long lastActive = System.nanoTime();
    private volatile boolean busy;
    /* When this connection began receiving a payload it holds memory for; 0 when it is not. */
    private volatile long receivingSince;
    private final Memory memory;
    /* How the peer is named in the log. */
    private String peerName;

    Connection(SocketChannel channel, long id, DaemonConfig cfg, Dispatcher dispatcher, Memory memory,
               Set<Connection> registry, Runnable onClosed)
    {
        this.memory = memory;
        this.channel = channel;
        this.id = id;
        this.cfg = cfg;
        this.dispatcher = dispatcher;
        this.registry = registry;
        this.onClosed = onClosed;
    }

    long id()
    {
        return id;
    }

    boolean busy()
    {
        return busy;
    }

    long lastActive()
    {
        return lastActive;
    }

    long receivingSince()
    {
        return receivingSince;
    }

    long idleNanos()
    {
        return cfg.idleTimeoutSecs * 1_000_000_000L;
    }

    int idleSecs()
    {
        return cfg.idleTimeoutSecs;
    }

    void close()
    {
        Server.closeQuietly(channel);
    }

    /** Whether the caller is on the allow-list, and a log-safe description of it. */
    private UserPrincipal peer()
    {
        try {
            return channel.getOption(jdk.net.ExtendedSocketOptions.SO_PEERCRED).user();
        } catch (IOException | UnsupportedOperationException e) {
            return null;
        }
    }

    private boolean allowed(UserPrincipal user)
    {
        if (user == null) {
            return false;
        }
        return cfg.allowedUids.contains(Platform.userId(user));
    }

    @Override
    public void run()
    {
        try {
            try {
                serve();
            } finally {
                release();
            }
        } catch (OutOfMemoryError e) {
            // Without memory even to report it: the connection is dropped, which tells the client.
        }
    }

    /** Gives back the connection's slot and handles; the slot is given back whatever else fails. */
    private void release()
    {
        try {
            close();
            registry.remove(this);
            dispatcher.releaseOwner(id);
        } finally {
            onClosed.run();
        }
    }

    private void serve()
    {
        final UserPrincipal user = peer();
        if (!allowed(user)) {
            Log.warn("connection from " + (user == null ? "unknown peer" : "user " + user.getName())
                    + " refused: not in the allow-list");
            return;
        }
        peerName = "user " + user.getName();
        final int uid = Platform.userId(user);
        // Bytes still arriving, or still being taken, are not idleness.
        final Runnable progress = () -> lastActive = System.nanoTime();
        final byte[] hdr = new byte[Protocol.HEADER_LEN];
        final byte[] tag = new byte[Protocol.TAG_LEN];
        try {
            for (;;) {
                if (!Server.readFully(channel, hdr, 0, hdr.length, progress)) {
                    return;
                }
                final Protocol.Header h = Protocol.decode(hdr);
                if (h == null) {
                    Log.warn("connection " + id + " from " + peerName + " sent a malformed header");
                    return;
                }
                if (h.version() != Protocol.VERSION || h.authLen() != Protocol.TAG_LEN) {
                    Log.warn("connection " + id + " from " + peerName + " sent protocol version " + h.version());
                    return;
                }
                if (h.payloadLen() > Protocol.MAX_PAYLOAD) {
                    Log.warn("connection " + id + " from " + peerName + " sent a " + h.payloadLen()
                            + "-byte payload over the limit");
                    return;
                }
                if ((h.flags() & Protocol.FLAG_RESPONSE) != 0) {
                    return;
                }
                if (!Server.readFully(channel, tag, 0, tag.length, progress)) {
                    return;
                }
                final long length = h.payloadLen();
                final IdempotencyCache.Reply rep;
                if (memory.fits(length)) {
                    rep = perform(uid, h, hdr, tag, progress);
                } else {
                    rep = refuse(h, hdr, tag, progress);
                }
                if (rep == null) {
                    return;
                }
                if (rep.status() != Protocol.OK) {
                    final String body = new String(rep.body(), 0, Math.min(rep.body().length, 200),
                            StandardCharsets.UTF_8);
                    Log.warn("opcode 0x" + String.format("%04x", h.opcode()) + " failed: status " + rep.status()
                            + ", core rc " + rep.coreRc() + ", " + body);
                }
                try {
                    send(h, rep);
                } catch (IOException e) {
                    Log.warn("connection " + id + ": could not send reply, closing");
                    return;
                }
            }
        } catch (IOException e) {
            // The peer went away or the connection was closed under us.
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.error("connection " + id + ": " + e);
        }
    }

    /** Receives a request's payload and runs it; null when the connection has to end. */
    private IdempotencyCache.Reply perform(int uid, Protocol.Header h, byte[] hdr, byte[] tag, Runnable progress)
            throws IOException
    {
        final int share = memory.share(h.payloadLen());
        if (share > 0 && !take(share)) {
            return null;
        }
        try {
            receivingSince = share > 0 ? System.nanoTime() : 0;
            final byte[] payload = Server.readPayload(channel, (int) h.payloadLen(), progress);
            receivingSince = 0;
            if (payload == null) {
                return null;
            }
            if (!Protocol.tagsEqual(tag, Protocol.tag(cfg.key, hdr, payload))) {
                failedAuthentication(h);
                return null;
            }
            busy = true;
            try {
                return dispatcher.dispatch(id, uid, h, new Dispatcher.Inbound(payload));
            } catch (OutOfMemoryError e) {
                Log.error("connection " + id + ": " + e);
                return new IdempotencyCache.Reply(Protocol.ERR_INTERNAL, 0,
                        "out of memory".getBytes(StandardCharsets.US_ASCII));
            } finally {
                busy = false;
                lastActive = System.nanoTime();
            }
        } finally {
            receivingSince = 0;
            if (share > 0) {
                memory.giveBack(share);
            }
        }
    }

    /** Waits for memory. The wait is not idleness: the request is here to be served. */
    private boolean take(int share)
    {
        busy = true;
        try {
            memory.take(share);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            busy = false;
            lastActive = System.nanoTime();
        }
    }

    /**
     * Reads past a payload too large to serve, keeping none of it, and says why. The
     * peer is authenticated first, as for any other request.
     */
    private IdempotencyCache.Reply refuse(Protocol.Header h, byte[] hdr, byte[] tag, Runnable progress)
            throws IOException
    {
        final Mac mac = Protocol.mac(cfg.key);
        mac.update(hdr);
        final byte[] piece = new byte[Server.IO_CHUNK];
        for (long left = h.payloadLen(); left > 0;) {
            final int n = (int) Math.min(left, piece.length);
            if (!Server.readFully(channel, piece, 0, n, progress)) {
                return null;
            }
            mac.update(piece, 0, n);
            left -= n;
        }
        if (!Protocol.tagsEqual(tag, mac.doFinal())) {
            failedAuthentication(h);
            return null;
        }
        return new IdempotencyCache.Reply(Protocol.ERR_LIMIT, 0,
                memory.refusal(h.payloadLen()).getBytes(StandardCharsets.US_ASCII));
    }

    private void failedAuthentication(Protocol.Header h)
    {
        Log.warn("connection " + id + " from " + peerName + " failed authentication (opcode 0x"
                + String.format("%04x", h.opcode()) + ", request " + (h.requestId() & 0xffffffffL) + ")");
    }

    private void send(Protocol.Header req, IdempotencyCache.Reply rep) throws IOException
    {
        final byte[] payload = new byte[8 + rep.body().length];
        java.nio.ByteBuffer.wrap(payload).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(rep.status()).putInt(rep.coreRc()).put(rep.body());
        final int flags = Protocol.FLAG_RESPONSE | (rep.status() != Protocol.OK ? Protocol.FLAG_ERROR : 0);
        final byte[] hdr = Protocol.encode(req.opcode(), flags, req.requestId(), req.context(), payload.length);
        final byte[] tag = Protocol.tag(cfg.key, hdr, payload);
        final byte[] frame = new byte[hdr.length + tag.length + payload.length];
        System.arraycopy(hdr, 0, frame, 0, hdr.length);
        System.arraycopy(tag, 0, frame, hdr.length, tag.length);
        System.arraycopy(payload, 0, frame, hdr.length + tag.length, payload.length);
        Server.writeFully(channel, frame, () -> lastActive = System.nanoTime());
    }
}
