/* SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * How the stand-in behaves, read on every call from the file FSQL_MOCK_ENT_MODE names, as "key=value" lines, so a
 * test changes it between calls without restarting the daemon:
 *   ret=N         every ledger and portfolio call fails with code N (default 0: succeed)
 *   count=N       what the truth and shadow counts report (default 3)
 *   nfound=N      how many portfolios a portfolio call reports (default 2)
 *   nan=1         the weights and sharpes are not finite
 *   unpack=MODE   ok (default), huge (more than the daemon allows), fail (an error), empty
 */
public final class Mode {

    private Mode() {
    }

    public static String get(String key, String fallback) {
        String file = System.getenv("FSQL_MOCK_ENT_MODE");
        if (file != null) {
            try {
                for (String line : Files.readAllLines(Path.of(file))) {
                    if (line.startsWith(key + "=")) {
                        return line.substring(key.length() + 1).trim();
                    }
                }
            } catch (IOException unreadable) {
                return fallback;
            }
        }
        return fallback;
    }

    public static long number(String key, long fallback) {
        return Long.parseLong(get(key, Long.toString(fallback)));
    }

    public static void answer() {
        long code = number("ret", 0);
        if (code != 0) {
            throw new CoreException((int) code, "the stand-in was told to fail");
        }
    }
}
