/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The process's signals and the transport over standard input and output. */
final class Stdio {

    private Stdio() {}

    private static final int LINE_MAX = 8 * 1024 * 1024;

    /**
     * Runs the action when the process receives the signal. The only handle the platform offers is looked up at run
     * time; where it is missing the signal keeps its default effect.
     */
    static void onSignal(String name, Runnable action)
    {
        try {
            final Class<?> signal = Class.forName("sun.misc.Signal");
            final Class<?> handler = Class.forName("sun.misc.SignalHandler");
            final Object proxy = Proxy.newProxyInstance(handler.getClassLoader(), new Class<?>[] {handler},
                    (self, method, args) -> {
                        if (method.getName().equals("handle")) {
                            action.run();
                            return null;
                        }
                        if (method.getName().equals("equals")) {
                            return self == args[0];
                        }
                        return method.getName().equals("hashCode") ? System.identityHashCode(self) : "signal handler";
                    });
            final Method handle = signal.getMethod("handle", signal, handler);
            handle.invoke(null, signal.getConstructor(String.class).newInstance(name), proxy);
        } catch (ReflectiveOperationException | IllegalArgumentException e) {
            Support.event("signal_unavailable", Json.obj().with("signal", name));
        }
    }

    private static byte[] readLine(InputStream in) throws IOException
    {
        final ByteArrayOutputStream line = new ByteArrayOutputStream();
        int c = in.read();
        while (c >= 0 && c != '\n') {
            if (line.size() < LINE_MAX) {
                line.write(c);
            }
            c = in.read();
        }
        return c < 0 && line.size() == 0 ? null : line.toByteArray();
    }

    private static boolean blank(byte[] line)
    {
        for (byte b : line) {
            if (b != ' ' && (b < '\t' || b > '\r')) {
                return false;
            }
        }
        return true;
    }

    private static void drain(Server server, int millis)
    {
        final long deadline = System.nanoTime() + millis * 1_000_000L;
        while (server.activeRequests() > 0 && System.nanoTime() < deadline) {
            pause(20);
        }
    }

    static void pause(long millis)
    {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** One message per line in, one reply per line out, each message on a thread of its own. */
    static int stdio(Server server, int drainMillis)
    {
        final FileOutputStream out = new FileOutputStream(FileDescriptor.out);
        final Runnable stop = () -> {
            drain(server, drainMillis);
            server.beginShutdown();
            Support.event("shutdown_complete", Json.obj().with("transport", "stdio"));
            Runtime.getRuntime().halt(0);
        };
        onSignal("TERM", stop);
        onSignal("INT", stop);
        final List<Thread> workers = new ArrayList<>();
        try (InputStream in = new BufferedInputStream(new FileInputStream(FileDescriptor.in), 65536)) {
            for (byte[] line = readLine(in); line != null; line = readLine(in)) {
                if (blank(line) || server.shuttingDown()) {
                    continue;
                }
                final byte[] message = line;
                final Runnable answer = () -> {
                    final String reply = server.handle(message, "stdio", new Server.Options());
                    if (reply != null) {
                        final byte[] bytes = (reply + "\n").getBytes(StandardCharsets.UTF_8);
                        synchronized (out) {
                            try {
                                out.write(bytes);
                            } catch (IOException e) {
                                // the client has gone
                            }
                        }
                    }
                };
                workers.removeIf(t -> !t.isAlive());
                try {
                    final Thread worker = new Thread(answer, "request");
                    worker.start();
                    workers.add(worker);
                } catch (OutOfMemoryError e) {
                    Support.exceptionDetail("stdio_spawn", Support.sanitizeSecrets(String.valueOf(e.getMessage())));
                    answer.run();
                }
            }
        } catch (IOException e) {
            Support.exceptionDetail("stdio_read", Support.sanitizeSecrets(String.valueOf(e.getMessage())));
        }
        drain(server, drainMillis);
        for (Thread t : workers) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        server.beginShutdown();
        Support.event("shutdown_complete", Json.obj().with("transport", "stdio"));
        return 0;
    }
}
