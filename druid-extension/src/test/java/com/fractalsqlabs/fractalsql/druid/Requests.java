/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import org.apache.druid.server.security.Access;
import org.apache.druid.server.security.AuthConfig;
import org.apache.druid.server.security.AuthenticationResult;
import org.apache.druid.server.security.Authorizer;
import org.apache.druid.server.security.AuthorizerMapper;

import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Requests as Druid hands them to a resource, for users who hold what the test says they hold. */
final class Requests
{
    private static final String AUTHORIZER = "test";

    private Requests() {}

    /** A request by a user holding these permissions, sending these headers. */
    static HttpServletRequest from(Set<FractalSqlAccess.Need> holds, Map<String, String> headers)
    {
        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(AuthConfig.DRUID_AUTHENTICATION_RESULT,
                new AuthenticationResult("user", AUTHORIZER, "test", Map.of("holds", holds)));
        return (HttpServletRequest) Proxy.newProxyInstance(Requests.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getAttribute":
                            return attributes.get(args[0]);
                        case "setAttribute":
                            attributes.put((String) args[0], args[1]);
                            return null;
                        case "getHeader":
                            return headers.get(args[0]);
                        case "getRequestURI":
                            return "/druid/ext/fractalsql";
                        case "getMethod":
                            return "POST";
                        default:
                            return null;
                    }
                });
    }

    /** A request by a user who holds everything. */
    static HttpServletRequest allowed()
    {
        return from(Set.of(FractalSqlAccess.Need.values()), Map.of());
    }

    /** An authorizer that grants exactly what the request's user holds on the extension's resource. */
    static AuthorizerMapper authorizers()
    {
        final Authorizer authorizer = (who, resource, action) -> {
            for (Object need : (Set<?>) who.getContext().get("holds")) {
                final FractalSqlAccess.Need held = (FractalSqlAccess.Need) need;
                if (held.permission().getResource().equals(resource) && held.permission().getAction() == action) {
                    return Access.OK;
                }
            }
            return Access.DENIED;
        };
        return new AuthorizerMapper(Map.of(AUTHORIZER, authorizer));
    }
}
