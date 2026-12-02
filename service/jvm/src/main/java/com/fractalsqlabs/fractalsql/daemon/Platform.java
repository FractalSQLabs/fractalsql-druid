/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;

/** What the daemon needs to know about the users of the system. */
final class Platform {

    private Platform() {}

    /** The user id the daemon acts as. */
    static int effectiveUid()
    {
        try {
            final Path status = Path.of("/proc/self/status");
            if (Files.isReadable(status)) {
                for (String line : Files.readAllLines(status, StandardCharsets.UTF_8)) {
                    // Real, effective, saved and file system ids.
                    if (line.startsWith("Uid:")) {
                        return (int) Long.parseLong(line.substring(4).trim().split("\\s+")[1]);
                    }
                }
            }
            // Without /proc: a file the daemon creates belongs to the user it acts as.
            final Path probe = Files.createTempFile("fsqld", null);
            try {
                return (Integer) Files.getAttribute(probe, "unix:uid");
            } finally {
                Files.delete(probe);
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot tell which user the daemon runs as", e);
        }
    }

    /**
     * The user id behind a principal. A number cannot be turned into a principal
     * safely, because the system's lookup tries it as an account name first, so
     * ids are compared instead. The JDK's Unix principals have their id as their
     * hash code; {@link #userIdsReadable} confirms that on this runtime.
     */
    static int userId(UserPrincipal user)
    {
        return user.hashCode();
    }

    /** Whether {@link #userId} holds for the owner of a file that exists. */
    static boolean userIdsReadable(Path file)
    {
        try {
            return userId(Files.getOwner(file)) == (Integer) Files.getAttribute(file, "unix:uid");
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }
}
