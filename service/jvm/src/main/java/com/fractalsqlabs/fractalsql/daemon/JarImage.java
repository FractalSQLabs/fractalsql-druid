/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The contents of a jar held in memory. The daemon loads code only from the
 * bytes whose signature it checked, never by opening the file a second time.
 */
final class JarImage {

    private static final long MAX_UNPACKED = 256L * 1024 * 1024;

    private final Map<String, byte[]> entries;

    private JarImage(Map<String, byte[]> entries)
    {
        this.entries = entries;
    }

    static JarImage read(byte[] jar) throws IOException
    {
        final Map<String, byte[]> entries = new LinkedHashMap<>();
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(jar))) {
            for (ZipEntry e = zip.getNextEntry(); e != null; e = zip.getNextEntry()) {
                if (e.isDirectory()) {
                    continue;
                }
                final byte[] content = zip.readNBytes((int) (MAX_UNPACKED - total) + 1);
                total += content.length;
                if (total > MAX_UNPACKED) {
                    throw new IOException("the jar unpacks to more than " + MAX_UNPACKED + " bytes");
                }
                if (entries.put(e.getName(), content) != null) {
                    throw new IOException("the jar holds " + e.getName() + " twice");
                }
            }
        }
        if (entries.isEmpty()) {
            throw new IOException("not a jar");
        }
        return new JarImage(entries);
    }

    byte[] entry(String name)
    {
        return entries.get(name);
    }

    /** The classes the jar holds, by binary name. */
    Map<String, byte[]> classes()
    {
        final Map<String, byte[]> out = new LinkedHashMap<>();
        entries.forEach((name, content) -> {
            if (name.endsWith(".class") && !name.startsWith("META-INF/") && !name.endsWith("module-info.class")) {
                out.put(name.substring(0, name.length() - 6).replace('/', '.'), content);
            }
        });
        return out;
    }
}
