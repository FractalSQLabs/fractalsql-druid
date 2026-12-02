/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.druid.math.expr.Expr;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The SQL planner's signed word that a statement's user may call a function.
 *
 * <p>A native expression does not say who sent it. The planner does know, so it adds one of these as a last argument to
 * each guarded call it writes, and the expression checks it wherever it is evaluated.
 *
 * <p>The form is a JSON Web Token in JWS compact serialization (RFC 7515, RFC 7519) signed with HMAC-SHA-256. Exactly
 * one header is accepted, so a token cannot choose how it is checked (RFC 8725). The claims name the function, the time
 * the token expires, and a digest of the arguments that are constants in the statement. Other arguments, such as those
 * read from columns, are not covered, because their values are not known when the statement is planned: whoever holds
 * the token can give them any value until it expires. For that reason the planner signs a call that changes state only
 * when all its arguments are constants, gives a token no longer than its work needs ({@link #expiry}), and never signs
 * some functions at all ({@link FractalSqlAccess#signable}).
 */
final class FractalSqlStamp {

    private static final String HEADER =
            encode("{\"alg\":\"HS256\",\"typ\":\"fsql-sql+jwt\"}".getBytes(StandardCharsets.UTF_8)) + ".";

    private static final String AUDIENCE = "fractalsql:sql";

    /** How far apart two nodes' clocks may be, in seconds. */
    static final long LEEWAY = 30;

    /** Expiry times are rounded up to this, so that the same statement stays the same native query for a while. */
    static final long STEP = 30;

    /** The longest a call that changes state stays good in a query, in seconds. */
    static final long MANAGE_LIFETIME = 60;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FractalSqlStamp() {}

    /**
     * When a call signed now expires, in seconds since the epoch. A signature should not outlive the work it was made
     * for: a query's calls last as long as the query may run, and a change of state a minute at most. Nothing lasts
     * longer than the operator's longest lifetime, which is what a task gets, having no time limit of its own.
     *
     * @param timeoutMillis how long the query may run; 0 or less when it has no limit
     */
    static long expiry(long now, boolean task, boolean changesState, long timeoutMillis, long longest)
    {
        long lifetime = longest;
        if (!task && timeoutMillis > 0) {
            lifetime = Math.min(longest, timeoutMillis / 1000 + (timeoutMillis % 1000 == 0 ? 0 : 1));
        }
        if (!task && changesState) {
            lifetime = Math.min(lifetime, MANAGE_LIFETIME);
        }
        return (Math.addExact(now, lifetime) / STEP + 1) * STEP;
    }

    /** Whether an argument is one of these tokens, good or not. */
    static boolean looksLike(Expr arg)
    {
        final Object value = arg.isLiteral() ? arg.getLiteralValue() : null;
        return value instanceof String && ((String) value).startsWith(HEADER);
    }

    /**
     * A token for one call; {@code expires} is in seconds since the epoch. An argument whose value the token is not to
     * cover is given as null.
     */
    static String sign(byte[] key, String function, long expires, List<Expr> args)
    {
        final List<Integer> constants = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            if (args.get(i) != null && args.get(i).isLiteral()) {
                constants.add(i);
            }
        }
        final Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("aud", AUDIENCE);
        claims.put("exp", expires);
        claims.put("fn", function);
        claims.put("pos", constants);
        claims.put("dig", digest(constants, args));
        try {
            final String signed = HEADER + encode(MAPPER.writeValueAsBytes(claims));
            return signed + "." + mac(key, signed);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("fractalsql: a signature could not be written", e);
        }
    }

    /** Null when the token admits this call at this time; otherwise what is wrong with it. */
    static String refusal(byte[] key, String token, String function, List<Expr> args, long now)
    {
        final int last = token.lastIndexOf('.');
        if (!token.startsWith(HEADER) || last < HEADER.length()) {
            return "is not in the accepted form";
        }
        final String signed = token.substring(0, last);
        if (!MessageDigest.isEqual(mac(key, signed).getBytes(StandardCharsets.UTF_8),
                token.substring(last + 1).getBytes(StandardCharsets.UTF_8))) {
            return "does not verify with this node's signing key";
        }
        try {
            final JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(signed.substring(HEADER.length())));
            if (!AUDIENCE.equals(claims.path("aud").asText())) {
                return "was made for another purpose";
            }
            if (!claims.path("exp").canConvertToLong() || now - LEEWAY >= claims.path("exp").asLong()) {
                return "has expired";
            }
            if (!function.equals(claims.path("fn").asText())) {
                return "was made for another function";
            }
            final List<Integer> constants = new ArrayList<>();
            for (JsonNode position : claims.path("pos")) {
                final int i = position.asInt(-1);
                if (i < 0 || i >= args.size() || !args.get(i).isLiteral()) {
                    return "was made for other arguments";
                }
                constants.add(i);
            }
            return digest(constants, args).equals(claims.path("dig").asText()) ? null : "was made for other arguments";
        } catch (IOException | IllegalArgumentException e) {
            return "cannot be read";
        }
    }

    /* Each position and its text are written with their lengths, so no two argument lists share an encoding. */
    private static String digest(List<Integer> positions, List<Expr> args)
    {
        try {
            final MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (int i : positions) {
                final byte[] text = args.get(i).stringify().getBytes(StandardCharsets.UTF_8);
                sha.update(ByteBuffer.allocate(8).putInt(i).putInt(text.length).array());
                sha.update(text);
            }
            return encode(sha.digest());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("fractalsql: SHA-256 is not available", e);
        }
    }

    private static String mac(byte[] key, String text)
    {
        try {
            final Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return encode(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("fractalsql: HMAC-SHA-256 is not available", e);
        }
    }

    private static String encode(byte[] bytes)
    {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
