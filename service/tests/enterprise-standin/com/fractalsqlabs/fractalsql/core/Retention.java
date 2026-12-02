/* SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.core;

/** The retention modes of the real library. */
public enum Retention {
    FADE, EXACT;

    public static Retention of(int code) {
        return values()[code];
    }
}
