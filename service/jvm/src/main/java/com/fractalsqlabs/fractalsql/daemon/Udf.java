/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.daemon;

import java.nio.charset.StandardCharsets;

/**
 * How a SQL function is run: it is opened once per statement, called once per
 * row, and closed when the statement ends.
 */
final class Udf {

    private Udf() {}

    /** The kind of value a function returns. */
    enum Kind { STR, INT, REAL }

    /* Argument kinds, as the statement declares them. */
    static final int STRING = 0;
    static final int REAL = 1;
    static final int INT = 2;
    static final int DECIMAL = 4;

    /** The size of the message a refused statement reports, terminator included. */
    static final int MESSAGE_SIZE = 512;

    /** Opens a statement, or refuses it with a message for the caller. */
    @FunctionalInterface
    interface Opener {
        Body open(Statement st) throws Refused;
    }

    /** One open statement. */
    @FunctionalInterface
    interface Body {
        Value call(Row row) throws Failed;

        /** Releases what the statement holds. */
        default void close() {}
    }

    /** Statement setup was refused; the message goes to the caller. */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;

        Refused(String message)
        {
            super(message, null, false, false);
        }
    }

    /**
     * A call failed. The caller learns only that it did; a message, when there is
     * one, goes to the daemon's log.
     */
    static final class Failed extends Exception {
        private static final long serialVersionUID = 1L;

        Failed()
        {
            super(null, null, false, false);
        }

        Failed(String message)
        {
            super(message, null, false, false);
        }
    }

    /**
     * A statement as a function sees it when it opens: how many arguments, their
     * kinds, and the values that are the same on every row. A function sets the
     * kinds it wants its values delivered in, and the limits of its result.
     */
    static final class Statement {
        final int count;
        final int[] types;
        private final byte[][] constants;
        /** The longest string result the function can return, in bytes. */
        long maxLength;
        /** Whether a result can be SQL NULL. */
        boolean maybeNull;

        Statement(int[] types, byte[][] constants)
        {
            this.count = types.length;
            this.types = types;
            this.constants = constants;
        }

        /** The constant value of an argument, or null when it varies or is NULL. */
        byte[] constant(int i)
        {
            return constants[i];
        }

        /** Refuses the statement unless it has exactly {@code n} arguments. */
        void arguments(int n, String signature) throws Refused
        {
            if (count != n) {
                throw new Refused(signature + ": expected " + n + (n == 1 ? " argument" : " arguments")
                        + ", got " + count);
            }
        }

        /** Sets the kinds of the leading arguments. */
        void kinds(int... kinds)
        {
            System.arraycopy(kinds, 0, types, 0, Math.min(kinds.length, count));
        }

        /** The usual setup of a function that answers with a JSON document. */
        void document()
        {
            maybeNull = true;
            maxLength = 16 * 1024 * 1024;
        }
    }

    /** The values of one row. An argument past the end of the list is absent, which reads as NULL. */
    static final class Row {
        private final int[] types;
        private final byte[][] values;

        Row(int[] types, byte[][] values)
        {
            this.types = types;
            this.values = values;
        }

        int count()
        {
            return values.length;
        }

        boolean isNull(int i)
        {
            return i >= values.length || values[i] == null;
        }

        /**
         * The bytes of a string argument, which the row lets go of: for large text
         * that is read once, so that its memory can be used again during the call.
         */
        byte[] take(int i)
        {
            final byte[] b = bytes(i);
            if (b != null) {
                values[i] = null;
            }
            return b;
        }

        /** The bytes of a string argument, or null. */
        byte[] bytes(int i)
        {
            return i < values.length ? values[i] : null;
        }

        /** The value of a string argument up to its first zero byte, or null. */
        String text(int i)
        {
            final byte[] b = bytes(i);
            if (b == null) {
                return null;
            }
            int n = 0;
            while (n < b.length && b[n] != 0) {
                n++;
            }
            return new String(b, 0, n, StandardCharsets.UTF_8);
        }

        /**
         * The bytes of an argument up to its first zero byte, one character each, for
         * text that is stored and given back exactly as it came.
         */
        String octets(int i)
        {
            final byte[] b = bytes(i);
            if (b == null) {
                return null;
            }
            int n = 0;
            while (n < b.length && b[n] != 0) {
                n++;
            }
            return new String(b, 0, n, StandardCharsets.ISO_8859_1);
        }

        /** The value of an argument declared INT; the argument must not be NULL. */
        long integer(int i)
        {
            if (types[i] != INT && types[i] != REAL) {
                throw new IllegalStateException("argument " + i + " is not numeric");
            }
            return little(values[i]);
        }

        /** The value of an argument declared REAL; the argument must not be NULL. */
        double real(int i)
        {
            if (types[i] != INT && types[i] != REAL) {
                throw new IllegalStateException("argument " + i + " is not numeric");
            }
            return Double.longBitsToDouble(little(values[i]));
        }
    }

    /** The eight bytes of a numeric value, little-endian. */
    static long little(byte[] b)
    {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = v << 8 | b[i] & 0xff;
        }
        return v;
    }

    /** A result: a string, a number, or NULL. */
    static final class Value {
        static final Value NULL = new Value(true, null, 0);

        final boolean isNull;
        final byte[] string;
        final long bits;

        private Value(boolean isNull, byte[] string, long bits)
        {
            this.isNull = isNull;
            this.string = string;
            this.bits = bits;
        }

        static Value of(byte[] string)
        {
            return new Value(false, string, 0);
        }

        static Value of(String string)
        {
            return new Value(false, string.getBytes(StandardCharsets.UTF_8), 0);
        }

        static Value integer(long v)
        {
            return new Value(false, null, v);
        }

        static Value real(double v)
        {
            return new Value(false, null, Double.doubleToRawLongBits(v));
        }
    }
}
