/* SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.core;

import java.nio.charset.StandardCharsets;

/**
 * A stand-in for the enterprise library's ledger, to drive the daemon's side of the seam through answers the real
 * library never gives: errors, counts out of range, results too large. See {@link Mode}.
 */
public final class EnterpriseLedger {

    private EnterpriseLedger() {
    }

    public static void flush(CoreContext context) {
        Mode.answer();
    }

    public static void load(CoreContext context) {
        Mode.answer();
    }

    public static void compact(CoreContext context) {
        Mode.answer();
    }

    public static void resetSoft(CoreContext context) {
        Mode.answer();
    }

    public static void resetHard(CoreContext context) {
        Mode.answer();
    }

    private static int count() {
        Mode.answer();
        return (int) Math.min(Mode.number("count", 3), Integer.MAX_VALUE);
    }

    public static int truthCount(CoreContext context) {
        return count();
    }

    public static int shadowCount(CoreContext context) {
        return count();
    }

    public static void setRetention(CoreContext context, Retention retention) {
    }

    public static byte[] auditUnpack(byte[] blob) {
        return switch (Mode.get("unpack", "ok")) {
            case "huge" -> new byte[17 * 1024 * 1024];
            case "fail" -> throw new CoreException(CoreException.INVALID, "the stand-in cannot decode");
            case "empty" -> new byte[0];
            default -> "{\"mock\":true,\"records\":[]}".getBytes(StandardCharsets.US_ASCII);
        };
    }
}
