/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The jars the build takes from include/common are the ones its checksum list names. */
class VendoredJarsTest
{
    @Test
    void theVendoredJarsMatchTheirChecksums() throws IOException, NoSuchAlgorithmException
    {
        final Path common = Path.of("..", "include", "common");
        final List<String> lines = Files.readAllLines(common.resolve(".artifacts.sha256"), StandardCharsets.UTF_8);
        assertTrue(lines.stream().anyMatch(l -> l.endsWith("libfractalsql-community-sovereign-java.jar")), "engine listed");
        for (String line : lines) {
            final String[] entry = line.trim().split("\\s+");
            final StringBuilder digest = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(common.resolve(entry[1])))) {
                digest.append(String.format("%02x", b));
            }
            assertEquals(entry[0], digest.toString(), entry[1]);
        }
    }
}
