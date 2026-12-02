/*
 * SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The bearer credentials of the HTTP transport: one shared token, a token file, and per-client policies. */
final class Tokens {

    static final class Credential {
        boolean ok;
        String client = "";
        Set<String> allow;
    }

    private static final class Policy {
        String name = "";
        String sha256;
        boolean allTools;
        final Set<String> tools = new TreeSet<>();
        long expiresAt;
    }

    private static final Pattern EXPIRY = Pattern.compile("\\s*([+-]?\\d{1,9})-\\s*([+-]?\\d{1,9})-\\s*([+-]?\\d{1,9})"
            + "(?:T\\s*([+-]?\\d{1,9})(?::\\s*([+-]?\\d{1,9})(?::\\s*([+-]?\\d{1,9}))?)?)?.*", Pattern.DOTALL);

    private final String fixedToken;
    private final String tokenFile;
    private final String policyFile;
    private String token = "";
    private FileTime seen;
    private List<Policy> policies = new ArrayList<>();
    private String policyError = "";
    private boolean policyLoaded;
    private boolean reloadAsked;

    Tokens(String fixedToken, String tokenFile, String policyFile)
    {
        this.fixedToken = fixedToken;
        this.tokenFile = tokenFile;
        this.policyFile = policyFile;
        reload(true);
    }

    synchronized void askReload()
    {
        reloadAsked = true;
    }

    synchronized String policyError()
    {
        return policyError;
    }

    synchronized Credential check(String presented)
    {
        if (reloadAsked) {
            reloadAsked = false;
            reload(true);
        }
        if (!tokenFile.isEmpty()) {
            reload(false);
        }
        final Credential out = new Credential();
        if (presented.isEmpty()) {
            return out;
        }
        final String hex = Support.sha256Hex(presented);
        if (!token.isEmpty() && same(presented, token)) {
            out.ok = true;
            out.client = "token:" + hex.substring(0, 8);
            return out;
        }
        for (Policy p : policies) {
            if (!same(p.sha256, hex)) {
                continue;
            }
            if (p.expiresAt != 0 && Instant.now().getEpochSecond() >= p.expiresAt) {
                continue;
            }
            out.ok = true;
            out.client = p.name.isEmpty() ? "client:" + hex.substring(0, 8) : p.name;
            out.allow = p.allTools ? null : new TreeSet<>(p.tools);
        }
        return out;
    }

    private static boolean same(String a, String b)
    {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static long expiry(String text)
    {
        final Matcher m = EXPIRY.matcher(text);
        if (text.length() < 10 || !m.matches()) {
            return 0;
        }
        final long[] v = new long[6];
        for (int i = 0; i < 6; i++) {
            v[i] = m.group(i + 1) == null ? 0 : Long.parseLong(m.group(i + 1));
        }
        if (v[0] < 1970 || v[1] < 1 || v[1] > 12 || v[2] < 1 || v[2] > 31) {
            return 0;
        }
        // Days and times past their range carry over, as the system's calendar conversion does.
        return LocalDate.of((int) v[0], (int) v[1], 1).plusDays(v[2] - 1).atStartOfDay()
                .plusHours(v[3]).plusMinutes(v[4]).plusSeconds(v[5]).toEpochSecond(ZoneOffset.UTC);
    }

    private static String needString(Object v, String what)
    {
        if (!(v instanceof String)) {
            throw new IllegalArgumentException(what + " must be a string");
        }
        return (String) v;
    }

    private void loadPolicies()
    {
        if (policyFile.isEmpty()) {
            return;
        }
        final byte[] text;
        try {
            text = Files.readAllBytes(Path.of(policyFile));
        } catch (IOException | RuntimeException e) {
            policyError = "cannot read " + policyFile;
            return;
        }
        final List<Policy> next = new ArrayList<>();
        try {
            final Object doc = Json.nestsTooDeep(new String(text, StandardCharsets.ISO_8859_1)) ? null : Json.parse(text);
            if (!(doc instanceof Json.Obj) || !(((Json.Obj) doc).get("tokens") instanceof Json.Arr)) {
                throw new IllegalArgumentException("expected {\"tokens\":[...]}");
            }
            for (Object entry : (Json.Arr) ((Json.Obj) doc).get("tokens")) {
                if (!(entry instanceof Json.Obj)) {
                    throw new IllegalArgumentException("each token must be an object");
                }
                final Json.Obj t = (Json.Obj) entry;
                final Policy p = new Policy();
                if (t.get("name") instanceof String) {
                    p.name = (String) t.get("name");
                }
                p.sha256 = needString(t.get("sha256"), "sha256");
                if (p.sha256.length() != 64) {
                    throw new IllegalArgumentException("sha256 must be 64 hex digits");
                }
                p.sha256 = p.sha256.toLowerCase(Locale.ROOT);
                final Object tools = t.get("tools");
                if ("*".equals(tools)) {
                    p.allTools = true;
                } else if (tools instanceof Json.Arr) {
                    for (Object n : (Json.Arr) tools) {
                        p.tools.add(needString(n, "a tool name"));
                    }
                } else {
                    throw new IllegalArgumentException("tools must be \"*\" or an array of tool names");
                }
                if (t.get("expires") instanceof String) {
                    p.expiresAt = expiry((String) t.get("expires"));
                    if (p.expiresAt == 0) {
                        throw new IllegalArgumentException(
                                "expires must be an ISO-8601 date/time (YYYY-MM-DD or YYYY-MM-DDTHH:MM:SSZ)");
                    }
                }
                next.add(p);
            }
        } catch (RuntimeException e) {
            policyError = "FSQL_MCP_TOKEN_POLICY_FILE is not valid: " + e.getMessage();
            return;
        }
        policies = next;
        policyError = "";
    }

    /* A token file is read again when it changes; a reload that finds nothing usable keeps the token in force. */
    private void reload(boolean force)
    {
        if (!tokenFile.isEmpty()) {
            try {
                final Path path = Path.of(tokenFile);
                final FileTime modified = Files.getLastModifiedTime(path);
                if (force || !modified.equals(seen)) {
                    final String text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
                    final int newline = text.indexOf('\n');
                    final String first = (newline < 0 ? text : text.substring(0, newline)).replaceAll("[\r\n]+$", "");
                    if (!first.isEmpty()) {
                        token = first;
                        seen = modified;
                    }
                } else {
                    return;
                }
            } catch (IOException | RuntimeException e) {
                // unreadable for the moment
            }
        } else {
            token = fixedToken;
        }
        if (force || !policyLoaded) {
            loadPolicies();
            policyLoaded = true;
        }
    }
}
