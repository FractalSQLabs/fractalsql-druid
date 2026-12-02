/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import com.fractalsqlabs.fractalsql.core.PluginSignature;
import com.fractalsqlabs.fractalsql.core.ReasoningVfs;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Map;

/**
 * Creates model providers from the configured plugin jar.
 *
 * <p>The jar needs a valid signature from the reasoning-plugin key beside it
 * ({@code <jar>.sig}), unless {@code FSQL_REASONING_REQUIRE_SIGNATURE=0} is in
 * the environment; a signature that is present and wrong is always refused. The
 * jar names its provider class as a {@link java.util.ServiceLoader} service, and
 * the class has a public constructor taking the settings as a map.
 */
final class ProviderLoader {

    /* The codes a refusal reports. */
    private static final int REFUSED = -9001;
    private static final int INVALID = -1;
    private static final int RUNTIME = -5;

    private static final int MAX_JAR_BYTES = 256 * 1024 * 1024;
    private static final String SERVICE = "META-INF/services/" + ReasoningVfs.class.getName();

    /** The provider could not be created. */
    static final class LoadFailure extends Exception {
        private static final long serialVersionUID = 1L;
        final int code;

        LoadFailure(int code, String message)
        {
            super(message, null, false, false);
            this.code = code;
        }
    }

    private static boolean warnedUnsigned;
    /* The classes of the jar loaded last. Reusing them keeps what the provider shares between its instances. */
    private static byte[] loadedDigest;
    private static Class<? extends ReasoningVfs> loadedClass;

    private ProviderLoader() {}

    /** The jar's bytes once its signature allows it to be loaded; null when they still have to be read. */
    private static byte[] verified(String path) throws LoadFailure
    {
        final boolean require = !String.valueOf(System.getenv("FSQL_REASONING_REQUIRE_SIGNATURE")).startsWith("0");
        final PluginSignature.Check check =
                PluginSignature.verify(Path.of(path), PluginSignature.Signer.REASONING);
        switch (check.status()) {
            case VALID:
                return check.bytes();
            case INVALID:
                throw new LoadFailure(REFUSED, "reasoning plugin \"" + path + "\" failed signature verification -- "
                        + "refusing to load (the plugin or its .sig is corrupt or not from FractalSQLabs)");
            default:
                break;
        }
        if (!require) {
            if (!warnedUnsigned) {
                warnedUnsigned = true;
                Log.warn("loading reasoning plugin \"" + path
                        + "\" without a signature (FSQL_REASONING_REQUIRE_SIGNATURE=0)");
            }
            return null;
        }
        if (check.status() == PluginSignature.Status.MISSING) {
            throw new LoadFailure(REFUSED, "no signature found for reasoning plugin \"" + path + "\" (expected \""
                    + path + ".sig\"); place the .sig beside the plugin, or set "
                    + "FSQL_REASONING_REQUIRE_SIGNATURE=0 to load an unsigned plugin");
        }
        throw new LoadFailure(REFUSED, "could not read reasoning plugin \"" + path
                + "\" for signature verification -- refusing to load");
    }

    /** The path rules of a plugin: absolute, without traversal segments, and already canonical. */
    private static void canonical(String path) throws LoadFailure
    {
        if (path.charAt(0) != '/') {
            throw new LoadFailure(INVALID, "fractalsql: reasoning plugin path must be absolute (got '" + path + "')");
        }
        if (path.contains("/../") || path.contains("/./")) {
            throw new LoadFailure(INVALID,
                    "fractalsql: reasoning plugin path contains traversal segment (got '" + path + "')");
        }
        if (path.endsWith("/..") || path.endsWith("/.")) {
            throw new LoadFailure(INVALID,
                    "fractalsql: reasoning plugin path ends in traversal segment (got '" + path + "')");
        }
        final String resolved;
        try {
            resolved = Path.of(path).toRealPath().toString();
        } catch (IOException e) {
            final String why = e instanceof NoSuchFileException ? "No such file or directory"
                    : e instanceof AccessDeniedException ? "Permission denied" : e.getMessage();
            throw new LoadFailure(INVALID, "fractalsql: path canonicalization of '" + path + "' failed: " + why);
        }
        if (!resolved.equals(path)) {
            throw new LoadFailure(INVALID, "fractalsql: reasoning plugin path is not canonical (got '" + path
                    + "', resolves to '" + resolved + "')");
        }
    }

    /** The plugin's classes come from the verified bytes alone; the engine's interfaces come from the daemon. */
    private static final class Loader extends ClassLoader {
        private final Map<String, byte[]> classes;

        Loader(Map<String, byte[]> classes)
        {
            super(ProviderLoader.class.getClassLoader());
            this.classes = classes;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException
        {
            final byte[] bytes = classes.get(name);
            if (bytes == null) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    c = defineClass(name, bytes, 0, bytes.length);
                }
                if (resolve) {
                    resolveClass(c);
                }
                return c;
            }
        }
    }

    private static String providerName(byte[] service)
    {
        for (String line : new String(service, StandardCharsets.UTF_8).split("\n")) {
            final String name = line.split("#", 2)[0].strip();
            if (!name.isEmpty()) {
                return name;
            }
        }
        return null;
    }

    private static Class<? extends ReasoningVfs> providerClass(String path, byte[] jar) throws LoadFailure
    {
        final byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(jar);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        if (Arrays.equals(digest, loadedDigest)) {
            return loadedClass;
        }
        try {
            final JarImage image = JarImage.read(jar);
            final byte[] service = image.entry(SERVICE);
            final String name = service == null ? null : providerName(service);
            if (name == null) {
                throw new LoadFailure(RUNTIME, "fractalsql: plugin '" + path + "' names no reasoning provider");
            }
            final Class<? extends ReasoningVfs> type =
                    Class.forName(name, true, new Loader(image.classes())).asSubclass(ReasoningVfs.class);
            loadedDigest = digest;
            loadedClass = type;
            return type;
        } catch (IOException | ClassNotFoundException | ClassCastException | LinkageError e) {
            throw new LoadFailure(RUNTIME, "fractalsql: cannot load plugin '" + path + "': " + e.getMessage());
        }
    }

    /** A new provider from the jar at {@code path}, configured by {@code settings}. */
    static synchronized ReasoningVfs create(String path, Map<String, String> settings) throws LoadFailure
    {
        byte[] jar = verified(path);
        canonical(path);
        if (jar == null) {
            try (InputStream in = Files.newInputStream(Path.of(path))) {
                jar = in.readNBytes(MAX_JAR_BYTES);
            } catch (IOException e) {
                throw new LoadFailure(RUNTIME, "fractalsql: cannot load plugin '" + path + "': " + e.getMessage());
            }
        }
        final ReasoningVfs provider;
        try {
            provider = providerClass(path, jar).getConstructor(Map.class).newInstance(settings);
        } catch (NoSuchMethodException e) {
            throw new LoadFailure(RUNTIME, "fractalsql: plugin '" + path + "' cannot be configured by a host");
        } catch (InvocationTargetException e) {
            throw new LoadFailure(RUNTIME, "fractalsql: the reasoning plugin refused its configuration (code "
                    + code(e.getCause()) + ")");
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new LoadFailure(RUNTIME, "fractalsql: cannot start plugin '" + path + "': " + e);
        }
        if (provider.abiVersion() != ReasoningVfs.ABI_VERSION) {
            final int abi = provider.abiVersion();
            provider.close();
            throw new LoadFailure(RUNTIME, "fractalsql: plugin abi_version=" + abi + " expected "
                    + ReasoningVfs.ABI_VERSION);
        }
        return provider;
    }

    /** The number a provider's refusal carries, when it carries one. */
    private static int code(Throwable refusal)
    {
        try {
            return (Integer) refusal.getClass().getMethod("code").invoke(refusal);
        } catch (ReflectiveOperationException | ClassCastException e) {
            return INVALID;
        }
    }
}
