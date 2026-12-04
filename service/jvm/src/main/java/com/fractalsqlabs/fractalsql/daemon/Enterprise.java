/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.CoreContext;
import com.fractalsqlabs.fractalsql.core.CoreException;
import com.fractalsqlabs.fractalsql.core.PluginSignature;
import com.fractalsqlabs.fractalsql.core.StorageVfs;
import com.fractalsqlabs.fractalsql.core.optimize.Portfolio;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The enterprise tier: the ledger operations, the audit record reader and the
 * multimodal portfolio, from a jar that is licensed separately and named by the
 * {@code enterprise_lib} key.
 *
 * <p>The jar needs a valid signature from the enterprise key beside it
 * ({@code <jar>.sig}); {@code enterprise_require_signature=false} lets one
 * without a signature load, and a wrong signature is always refused. It is
 * loaded on the first enterprise call, once for the life of the process, and
 * from the bytes that were verified. Its classes join the engine's own packages,
 * which is what lets them work on a context's ledger.
 *
 * <p>The daemon compiles without it: everything here is reached by name.
 */
final class Enterprise {

    private static final int MAX_JAR_BYTES = 256 * 1024 * 1024;
    private static final String CORE = CoreContext.class.getPackageName() + ".";
    private static final String OPTIMIZE = Portfolio.class.getPackageName() + ".";

    /** The calls into the loaded jar. */
    static final class Api {
        private final MethodHandle flush;
        private final MethodHandle load;
        private final MethodHandle compact;
        private final MethodHandle resetSoft;
        private final MethodHandle resetHard;
        private final MethodHandle truthCount;
        private final MethodHandle shadowCount;
        private final MethodHandle setRetention;
        private final MethodHandle auditUnpack;
        private final MethodHandle multimodal;
        private final MethodHandle pareto;
        private final Object exact;

        private Api(MethodHandles.Lookup core, boolean portfolio) throws ReflectiveOperationException
        {
            final ClassLoader loader = core.lookupClass().getClassLoader();
            final Class<?> ledger = Class.forName(CORE + "EnterpriseLedger", true, loader);
            final Class<?> retention = Class.forName(CORE + "Retention", true, loader);
            final MethodType onContext = MethodType.methodType(void.class, CoreContext.class);
            final MethodType count = MethodType.methodType(int.class, CoreContext.class);
            final MethodHandles.Lookup public_ = MethodHandles.publicLookup();
            flush = public_.findStatic(ledger, "flush", onContext);
            load = public_.findStatic(ledger, "load", onContext);
            compact = public_.findStatic(ledger, "compact", onContext);
            resetSoft = public_.findStatic(ledger, "resetSoft", onContext);
            resetHard = public_.findStatic(ledger, "resetHard", onContext);
            truthCount = public_.findStatic(ledger, "truthCount", count);
            shadowCount = public_.findStatic(ledger, "shadowCount", count);
            setRetention = public_.findStatic(ledger, "setRetention",
                    MethodType.methodType(void.class, CoreContext.class, retention));
            auditUnpack = public_.findStatic(ledger, "auditUnpack",
                    MethodType.methodType(byte[].class, byte[].class));
            // A library without the multimodal portfolio serves the ledger all the same.
            if (portfolio) {
                final Class<?> optimizer = Class.forName(OPTIMIZE + "MultimodalPortfolio", true, loader);
                multimodal = public_.findStatic(optimizer, "optimize", MethodType.methodType(List.class,
                        double[].class, double[].class, int.class, int.class, double.class, double.class,
                        long.class, boolean.class, boolean.class));
                pareto = public_.findStatic(optimizer, "pareto", MethodType.methodType(List.class, double[].class,
                        double[].class, int.class, int.class, int.class, long.class, boolean.class,
                        boolean.class));
            } else {
                multimodal = null;
                pareto = null;
            }
            exact = retention.getMethod("of", int.class).invoke(null, 1);
        }

        @FunctionalInterface
        private interface Call<T> {
            T make() throws Throwable;
        }

        /** Makes a call; what the jar refuses with is passed on. */
        private static <T> T call(Call<T> c)
        {
            try {
                return c.make();
            } catch (RuntimeException | Error e) {
                throw e;
            } catch (Throwable e) {
                throw new CoreException(CoreException.RUNTIME, "fractalsql: the enterprise call failed: " + e);
            }
        }

        private static void run(MethodHandle h, Object... arguments)
        {
            call(() -> h.invokeWithArguments(arguments));
        }

        void flush(CoreContext c)
        {
            run(flush, c);
        }

        void load(CoreContext c)
        {
            run(load, c);
        }

        void compact(CoreContext c)
        {
            run(compact, c);
        }

        void resetSoft(CoreContext c)
        {
            run(resetSoft, c);
        }

        void resetHard(CoreContext c)
        {
            run(resetHard, c);
        }

        int truthCount(CoreContext c)
        {
            return call(() -> (int) truthCount.invokeExact(c));
        }

        int shadowCount(CoreContext c)
        {
            return call(() -> (int) shadowCount.invokeExact(c));
        }

        byte[] auditUnpack(byte[] blob)
        {
            return call(() -> (byte[]) auditUnpack.invokeExact(blob));
        }

        private static List<Object> records(Object list)
        {
            return new ArrayList<>((List<?>) list);
        }

        boolean hasPortfolio()
        {
            return multimodal != null;
        }

        /** Portfolios of different make-up: each has {@code weights()} and {@code sharpe()}. */
        List<Object> multimodal(double[] returns, double[] covariance, int k, int restarts, double overlap,
                double quality, long seed, boolean opposition, boolean levy)
        {
            return call(() -> records(multimodal.invokeWithArguments(returns, covariance, k, restarts, overlap,
                    quality, seed, opposition, levy)));
        }

        /** The front of return against risk: each has {@code weights()}, {@code expected()} and {@code risk()}. */
        List<Object> pareto(double[] returns, double[] covariance, int k, int restarts, int maxFront, long seed,
                boolean opposition, boolean levy)
        {
            return call(() -> records(pareto.invokeWithArguments(returns, covariance, k, restarts, maxFront, seed,
                    opposition, levy)));
        }
    }

    /** A component of one of the records the portfolio calls return. */
    static Object component(Object record, String name)
    {
        try {
            return record.getClass().getMethod(name).invoke(record);
        } catch (ReflectiveOperationException e) {
            throw new CoreException(CoreException.RUNTIME, "fractalsql: the enterprise call failed: " + e);
        }
    }

    private static boolean attempted;
    private static volatile Api api;

    private Enterprise() {}

    /** The storage of every session context. */
    static StorageVfs storage()
    {
        return LedgerFile.INSTANCE;
    }

    static boolean loaded()
    {
        return api != null;
    }

    /** The jar's calls, loading it if that has not been tried; null when there is no enterprise tier. */
    static synchronized Api api()
    {
        if (api != null || attempted) {
            return api;
        }
        attempted = true;
        final String path = Settings.current().enterpriseLib();
        if (path == null || path.isEmpty()) {
            return null;
        }
        final byte[] jar = admitted(path);
        if (jar == null) {
            return null;
        }
        try {
            api = define(jar);
        } catch (IOException | ReflectiveOperationException | LinkageError | IllegalArgumentException e) {
            Log.error("enterprise library \"" + path + "\" could not be loaded: " + e);
        }
        return api;
    }

    /** The bytes to load, once the signature rules allow them; null when they do not. */
    private static byte[] admitted(String path)
    {
        final boolean require = Settings.current().requireSignature();
        final PluginSignature.Check check =
                PluginSignature.verify(Path.of(path), PluginSignature.Signer.ENTERPRISE);
        switch (check.status()) {
            case VALID:
                return check.bytes();
            case INVALID:
                Log.error("enterprise library \"" + path + "\" failed signature verification -- refusing to load "
                        + "(the library or its .sig is corrupt or not from FractalSQLabs)");
                return null;
            case MISSING:
                if (require) {
                    Log.error("no signature found for enterprise library \"" + path + "\" (expected \"" + path
                            + ".sig\"); place the .sig beside the library, or set "
                            + "FRACTALSQL_ENTERPRISE_REQUIRE_SIGNATURE=0 to load an unsigned library");
                    return null;
                }
                Log.warn("no signature found for enterprise library \"" + path
                        + "\"; loading it unsigned because signature checks are off");
                break;
            default:
                if (require) {
                    Log.error("could not read enterprise library \"" + path
                            + "\" for signature verification -- refusing to load");
                    return null;
                }
                Log.warn("could not read enterprise library \"" + path
                        + "\" for signature verification; loading it unsigned because signature checks are off");
                break;
        }
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            return in.readNBytes(MAX_JAR_BYTES);
        } catch (IOException e) {
            Log.error("enterprise library \"" + path + "\" could not be loaded: " + e.getMessage());
            return null;
        }
    }

    private static Api define(byte[] jar) throws IOException, ReflectiveOperationException
    {
        final Map<String, byte[]> pending = new LinkedHashMap<>(JarImage.read(jar).classes());
        final boolean portfolio = pending.containsKey(OPTIMIZE + "MultimodalPortfolio");
        // Nothing is defined until the whole jar is known to be what it should be.
        for (String needed : new String[] {CORE + "EnterpriseLedger", CORE + "Retention"}) {
            if (!pending.containsKey(needed)) {
                throw new IOException("not the enterprise library: it has no " + needed);
            }
        }
        for (String name : pending.keySet()) {
            final String in = name.substring(0, name.lastIndexOf('.') + 1);
            if (!in.equals(CORE) && !in.equals(OPTIMIZE)) {
                throw new IOException("the library holds a class outside the engine's packages: " + name);
            }
        }
        final MethodHandles.Lookup core =
                MethodHandles.privateLookupIn(CoreContext.class, MethodHandles.lookup());
        final MethodHandles.Lookup optimize =
                MethodHandles.privateLookupIn(Portfolio.class, MethodHandles.lookup());
        // A class can only be defined after its supertypes, so go round until nothing is left.
        while (!pending.isEmpty()) {
            LinkageError missing = null;
            boolean progress = false;
            for (var it = pending.entrySet().iterator(); it.hasNext();) {
                final var entry = it.next();
                final boolean inner = entry.getKey().startsWith(OPTIMIZE);
                try {
                    (inner ? optimize : core).defineClass(entry.getValue());
                    it.remove();
                    progress = true;
                } catch (NoClassDefFoundError e) {
                    missing = e;
                }
            }
            if (!progress) {
                throw missing;
            }
        }
        return new Api(core, portfolio);
    }

    /** Why a reload's settings cannot be applied, or null. */
    static synchronized String refusal(DaemonConfig c)
    {
        final String current = Settings.current().enterpriseLib();
        if (api != null && (c.present & DaemonConfig.P_ENT_LIB) != 0 && current != null
                && !c.enterpriseLib.equals(current)) {
            return changed(current);
        }
        return null;
    }

    private static String changed(String current)
    {
        return "reload refused: enterprise_lib cannot be changed live while an enterprise library is loaded "
                + "(currently \"" + current + "\"); restart the daemon to change it";
    }

    /** Puts a configuration in force, unless it would change a library that is loaded. */
    static synchronized boolean apply(DaemonConfig c)
    {
        // A key taken out of the file changes the library too, back to what the environment names.
        final String next = (c.present & DaemonConfig.P_ENT_LIB) != 0 ? c.enterpriseLib
                : Settings.bootEnterpriseLib();
        final String current = Settings.current().enterpriseLib();
        if (api != null && !java.util.Objects.equals(next, current)) {
            Log.error(changed(current));
            return false;
        }
        Settings.apply(c);
        // A reload is the operator asking to try again: the file may have been replaced since the last attempt.
        if (api == null) {
            attempted = false;
        }
        return true;
    }

    /**
     * Gives a session's context the configured ledger retention, once the library
     * is loaded. Returns false while there is nothing to apply it with.
     */
    static boolean applyRetention(CoreContext context)
    {
        final String mode = System.getenv("FRACTALSQL_LEDGER_RETENTION");
        final boolean exact = "exact".equals(mode);
        if (mode != null && !mode.isEmpty() && !exact && !mode.equals("fade")) {
            Log.warn("FRACTALSQL_LEDGER_RETENTION=\"" + mode + "\" is not recognised (fade or exact); using fade");
        }
        final Api loaded = api;
        if (loaded == null) {
            return false;
        }
        if (exact) {
            synchronized (context) {
                Api.run(loaded.setRetention, context, loaded.exact);
            }
        }
        return true;
    }

    /** Appends a record to the decision audit chain, redacted as configured. */
    static void writeAudit(byte[] record) throws IOException
    {
        // The configuration record goes first: it is the oldest thing to say.
        WorkLimits.flush();
        LedgerFile.INSTANCE.writeEntry(2, AuditRedaction.apply(record));
    }

    /** {@link #writeAudit} for a record that must never fail the call it describes. */
    static void auditBestEffort(byte[] record)
    {
        try {
            writeAudit(record);
        } catch (IOException | RuntimeException e) {
            Log.warn("the audit record was not written: " + e.getMessage());
        }
    }
}
