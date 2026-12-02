/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import org.apache.druid.math.expr.Expr;
import org.apache.druid.math.expr.ExprMacroTable;
import org.apache.druid.math.expr.InputBindings;
import org.apache.druid.math.expr.Parser;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FractalSqlStampTest {

    private static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final long NOW = System.currentTimeMillis() / 1000;
    private static final String NAME = "fractal_isolate_background";

    private static List<Expr> args(String... texts)
    {
        final List<Expr> out = new ArrayList<>();
        for (String text : texts) {
            out.add(Parser.parse(text, ExprMacroTable.nil()));
        }
        return out;
    }

    private static String sign(String... texts)
    {
        return FractalSqlStamp.sign(KEY, NAME, NOW + 600, args(texts));
    }

    private static String refusal(String token, long now, String... texts)
    {
        return FractalSqlStamp.refusal(KEY, token, NAME, args(texts), now);
    }

    @Test
    void theTokenIsAnOrdinaryHs256JsonWebToken() throws Exception
    {
        final String[] parts = sign("7").split("\\.");
        assertEquals(3, parts.length);
        assertEquals("{\"alg\":\"HS256\",\"typ\":\"fsql-sql+jwt\"}",
                new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8));
        final Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY, "HmacSHA256"));
        assertEquals(parts[2], Base64.getUrlEncoder().withoutPadding().encodeToString(
                mac.doFinal((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII))));
    }

    @Test
    void aTokenAdmitsOnlyTheCallItWasMadeFor()
    {
        final String token = sign("'prompt'", "\"body\"");
        assertNull(refusal(token, NOW, "'prompt'", "\"body\""));
        assertNull(refusal(token, NOW, "'prompt'", "\"another_column\""), "a column's value is not covered");
        assertNull(refusal(token, NOW, "'prompt'", "'now a constant'"));
        assertNotNull(refusal(token, NOW, "'another prompt'", "\"body\""));
        assertNotNull(refusal(token, NOW, "\"body\"", "\"body\""), "a signed constant stays a constant");
        assertNotNull(refusal(token, NOW));
        assertNotNull(FractalSqlStamp.refusal(KEY, token, "fractal_reason", args("'prompt'", "\"body\""), NOW));
        final byte[] other = "another key, also of 32 bytes!!!".getBytes(StandardCharsets.UTF_8);
        assertNotNull(FractalSqlStamp.refusal(other, token, NAME, args("'prompt'", "\"body\""), NOW));
        assertNull(refusal(token, NOW + 600 + 29, "'prompt'", "\"body\""), "clocks may differ a little");
        assertEquals("has expired", refusal(token, NOW + 600 + 30, "'prompt'", "\"body\""));
    }

    @Test
    void anAlteredTokenIsRefused()
    {
        final String token = sign("7");
        for (int i = 0; i < token.length(); i += 7) {
            final char swapped = token.charAt(i) == 'A' ? 'B' : 'A';
            assertNotNull(refusal(token.substring(0, i) + swapped + token.substring(i + 1), NOW, "7"), "at " + i);
        }
        for (int length = 0; length < token.length(); length += 5) {
            assertNotNull(refusal(token.substring(0, length), NOW, "7"), "cut to " + length);
        }
        final String none = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"alg\":\"none\",\"typ\":\"fsql-sql+jwt\"}".getBytes(StandardCharsets.UTF_8));
        assertNotNull(refusal(none + "." + token.split("\\.")[1] + ".", NOW, "7"));
    }

    private static Expr parse(Properties props, String text)
    {
        final FractalSqlConfig config = new FractalSqlConfig(() -> props);
        final FractalSqlSessions sessions = new FractalSqlSessions();
        final FractalExprMacro macro = new FractalExprMacro() {
            @Override
            protected FractalFn.Spec spec()
            {
                return FractalFn.byName("FRACTAL_ISOLATE_BACKGROUND");
            }

            @Override
            protected FractalExpr create(FractalFn.Spec spec, List<Expr> a)
            {
                return new FractalExpr(this, spec, a, null, config, sessions, null, null, null);
            }
        };
        return Parser.parse(text, new ExprMacroTable(List.of(macro)));
    }

    private static Properties closed(String key)
    {
        final Properties props = new Properties();
        props.setProperty("druid.auth.authorizers", "[\"basic\"]");
        if (key != null) {
            props.setProperty("druid.fractalsql.sql.signing_key", key);
        }
        return props;
    }

    @Test
    void aSignedNativeExpressionRunsAndKeepsItsSignatureWhenWrittenOut()
    {
        final Properties props = closed(new String(KEY, StandardCharsets.UTF_8));
        final String token = sign("7");
        final Expr signed = parse(props, NAME + "(7, '" + token + "')");
        signed.eval(InputBindings.nilBindings());
        signed.eval(InputBindings.nilBindings());
        parse(props, signed.stringify()).eval(InputBindings.nilBindings());

        for (String refused : new String[] {NAME + "(7)", NAME + "(8, '" + token + "')",
                NAME + "(7, '" + token.substring(0, token.length() - 2) + "')"}) {
            final IllegalStateException why = assertThrows(IllegalStateException.class,
                    () -> parse(props, refused).eval(InputBindings.nilBindings()), refused);
            assertTrue(why.getMessage().contains(FractalSqlAccess.CLOSED), why.getMessage());
        }
        assertThrows(IllegalStateException.class,
                () -> parse(closed(null), NAME + "(7, '" + token + "')").eval(InputBindings.nilBindings()));
        assertThrows(RuntimeException.class, () -> parse(props, NAME + "(7, 'not a token')"));
    }

    @Test
    void theKeyMayComeFromADruidConfigProvider()
    {
        final String text = new String(KEY, StandardCharsets.UTF_8);
        final Properties props = closed("{\"type\":\"mapString\",\"config\":{\"signing_key\":\"" + text + "\"}}");
        final FractalSqlConfig config = new FractalSqlConfig(() -> props);
        assertArrayEquals(KEY, config.signingKey());
        assertEquals("<set>", config.describe().get("sql.signing_key"));
        parse(props, NAME + "(7, '" + sign("7") + "')").eval(InputBindings.nilBindings());
        for (String wrong : new String[] {
                "{\"type\":\"environment\",\"variables\":{\"signing_key\":\"FSQL_TEST_VARIABLE_THAT_IS_NOT_SET\"}}",
                "{\"type\":\"mapString\",\"config\":{\"another\":\"" + text + "\"}}",
                "{\"type\":\"mapString\",\"config\":{\"signing_key\":\"too short\"}}",
                "{\"type\":\"mapString\",\"config\":{\"signing_key\":\"" + text + "\"}",
                "{\"type\":\"no such provider\",\"secret\":\"" + text + "\"}"}) {
            final IllegalArgumentException why = assertThrows(IllegalArgumentException.class,
                    () -> new FractalSqlConfig(() -> closed(wrong)), wrong);
            for (Throwable t = why; t != null; t = t.getCause()) {
                assertFalse(String.valueOf(t.getMessage()).contains(text), "the key is quoted: " + t.getMessage());
            }
        }
    }

    @Test
    void aRefusedChangeOfStateSaysWhySigningDidNotCoverIt()
    {
        final Properties props = closed(new String(KEY, StandardCharsets.UTF_8));
        final IllegalStateException why = assertThrows(IllegalStateException.class,
                () -> parse(props, NAME + "(7)").eval(InputBindings.nilBindings()));
        assertTrue(why.getMessage().contains("when all its arguments are constants"), why.getMessage());
    }

    @Test
    void aSignatureLastsNoLongerThanItsWork()
    {
        final long now = 1_000_000_000L;
        final long longest = 3600;
        // A query: as long as it may run, which is five minutes unless it says otherwise.
        assertLifetime(300, FractalSqlStamp.expiry(now, false, false, 300_000, longest) - now);
        assertLifetime(2, FractalSqlStamp.expiry(now, false, false, 1_001, longest) - now);
        assertLifetime(longest, FractalSqlStamp.expiry(now, false, false, Long.MAX_VALUE, longest) - now);
        assertLifetime(longest, FractalSqlStamp.expiry(now, false, false, 0, longest) - now);
        // A change of state: a minute at most.
        assertLifetime(60, FractalSqlStamp.expiry(now, false, true, 300_000, longest) - now);
        assertLifetime(60, FractalSqlStamp.expiry(now, false, true, 0, longest) - now);
        assertLifetime(10, FractalSqlStamp.expiry(now, false, true, 10_000, longest) - now);
        // A task has no time limit of its own.
        assertLifetime(longest, FractalSqlStamp.expiry(now, true, false, 300_000, longest) - now);
        assertLifetime(longest, FractalSqlStamp.expiry(now, true, true, 1_000, longest) - now);
        assertEquals(FractalSqlStamp.expiry(990, false, false, 300_000, longest),
                FractalSqlStamp.expiry(1_001, false, false, 300_000, longest), "the same for a little while");
    }

    private static void assertLifetime(long wanted, long got)
    {
        assertTrue(got > wanted - 1 && got <= wanted + FractalSqlStamp.STEP, wanted + " wanted, " + got);
    }

    @Test
    void noSignatureCoversWhatCannotBeUndoneOrNeedsTheCallersLogin()
    {
        for (String name : new String[] {"FRACTAL_LEDGER_COMPACT", "FRACTAL_LEDGER_RESET_SOFT",
                "FRACTAL_LEDGER_RESET_HARD", "FRACTAL_LOCK_DESTRUCTIVE", "FRACTAL_INDEX_CREATE",
                "FRACTAL_INDEX_REBUILD", "FRACTAL_INDEX_DROP", "FRACTAL_STORE_MORPHOLOGY"}) {
            assertEquals(FractalSqlAccess.Need.MANAGE, FractalSqlAccess.needOf(name), name);
            assertFalse(FractalSqlAccess.signable(name), name);
        }
        assertTrue(FractalSqlAccess.signable("FRACTAL_REASON") && FractalSqlAccess.signable("FRACTAL_EMBED")
                && FractalSqlAccess.signable("FRACTAL_FEEDBACK_REPORT"));
        assertFalse(FractalSqlAccess.signable("FRACTAL_VERSION"), "nothing to sign");
        // Even a good token for one of them admits nothing.
        final Properties props = closed(new String(KEY, StandardCharsets.UTF_8));
        final String token = FractalSqlStamp.sign(KEY, "fractal_lock_destructive", NOW + 600, args());
        final FractalSqlConfig config = new FractalSqlConfig(() -> props);
        final FractalExprMacro macro = new FractalExprMacro() {
            @Override
            protected FractalFn.Spec spec()
            {
                return FractalFn.byName("FRACTAL_LOCK_DESTRUCTIVE");
            }

            @Override
            protected FractalExpr create(FractalFn.Spec spec, List<Expr> a)
            {
                return new FractalExpr(this, spec, a, null, config, null, null, null, null);
            }
        };
        final IllegalStateException why = assertThrows(IllegalStateException.class,
                () -> Parser.parse("fractal_lock_destructive('" + token + "')", new ExprMacroTable(List.of(macro)))
                        .eval(InputBindings.nilBindings()));
        assertTrue(why.getMessage().contains("No signature covers this function"), why.getMessage());
    }

    @Test
    void aShortKeyOrWindowStopsTheNode()
    {
        assertThrows(IllegalArgumentException.class, () -> new FractalSqlConfig(() -> closed("too short")));
        final Properties props = closed(null);
        props.setProperty("druid.fractalsql.sql.signature_ttl_seconds", "5");
        assertThrows(IllegalArgumentException.class, () -> new FractalSqlConfig(() -> props));
    }
}
