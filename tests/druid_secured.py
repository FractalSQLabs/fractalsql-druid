#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
"""Who may do what through the extension, on a live cluster with basic security.

usage: druid_secured.py ROUTER_URL BROKER_URL COORDINATOR_URL PATH_TO_MCP_SERVER
Needs FSQL_SECURED_ADMIN_PASSWORD, FSQL_SECURED_SIGNING_KEY (the cluster's druid.fractalsql.sql.signing_key), a
cluster with druid.fractalsql.sql.sign_tasks=true whose daemon points at a provider (the build_test mock is enough).

It makes three users: "nobody" with no roles, an "analyst" who may use the extension and read some datasources, and an
"operator" who may also manage it. Then it checks every endpoint, the guarded functions through SQL, native queries and
the MCP server, that the planner signs the guarded calls of those who hold the permission and what a signature does not
allow, calls for each row of a query, and that the extension's own queries run with the caller's permissions.
"""
import base64
import json
import math
import os
import re
import secrets
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

router, broker, coordinator = [a.rstrip("/") for a in sys.argv[1:4]]
mcp = os.path.abspath(sys.argv[4])
CLOSED = "is not available in queries on a cluster with authorization"
PASSWORDS = {"admin": os.environ["FSQL_SECURED_ADMIN_PASSWORD"]}
failures = []
passed = 0
started = time.time()


def check(name, cond, detail=""):
    global passed
    if cond:
        passed += 1
        print("ok   %4ds  %s" % (time.time() - started, name))
    else:
        print("FAIL %4ds  %s  %s" % (time.time() - started, name, str(detail)[:400]))
        failures.append(name)


def basic(user):
    return "Basic " + base64.b64encode(("%s:%s" % (user, PASSWORDS[user])).encode()).decode()


def http(url, body=None, user=None, method=None, timeout=600):
    headers = {"Content-Type": "application/json"}
    if user:
        headers["Authorization"] = basic(user)
    data = None if body is None else (body if isinstance(body, str) else json.dumps(body)).encode()
    req = urllib.request.Request(url, data=data, headers=headers, method=method or ("GET" if data is None else "POST"))
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()
    except Exception as e:
        return 0, repr(e)


def parsed(text):
    try:
        return json.loads(text)
    except ValueError:
        return {}


def until(fn, seconds):
    end = time.time() + seconds
    while True:
        if fn():
            return True
        if time.time() > end:
            return False
        time.sleep(3)


def ext(path, body=None, user=None, method=None):
    return http(broker + "/fractalsql/" + path, body, user, method)


def sql(query, user):
    return http(router + "/druid/v2/sql", {"query": query}, user)


# -- the users -------------------------------------------------------------------------------------

def admin(path, body=None):
    status, text = http(coordinator + "/druid-ext/basic-security/" + path, body, "admin", "POST")
    if status >= 300 and "already exists" not in text:
        raise SystemExit("could not set up users: %s %s %s" % (path, status, text[:300]))


def permission(kind, name, action):
    return {"resource": {"type": kind, "name": name}, "action": action}


check("the cluster answers its administrator", until(lambda: sql("SELECT 1", "admin")[0] == 200, 240), sql("SELECT 1", "admin"))
use = permission("STATE", "fractalsql", "READ")
roles = {
    "nobody": [],
    "analyst": [use] + [permission("DATASOURCE", "sec_docs|fractalsql_index_catalog|sec_ix_cells", "READ")],
    "operator": [use, permission("CONFIG", "fractalsql", "WRITE"), permission("DATASOURCE", ".*", "READ"),
                 permission("DATASOURCE", ".*", "WRITE")],
}
for user, permissions in roles.items():
    PASSWORDS[user] = secrets.token_hex(12)
    admin("authentication/db/basic/users/" + user)
    admin("authentication/db/basic/users/%s/credentials" % user, {"password": PASSWORDS[user]})
    admin("authorization/db/basic/users/" + user)
    if permissions:
        admin("authorization/db/basic/roles/r_" + user)
        admin("authorization/db/basic/roles/r_%s/permissions" % user, permissions)
        admin("authorization/db/basic/users/%s/roles/r_%s" % (user, user))
check("the users reach every node", until(lambda: sql("SELECT 1", "nobody")[0] == 200
      and ext("health", user="operator")[0] == 200 and ext("health", user="analyst")[0] == 200, 180),
      (sql("SELECT 1", "nobody"), ext("health", user="operator")))


def load(table):
    rows = []
    for i in range(24):
        t = 2 * math.pi * i / 24
        v = [round(math.cos(t), 3), round(math.sin(t), 3)] + [round(0.01 * ((i * 7 + j) % 5), 3) for j in range(6)]
        rows.append("(%d, '%s')" % (i + 1, ",".join(str(x) for x in v)))
    query = ('REPLACE INTO "%s" OVERWRITE ALL SELECT TIMESTAMP \'2026-01-01\' AS "__time", "id", "embedding" '
             'FROM (VALUES %s) AS t("id", "embedding") PARTITIONED BY ALL' % (table, ", ".join(rows)))
    status, text = http(router + "/druid/v2/sql/task", {"query": query, "context": {"waitUntilSegmentsLoad": True}}, "admin")
    task = parsed(text).get("taskId")
    if not task:
        raise SystemExit("could not load %s: %s %s" % (table, status, text[:300]))

    def count():
        status, text = sql('SELECT COUNT(*) AS "n" FROM "%s"' % table, "admin")
        return status == 200 and parsed(text)[:1] == [{"n": 24}]
    check("loaded " + table, until(count, 240), http(coordinator + "/druid/indexer/v1/task/%s/status" % task, user="admin"))


loads = [threading.Thread(target=load, args=(t,)) for t in ("sec_docs", "sec_secret")]
for t in loads:
    t.start()
for t in loads:
    t.join()
QUERY = "[1.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0]"

# -- no login, and a login with no roles -----------------------------------------------------------

check("no login: refused", ext("health")[0] == 401, ext("health"))
endpoints = [("health", None), ("schema-context", None), ("portfolio", {}), ("reason", {"query": "q"}),
             ("review", {"question": "q", "sql": "SELECT 1"}), ("embed", {"text": "t"}),
             ("search/explore", {"datasource": "sec_docs", "vectorColumn": "embedding", "query": QUERY}),
             ("search/telemetry", {"datasource": "sec_docs", "vectorColumn": "embedding", "query": QUERY}),
             ("search/trajectory", {}), ("search/hybrid", {}), ("search/cross-modal", {}), ("boxcount", {}),
             ("index", {"action": "list"}), ("chunk", {"text": "t"}), ("vectorizer", {"action": "list"}),
             ("ledger", {"action": "reset_hard"}), ("text-to-sql", {"question": "q"}), ("agent/regime_triage", {}),
             ("call", {"function": "fractal_lock_destructive", "args": []})]
refused = {path: ext(path, body, "nobody")[0] for path, body in endpoints}
check("no roles: every endpoint refuses", all(s == 403 for s in refused.values()), refused)
for query in ("SELECT FRACTAL_LEDGER_RESET_HARD()", "SELECT FRACTAL_LOCK_DESTRUCTIVE()",
              "SELECT FRACTAL_REASON('hello', '{}')", "SELECT FRACTAL_EMBED('hello')",
              "SELECT FRACTAL_CONFIG_SET('model', 'x', 'stdio')"):
    status, text = sql(query, "nobody")
    check("no roles: %s is forbidden in SQL" % query.split("(")[0][7:], status == 403, (status, text))


def native(expression, user):
    return http(router + "/druid/v2", {
        "queryType": "scan",
        "dataSource": {"type": "inline", "columnNames": ["x"], "columnTypes": ["LONG"], "rows": [[1]]},
        "intervals": {"type": "intervals", "intervals": ["0000-01-01/3000-01-01"]},
        "virtualColumns": [{"type": "expression", "name": "v", "expression": expression, "outputType": "STRING"}],
        "columns": ["v"]}, user)


status, text = native("fractal_edition()", "nobody")
check("no roles: Druid itself lets this user send a native query", status == 200, (status, text))
for expression in ("fractal_ledger_reset_hard()", "fractal_lock_destructive()", "fractal_reason('hello', '{}')"):
    status, text = native(expression, "nobody")
    check("no roles: a native query cannot call " + expression.split("(")[0], status != 200 and CLOSED in text,
          (status, text))

# -- a user of the extension -----------------------------------------------------------------------

check("analyst: reasons", ext("reason", {"query": "say something"}, "analyst")[0] == 200,
      ext("reason", {"query": "say something"}, "analyst"))
status, text = ext("schema-context", user="analyst")
names = [d.get("datasource") for d in parsed(text).get("datasources", [])]
check("analyst: schema context lists only what they may read",
      status == 200 and "sec_docs" in names and "sec_secret" not in names, (status, text))
found = ext("search/telemetry", {"datasource": "sec_docs", "vectorColumn": "embedding", "idColumn": "id",
                                 "query": QUERY, "k": 3}, "analyst")
check("analyst: searches a datasource they may read", found[0] == 200, found)
denied = ext("search/telemetry", {"datasource": "sec_secret", "vectorColumn": "embedding", "idColumn": "id",
                                  "query": QUERY, "k": 3}, "analyst")
check("analyst: cannot search one they may not read", denied[0] != 200 and "403" in denied[1], denied)
changes = [("ledger", {"action": "reset_hard"}), ("ledger", {"action": "flush"}),
           ("index", {"action": "create", "table": "sec_docs", "column": "embedding"}),
           ("vectorizer", {"action": "process_queue"}), ("agent/feedback_audit", {}),
           ("call", {"function": "fractal_lock_destructive", "args": []})]
refused = {"%s %s" % (p, b.get("action", "")): ext(p, b, "analyst")[0] for p, b in changes}
check("analyst: may change nothing", all(s == 403 for s in refused.values()), refused)
status, text = sql("SELECT FRACTAL_LEDGER_RESET_HARD()", "analyst")
check("analyst: SQL that manages is forbidden", status == 403, (status, text))
status, text = ext("call", {"function": "fractal_embed", "args": ["some text"]}, "analyst")
check("analyst: embeds through /call", status == 200 and parsed(text).get("result"), (status, text))

# -- guarded functions in SQL, signed by the planner -----------------------------------------------

def rows(query, user):
    status, text = sql(query, user)
    got = parsed(text)
    return (got if status == 200 and isinstance(got, list) else None), (status, text)


for name, query, good in (
        ("a constant call", "SELECT FRACTAL_REASON('say something', '{}') AS \"a\"",
         lambda r: len(r) == 1 and r[0]["a"]),
        ("table data in a subquery", "SELECT FRACTAL_REASON('summarize', (SELECT ARRAY_TO_STRING(ARRAY_AGG(\"embedding\", 8192), '|') "
         "FROM \"sec_docs\")) AS \"a\"", lambda r: len(r) == 1 and r[0]["a"]),
        ("each row of a scan", "SELECT \"id\", FRACTAL_EMBED(\"embedding\") AS \"e\" FROM \"sec_docs\" LIMIT 3",
         lambda r: len(r) == 3 and all(x["e"] for x in r)),
        ("a nested constant call", "SELECT FRACTAL_VECTOR_DIMS(FRACTAL_EMBED('hello')) AS \"d\"",
         lambda r: r[0]["d"] > 0),
        ("a nested call on a column", "SELECT FRACTAL_VECTOR_DIMS(FRACTAL_EMBED(\"embedding\")) AS \"d\" FROM \"sec_docs\" LIMIT 2",
         lambda r: len(r) == 2 and all(x["d"] > 0 for x in r)),
        ("a filter", "SELECT COUNT(*) AS \"n\" FROM \"sec_docs\" WHERE FRACTAL_VECTOR_DIMS(FRACTAL_EMBED(\"embedding\")) > 0",
         lambda r: r[0]["n"] == 24),
        ("a grouping", "SELECT FRACTAL_VECTOR_DIMS(FRACTAL_EMBED(\"embedding\")) AS \"d\", COUNT(*) AS \"n\" FROM \"sec_docs\" "
         "GROUP BY 1", lambda r: sum(x["n"] for x in r) == 24),
        ("a join", "SELECT FRACTAL_VECTOR_DIMS(FRACTAL_EMBED(b.\"embedding\")) AS \"d\" FROM \"sec_docs\" a "
         "JOIN \"sec_docs\" b ON a.\"id\" = b.\"id\" LIMIT 2", lambda r: len(r) == 2 and all(x["d"] > 0 for x in r)),
        ("a prompt over a column", "SELECT FRACTAL_REASON('classify', \"embedding\") AS \"a\" FROM \"sec_docs\" LIMIT 2",
         lambda r: len(r) == 2 and all(x["a"] for x in r))):
    got, raw = rows(query, "analyst")
    check("signed SQL, analyst: " + name, got is not None and good(got), raw)
for query in ("SELECT FRACTAL_DIVERSIFY_ENABLE()", "SELECT FRACTAL_DIVERSIFY_DISABLE()"):
    status, text = sql(query, "operator")
    check("signed SQL, operator: " + query[7:], status == 200, (status, text))
got, raw = rows("SELECT FRACTAL_CONFIG_SET('reasoning_model', 'signed-model', 'signed') AS \"v\"", "operator")
check("signed SQL, operator: sets a setting", got == [{"v": "ok"}], raw)
got, raw = rows("SELECT FRACTAL_CONFIG_GET('reasoning_model', 'signed') AS \"v\"", "operator")
check("and the setting reads back", got is not None and "signed-model" in str(got), raw)
status, text = sql('SELECT FRACTAL_CONFIG_SET(\'reasoning_model\', "embedding", \'signed\') FROM "sec_docs" LIMIT 1',
                   "operator")
check("a change of state that takes an argument from a column is not signed",
      status != 200 and CLOSED in text and "when all its arguments are constants" in text, (status, text))
status, text = sql("SELECT FRACTAL_DIVERSIFY_ENABLE()", "analyst")
check("signed SQL, analyst: may not change state", status == 403, (status, text))
for query in ("SELECT FRACTAL_LEDGER_RESET_HARD()", "SELECT FRACTAL_LEDGER_COMPACT()", "SELECT FRACTAL_LOCK_DESTRUCTIVE()",
              "SELECT FRACTAL_INDEX_DROP('sec_ix')", "SELECT FRACTAL_STORE_MORPHOLOGY(1, '[1,0]')"):
    status, text = sql(query, "operator")
    check("no signature covers " + query[7:].split("(")[0],
          status != 200 and CLOSED in text and "No signature covers this function" in text, (status, text))

# -- a function for each row of a query, through the endpoint ---------------------------------------

per_row = {"function": "fractal_feedback_report",
           "query": 'SELECT CAST("id" AS BIGINT), \'negative\', 0 FROM "sec_docs" ORDER BY "__time" LIMIT 5'}
status, text = ext("call", per_row, "operator")
check("operator: reports feedback for each row of a query", status == 200 and parsed(text).get("calls") == 5, (status, text))
check("analyst: may not", ext("call", per_row, "analyst")[0] == 403, ext("call", per_row, "analyst"))
status, text = ext("call", dict(per_row, query='SELECT "id" FROM "sec_docs"'), "operator")
check("a query with the wrong columns calls nothing", status == 400 and "takes 3 arguments" in text, (status, text))
status, text = ext("call", dict(per_row, args=[1, "negative", 0]), "operator")
check("one call or a query, not both", status == 400, (status, text))
status, text = ext("call", {"function": "fractal_embed", "query": 'SELECT "embedding" FROM "sec_secret" LIMIT 2'},
                   "analyst")
check("the rows of a query are read with the caller's permissions", status == 400 and "403" in text, (status, text))

status, text = http(router + "/druid/v2/sql/task", {"query":
    'REPLACE INTO "sec_emb" OVERWRITE ALL SELECT TIMESTAMP \'2026-01-01\' AS "__time", "id", '
    'FRACTAL_VECTOR_DIMS(FRACTAL_EMBED("embedding")) AS "dims" FROM "sec_docs" PARTITIONED BY ALL',
    "context": {"waitUntilSegmentsLoad": True}}, "operator")
task = parsed(text).get("taskId")
check("signed SQL: an ingestion that embeds each row is accepted", bool(task), (status, text))


def ingested():
    got, _ = rows('SELECT COUNT(*) AS "n" FROM "sec_emb" WHERE "dims" > 0', "operator")
    return bool(got) and got[0]["n"] == 24


check("signed SQL: and its tasks run the signed call", bool(task) and until(ingested, 240),
      http(coordinator + "/druid/indexer/v1/task/%s/reports" % task, user="admin")[1][-1500:])

# -- what a signature does and does not allow ------------------------------------------------------

HEADER = base64.urlsafe_b64encode(b'{"alg":"HS256","typ":"fsql-sql+jwt"}').decode().rstrip("=")
explain = "EXPLAIN PLAN FOR SELECT FRACTAL_REASON('classify', \"embedding\") AS \"a\" FROM \"sec_docs\" LIMIT 2"
status, text = sql(explain, "nobody")
check("no roles: cannot have a statement planned", status == 403, (status, text))
status, text = sql(explain, "analyst")
check("an explanation holds no signature", status == 200 and "fractal_reason" in text and HEADER not in text, (status, text))

status, text = http(coordinator + "/druid/indexer/v1/task/%s" % task, user="admin")
found = re.search(re.escape(HEADER) + r"\.([A-Za-z0-9_-]+)\.[A-Za-z0-9_-]+", text)
check("a task's payload holds its signed call (the reason signing tasks is a setting)", bool(found), (status, text[:300]))
token = found.group(0) if found else HEADER + ".e30.x"
claims = json.loads(base64.urlsafe_b64decode(found.group(1) + "==")) if found else {}
check("and it expires within the longest lifetime", 0 < claims.get("exp", 0) - time.time() <= 3600 + 30, claims)


def replay(expression):
    return http(router + "/druid/v2", {
        "queryType": "scan",
        "dataSource": {"type": "inline", "columnNames": ["embedding"], "columnTypes": ["STRING"], "rows": [["other data"]]},
        "intervals": {"type": "intervals", "intervals": ["0000-01-01/3000-01-01"]},
        "virtualColumns": [{"type": "expression", "name": "v", "expression": expression, "outputType": "STRING"}],
        "columns": ["v"]}, "nobody")


copied = "fractal_embed(\"embedding\", '%s')" % token
status, text = replay(copied)
check("a copied signed call works for anyone until it expires, with any value in a column argument (documented)",
      status == 200 and bool(parsed(text)[0]["events"][0]["v"]), (status, text))
for name, altered in (("another function", "fractal_reason(\"embedding\", \"embedding\", '%s')" % token),
                      ("a changed signature", copied[:-6] + ("AAAA" if copied[-6:-2] != "AAAA" else "BBBB") + "')"),
                      ("a state change", "fractal_isolate_background(1, '%s')" % token)):
    status, text = replay(altered)
    check("a copied signed call cannot be used for " + name, status != 200 and CLOSED in text, (status, altered[:90], text))
status, text = http(broker + "/status/properties", user="admin")
check("the signing key is not shown with the node's properties",
      status == 200 and os.environ["FSQL_SECURED_SIGNING_KEY"] not in text, status)

# -- a manager, and the writes the extension makes for them ----------------------------------------

made = ext("index", {"action": "create", "table": "sec_docs", "column": "embedding",
                     "options": {"name": "sec_ix", "index_table": "sec_ix_cells", "id_col": "id",
                                 "vector_format": "INT8", "nlist": 4, "seed": 7}}, "operator")
check("operator: builds an index (the writes run with their login)",
      made[0] == 200 and parsed(made[1]).get("state") == "ready", made)
searched = ext("index", {"action": "search", "table": "sec_docs", "column": "embedding", "query": QUERY, "k": 3,
                         "options": {"nprobe": 2}}, "analyst")
check("analyst: searches through that index", searched[0] == 200, searched)
for function, args in (("fractal_diversify_enable", []), ("fractal_diversify_disable", []),
                       ("fractal_config_set", ["reasoning_model", "another-model", "secured"]),
                       ("fractal_lock_destructive", [])):
    status, text = ext("call", {"function": function, "args": args}, "operator")
    check("operator: calls " + function, status == 200 and "result" in parsed(text), (status, text))
    if function == "fractal_config_set":
        got, raw = rows("SELECT FRACTAL_CONFIG_GET('reasoning_model', 'secured') AS \"v\"", "operator")
        check("and the setting was changed", got is not None and "another-model" in str(got), raw)

# -- the MCP server --------------------------------------------------------------------------------

def mcp_calls(user, calls):
    env = dict(os.environ, DRUID_URL=router, DRUID_FRACTALSQL_URL=broker, DRUID_USER=user, DRUID_PASSWORD=PASSWORDS[user])
    lines = [{"jsonrpc": "2.0", "id": 0, "method": "initialize",
              "params": {"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "t", "version": "1"}}},
             {"jsonrpc": "2.0", "method": "notifications/initialized"}]
    for n, (name, args) in enumerate(calls, 1):
        lines.append({"jsonrpc": "2.0", "id": n, "method": "tools/call", "params": {"name": name, "arguments": args}})
    p = subprocess.run([mcp], input="".join(json.dumps(x) + "\n" for x in lines), env=env, capture_output=True,
                       text=True, timeout=180)
    replies = {r.get("id"): r for r in (parsed(x) for x in p.stdout.splitlines()) if r}
    out = []
    for n, (name, args) in enumerate(calls, 1):
        result = replies.get(n, {}).get("result", {})
        out.append((bool(result) and not result.get("isError"), json.dumps(replies.get(n))))
    return out


calls = [("fractal_diversify_enable", {}), ("fractal_embed", {"input": "some text"}), ("fractal_diversify_disable", {})]
for (name, _), (ok, text) in zip(calls, mcp_calls("operator", calls)):
    check("MCP as operator: " + name, ok, text)
answers = mcp_calls("analyst", calls)
check("MCP as analyst: may not manage",
      not answers[0][0] and ("403" in answers[0][1] or "nauthorized" in answers[0][1]), answers[0][1])
check("MCP as analyst: may embed", answers[1][0], answers[1][1])

print("secured cluster: %d checks passed, %d failed" % (passed, len(failures)))
sys.exit(1 if failures else 0)
