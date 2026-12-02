/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

/**
 * The packed vector format: its dimension field is 16 bits, so a longer vector must be refused with a message that names
 * the limit, never written with a shortened length.
 */
public final class VectorProbe {

    private static boolean failed;

    private VectorProbe() {}

    private static void check(String label, boolean ok)
    {
        System.out.println((ok ? "OK: " : "FAIL: ") + label);
        failed |= !ok;
    }

    public static void main(String[] args)
    {
        final float[] longest = new float[65535];
        java.util.Arrays.fill(longest, 0.5f);
        final byte[] packed = Vectors.pack(longest);
        check("65535 dimensions pack", packed.length == 4 + 4 * 65535);
        check("the length field reads 0xffff", (packed[0] & 0xff) == 0xff && (packed[1] & 0xff) == 0xff);
        check("and unpacks", Vectors.unpack(packed) != null);
        boolean refused = false;
        boolean named = false;
        try {
            Vectors.pack(new float[70000]);
        } catch (Support.ToolError e) {
            refused = e.kind == Support.ErrorClass.SCHEMA;
            named = e.getMessage().contains("65535");
        }
        check("70000 dimensions are refused as a schema error", refused);
        check("the refusal names the limit", named);
        check("a packed vector with a wrong length is not read", Vectors.unpack(new byte[] {2, 0, 0, 0}) == null);
        check("a short buffer is not read", Vectors.unpack(new byte[3]) == null);
        check("numbers come back as written", "[0.5,-2,0.100000001]".equals(
                Vectors.unpack(Vectors.pack(Vectors.parseText("[0.5, -2, 0.1]")))));
        check("text that is not a vector is refused", Vectors.parseText("[1, x]") == null && Vectors.parseText("  ") == null);
        System.exit(failed ? 1 : 0);
    }
}
