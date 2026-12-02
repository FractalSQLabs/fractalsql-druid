/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.druid;

import javax.ws.rs.core.Response;

/** The resource as a caller who is allowed everything sees it. */
final class AllowedResource
{
    private final FractalSqlResource resource;

    AllowedResource(FractalSqlService service, FractalSqlAgents agents, ReasoningBridge reasoning,
            FractalSqlVectorizer vectorizer, FractalSqlIndex index, FractalSqlEnterprise enterprise,
            FractalSqlSessions sessions)
    {
        resource = new FractalSqlResource(service, agents, reasoning, vectorizer, index, enterprise, sessions,
                null, null, Requests.authorizers());
    }

    Response portfolio(String body)
    {
        return resource.portfolio(Requests.allowed(), body);
    }

    Response health()
    {
        return resource.health(Requests.allowed());
    }

    Response reason(String body)
    {
        return resource.reason(Requests.allowed(), body);
    }

    Response review(String body)
    {
        return resource.review(Requests.allowed(), body);
    }

    Response embed(String body)
    {
        return resource.embed(Requests.allowed(), body);
    }

    Response schemaContext(String datasource)
    {
        return resource.schemaContext(Requests.allowed(), datasource);
    }

    Response searchExplore(String body)
    {
        return resource.searchExplore(Requests.allowed(), body);
    }

    Response searchTelemetry(String body)
    {
        return resource.searchTelemetry(Requests.allowed(), body);
    }

    Response index(String body)
    {
        return resource.index(Requests.allowed(), body);
    }

    Response chunk(String body)
    {
        return resource.chunk(Requests.allowed(), body);
    }

    Response vectorizer(String body)
    {
        return resource.vectorizer(Requests.allowed(), body);
    }

    Response ledger(String body)
    {
        return resource.ledger(Requests.allowed(), body);
    }

    Response textToSql(String body)
    {
        return resource.textToSql(Requests.allowed(), body);
    }

    Response agent(String name, String body)
    {
        return resource.agent(Requests.allowed(), name, body);
    }

    Response searchTrajectory(String body)
    {
        return resource.searchTrajectory(Requests.allowed(), body);
    }

    Response searchHybrid(String body)
    {
        return resource.searchHybrid(Requests.allowed(), body);
    }

    Response searchCrossModal(String body)
    {
        return resource.searchCrossModal(Requests.allowed(), body);
    }

    Response boxcount(String body)
    {
        return resource.boxcount(Requests.allowed(), body);
    }

    Response call(String body)
    {
        return resource.call(Requests.allowed(), body);
    }
}
