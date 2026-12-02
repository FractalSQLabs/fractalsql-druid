/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.nio.charset.StandardCharsets;

/** What a configured path has to look like before anything tries to open it. */
final class PathRule {

    static final int MAX_BYTES = 8192;

    private PathRule() {}

    /** Why the path is refused, or null when it is acceptable. */
    static String refusal(String path)
    {
        if (path == null || path.isEmpty()) {
            return "path must not be empty";
        }
        if (path.getBytes(StandardCharsets.UTF_8).length >= MAX_BYTES) {
            return "path is too long";
        }
        // Two dots anywhere refuse the path, whatever they are part of.
        if (path.charAt(0) != '/' || path.contains("..")) {
            return "must be an absolute path with no '..' segments";
        }
        return null;
    }
}
