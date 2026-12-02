/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The FSQ listener: a Unix domain socket, one platform thread per connection.
 *
 * <p>A function call runs on its connection's own thread, which is where a
 * cancel of the call is looked for.
 */
final class Server {

    private final AtomicReference<DaemonConfig> config;
    private final Dispatcher dispatcher;
    private final AtomicLong nextConn = new AtomicLong(1);
    private final AtomicInteger active = new AtomicInteger();
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final Memory memory = new Memory(Runtime.getRuntime().maxMemory());
    private final CountDownLatch served = new CountDownLatch(1);
    private volatile boolean stopping;
    private ServerSocketChannel listener;

    Server(AtomicReference<DaemonConfig> config, Dispatcher dispatcher)
    {
        this.config = config;
        this.dispatcher = dispatcher;
    }

    /** Binds the socket. */
    void open() throws IOException
    {
        final DaemonConfig cfg = config.get();
        final Path sock = Path.of(cfg.socketPath);
        if (Files.exists(sock, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(sock, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(sock, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(sock);
        }
        listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        // Bound under a private (0700) directory next to the final path, narrowed, and only then renamed into place: the
        // socket is never reachable by another user while it still has its default mode. A path too
        // long for a second sun_path (108 bytes) falls back to binding in place.
        final Path parent = sock.toAbsolutePath().getParent();
        Path stage = null;
        if (parent != null && parent.toString().length() + 24 < 100) {
            try {
                stage = Files.createTempDirectory(parent, ".fsqld-",
                        java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
            } catch (IOException e) {
                stage = null;
            }
        }
        if (stage == null) {
            listener.bind(UnixDomainSocketAddress.of(sock), 64);
            Files.setPosixFilePermissions(sock, PosixFilePermissions.fromString("rw-rw----"));
            return;
        }
        final Path staged = stage.resolve("s");
        try {
            listener.bind(UnixDomainSocketAddress.of(staged), 64);
            Files.setPosixFilePermissions(staged, PosixFilePermissions.fromString("rw-rw----"));
            Files.move(staged, sock, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(staged);
            Files.deleteIfExists(stage);
        }
    }

    /** Accepts until stopped. */
    void serve()
    {
        final DaemonConfig first = config.get();
        Log.info("fractalsqld " + Dispatcher.VERSION + " listening on " + first.socketPath
                + " (max_connections=" + first.maxConnections + ", idle_timeout_secs="
                + first.idleTimeoutSecs + ", allowed_uids=" + first.allowedUids.size() + ")");
        Log.info(memory.describe());
        startWatchdog();
        while (!stopping) {
            try {
                acceptOne();
            } catch (ClosedChannelException e) {
                break;
            } catch (IOException e) {
                if (stopping || !backOff("accept: ", e)) {
                    break;
                }
            } catch (RuntimeException | OutOfMemoryError e) {
                // A server that stopped accepting would be of no use to anyone: wait, and go on.
                if (!backOff("cannot serve a connection: ", e)) {
                    break;
                }
            }
        }
        Log.info("shutting down: no longer accepting connections");
        try {
            Files.deleteIfExists(Path.of(config.get().socketPath));
        } catch (IOException e) {
            // best effort
        }
        served.countDown();
    }

    /** Stops accepting, and returns once the accept loop has finished. */
    void stopAndWait()
    {
        stop();
        try {
            served.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void acceptOne() throws IOException
    {
        final SocketChannel ch = listener.accept();
        Connection c = null;
        boolean counted = false;
        boolean started = false;
        try {
            // The limit is read per accept, so a reload applies to the next connection.
            final int max = config.get().maxConnections;
            counted = true;
            if (active.incrementAndGet() > max) {
                Log.warn("connection refused: max_connections reached");
                return;
            }
            c = new Connection(ch, nextConn.getAndIncrement(), config.get(), dispatcher, memory, connections,
                    active::decrementAndGet);
            connections.add(c);
            final Thread worker = new Thread(c, "fsq-conn-" + c.id());
            worker.setDaemon(true);
            worker.start();
            started = true;
        } finally {
            if (!started) {
                if (c != null) {
                    connections.remove(c);
                }
                if (counted) {
                    active.decrementAndGet();
                }
                closeQuietly(ch);
            }
        }
    }

    /** Logs a failure to accept and pauses; false when interrupted. */
    private static boolean backOff(String what, Throwable why)
    {
        try {
            Log.warn(what + why + ", backing off");
        } catch (OutOfMemoryError e) {
            // Nothing can be said without memory.
        }
        try {
            Thread.sleep(100);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    void stop()
    {
        stopping = true;
        try {
            if (listener != null) {
                listener.close();
            }
        } catch (IOException e) {
            // closing anyway
        }
    }

    /** Closes connections that have been idle past the limit and are not inside a call. */
    private void startWatchdog()
    {
        final Thread t = new Thread(() -> {
            while (!stopping) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
                try {
                    closeIdle();
                } catch (OutOfMemoryError e) {
                    // Looked at again in a second.
                }
            }
        }, "fsq-idle-watchdog");
        t.setDaemon(true);
        t.start();
    }

    private void closeIdle()
    {
        final long now = System.nanoTime();
        for (Connection c : connections) {
            final long since = c.receivingSince();
            if (!c.busy() && now - c.lastActive() > c.idleNanos()) {
                Log.info("connection " + c.id() + " idle for " + c.idleSecs() + " s, closing");
                c.close();
            } else if (since != 0 && now - since > RECEIVE_PATIENCE && memory.contended()) {
                // A large payload that trickles in may not keep others waiting for ever.
                Log.warn("connection " + c.id() + " is holding memory others wait for and has not sent its "
                        + "request, closing");
                c.close();
            }
        }
    }

    static void closeQuietly(SocketChannel ch)
    {
        try {
            ch.close();
        } catch (IOException e) {
            // already closed
        }
    }

    /**
     * The most bytes one read or write moves. The runtime keeps a native buffer per
     * thread as large as the largest transfer it has made, so large payloads go in
     * pieces.
     */
    static final int IO_CHUNK = 256 * 1024;

    /** How long a large payload may take to arrive while others wait for its memory. */
    private static final long RECEIVE_PATIENCE = 60L * 1_000_000_000L;

    /** Reads exactly n bytes, or returns false at end of stream. */
    static boolean readFully(SocketChannel ch, byte[] dst, int off, int n, Runnable progress) throws IOException
    {
        final int end = off + n;
        for (int at = off; at < end;) {
            final int got = ch.read(ByteBuffer.wrap(dst, at, Math.min(end - at, IO_CHUNK)));
            if (got < 0) {
                return false;
            }
            at += got;
            progress.run();
        }
        return true;
    }

    /**
     * Reads a payload of {@code n} bytes, or returns null at end of stream. The
     * buffer follows what arrives until a quarter is here, and only then takes the
     * declared size: a length that is only declared, by a peer not yet
     * authenticated, costs next to nothing.
     */
    static byte[] readPayload(SocketChannel ch, int n, Runnable progress) throws IOException
    {
        byte[] b = new byte[Math.min(n, IO_CHUNK)];
        int have = 0;
        while (have < n) {
            if (have == b.length) {
                b = Arrays.copyOf(b, b.length >= n / 4 ? n : (int) Math.min(n / 4, 2L * b.length));
            }
            final int got = ch.read(ByteBuffer.wrap(b, have, Math.min(b.length - have, IO_CHUNK)));
            if (got < 0) {
                return null;
            }
            have += got;
            progress.run();
        }
        return b;
    }

    static void writeFully(SocketChannel ch, byte[] src, Runnable progress) throws IOException
    {
        for (int at = 0; at < src.length;) {
            at += ch.write(ByteBuffer.wrap(src, at, Math.min(src.length - at, IO_CHUNK)));
            progress.run();
        }
    }
}
