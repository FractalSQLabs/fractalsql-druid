# Security audit: FractalSQL for Apache Druid (Java)

Audit date: 2026-11-28
Scope: the first-party Java in `druid-extension/`, `service/` and `mcp/`.
Replaces the 2026-11-16 audit of the former C and C++ code, kept as `notes/SECURITY_AUDIT-2026-11-16-c.md`.

Findings describe the code as it was when audited; file and line numbers refer to that state. All twelve are fixed:
nine the same day, and findings 5, 11 and 12 once a limit had been chosen for each. A re-check on 2026-11-29 found the
fixes for findings 3 and 6 incomplete and completed them. Section 7 says how the fixes were checked, and sections 3
and 8 what they do not cover.

## 1. Inventory

| Tree | Language | Files | Lines | Build |
|---|---|---|---|---|
| `druid-extension/src/main/java` | Java 17 | 183 | 17,314 | Maven |
| `service/jvm/src/main/java` | Java 17 | about 40 | about 8,500 | `service/Makefile` |
| `service/cli/src` | Java 17 | 1 | 754 | `service/Makefile` |
| `mcp/src/main/java` | Java 17 | 16 | 5,929 | `mcp/Makefile` |

Excluded: the prebuilt jars in `include/common/` (vendored; read only to confirm limits that first-party code relies on),
`mcp/deprecated-cpp/`, and the test code. There is no first-party native code in the shipped product; the two C files
(`mcp/tests/syscall_fault.c`, `service/tests/fsync_count.c`) are test tools.

Dependencies: the extension declares Druid as `provided`, JUnit as `test`, and the vendored engine jar. The daemon and
MCP server use the JDK alone.

## 2. Trust boundaries

| Entry point | Who can reach it | What guards it |
|---|---|---|
| `/fractalsql/*` endpoints | Druid users | `STATE READ` or `CONFIG WRITE` on resource `fractalsql` |
| SQL functions and native expressions | Druid users who can query | planning permission; guarded functions closed to queries on clusters with authorization |
| Model output used as SQL | whoever can influence a prompt: a question, a column name, stored data | statement check in the daemon, then `EXPLAIN` |
| Daemon Unix socket | local users | peer uid allow-list, then HMAC-SHA256 on every frame |
| MCP over HTTP(S) | network clients | origin check, bearer token, tool allow-list |
| MCP over stdio | the process that started it | none, by design |
| Daemon and MCP configuration, jars, ledger files | the operator | file permissions, Ed25519 jar signatures |

Not found: Java deserialization, polymorphic JSON typing, XML parsing, execution of input (the one `ProcessBuilder`
call passes a fixed program and a single data argument), weak hashes or non-random secrets in a security role.

## 3. Findings

| # | Severity | Finding | Status |
|---|---|---|---|
| 1 | High | Generated SQL gets past the statement check | Fixed |
| 2 | High | Planning or explaining a statement runs its constant function calls | Fixed |
| 3 | High | Unauthenticated clients can hold every MCP connection | Fixed |
| 4 | Medium | One MCP client can cancel another's call | Fixed |
| 5 | Medium | A search reads a whole datasource into the broker's memory | Fixed |
| 6 | Medium | MCP resources ignore a credential's tool allow-list | Fixed |
| 7 | Low | Unescaped names in one agent query | Fixed |
| 8 | Low | A long `meta_filter` overflows the stack | Fixed |
| 9 | Low | Two searches can share one cache key | Fixed |
| 10 | Low | A ledger record that cannot be read passes its check | Fixed |
| 11 | Low | The operator's search budget does not reach `/search/explore` | Fixed |
| 12 | Low | The feedback list grows without limit | Fixed |

---

### 1. Generated SQL gets past the statement check

- **Where:** `service/jvm/src/main/java/com/fractalsqlabs/fractalsql/daemon/SqlGate.java:23` and `:333`, Java
- **Severity:** High. CWE-184 (incomplete list of disallowed inputs)
- **Defect:** the check reads SQL with its own scanner and matches function names against a deny list, so it misses
  names Druid decodes and functions nobody listed.

```java
private static final String[] DENIED = {
    "fractal_audit_log", "fractal_ledger_", "fractal_lock_destructive",
    "fractal_store_", "fractal_diversify_", "fractal_feedback_report",
    "fractal_isolate_background", "fractal_sql_agent", "fractal_agent_",
    "fractal_vectorizer_", "fractal_daemon_config_set",
    "extern",
};
```

- **Reachability:** `POST /fractalsql/text-to-sql`, the `sql_agent` and `data_analyst` agents, and the MCP tools over
  them. Chain: `FractalSqlResource` / `FractalSqlAgents*` → `ReasoningBridge.statementRefusal` → daemon
  `fractal_t2s_check_allowlist` → `SqlGate.refusal`.
- **Failure:** the gate allows `SELECT U&"fractal\005Fledger_reset_hard"()`, which Druid resolves to
  `fractal_ledger_reset_hard`. It also allows `SELECT fractal_index_drop('ix')`, `fractal_index_create`,
  `fractal_index_rebuild`, `fractal_config_set` and `fractal_config_reset` in plain spelling.
- **Fix:** read the statement with Druid's own parser (`DruidSqlParser`) and refuse every function that needs
  `CONFIG WRITE`; complete the daemon's list and refuse `U&` identifiers as a second layer.
- **Confidence:** Confirmed. The gate's verdicts were reproduced from the class itself, and a live Druid 38 cluster
  resolved a `U&` function name.
- **Applied:** a statement must pass both the daemon's check and a check made with Druid's parser. Of 34 hostile
  spellings and placements put to the two checks, all were refused. One, the JDBC escape `{fn name(...)}`, was caught
  by the daemon alone; the parser check now catches it too.

### 2. Planning or explaining a statement runs its constant function calls

- **Where:** `druid-extension/src/main/java/com/fractalsqlabs/fractalsql/druid/FractalExprMacro.java:110`; reached at
  `FractalSqlResource.java:774`, `FractalSqlAgents.java:978`, `FractalSqlAgents3.java:342`, Java
- **Severity:** High. CWE-696 (incorrect behavior order)
- **Defect:** Druid's `Parser.flatten` evaluates any extension function whose arguments are all constants, including
  one with none, and state-changing functions were registered as such functions.

```java
return create(s, args);                                  // an ExprMacroFunctionExpr: Druid may evaluate it at once
...
service.query("EXPLAIN PLAN FOR " + druidSql);           // "validate without running"
```

- **Reachability:** any SQL or native query holding such a call; in particular the "validate only" step of
  text-to-SQL and the SQL agents. The MCP tool `fractal_text_to_sql` is not marked destructive, so read-only mode
  allows it.
- **Failure:** `EXPLAIN PLAN FOR SELECT fractal_index_drop('x')` drops the index. With finding 1, a model answer steered
  by a hostile prompt, column name or stored text changes state although nothing was meant to run. It also calls the
  model provider for a constant `fractal_reason` that is only being explained. On a cluster with authorization the
  guarded functions refused to run, so this needs a cluster without it.
- **Fix:** give Druid guarded functions as a plain `Expr` that it does not fold, and mark their SQL operators
  non-deterministic so the planner does not reduce them.
- **Confidence:** Confirmed live that `EXPLAIN` ran the call (`fractal_index_drop` answered "no index named ..." for
  a name that does not exist; run against a prototype build that permits the call on a secured cluster). The folding
  condition was read in Druid's bytecode. The whole chain was not run with a scripted model.

### 3. Unauthenticated clients can hold every MCP connection

- **Where:** `mcp/src/main/java/com/fractalsqlabs/fractalsql/mcp/HttpTransport.java:343`, `:451`, `:597`, Java
- **Severity:** High where the HTTP transport is reachable from a network (it listens on loopback by default).
  CWE-400
- **Defect:** the whole body, up to 32 MiB, is read before the bearer token is looked at, with no limit on the time it
  may take.

```java
final Request request = read(socket.getInputStream());   // reads the whole body
if (request != null) {
    handle(out, request);                                // the token is checked in here
}
...
while (body.size() < length) {
    n = in.read(buffer, 0, ...);                         // only the 65 s idle timeout applies
```

- **Reachability:** any peer that can open a TCP connection.
- **Failure:** one connection per slot (`FSQL_MCP_MAX_CONNECTIONS`, 256), a `Content-Length` header, then one byte
  every minute: every other client, health probes included, gets `503`. Many large bodies sent quickly can also
  exhaust the 1 GiB heap.
- **Fix:** decide from the headers whether the caller will be served, answer a refusal without reading the body, and
  give each request a deadline.
- **Confidence:** Confirmed: with two slots and no token, health probes were refused for the whole 180 s of the test.
  The heap exhaustion is Plausible (assumes many concurrent large bodies).
- **Applied:** a request without an accepted token or origin is refused from its headers; headers and body have
  deadlines. The first fix held over plain HTTP only: a TLS read can take many reads of the socket, each within the
  socket's timeout, so over `--https` two peers sending a byte every 20 s kept both slots for the whole 110 s of a test.
  A timer now closes a connection whose handshake, headers, body or final drain overruns.

### 4. One MCP client can cancel another's call

- **Where:** `mcp/src/main/java/com/fractalsqlabs/fractalsql/mcp/Server.java:129`, `:281`, `:333`, Java
- **Severity:** Medium. CWE-639
- **Defect:** requests in flight are keyed by the client-chosen request id alone.

```java
cancel(Json.dump(((Json.Obj) request.get("params")).get("requestId")));
...
inFlight.put(requestId, clientKey);
```

- **Reachability:** any admitted HTTP client sending `notifications/cancelled`.
- **Failure:** client B cancels id `7`; client A's call with id `7` does its work, then reports "cancelled" and drops
  the result. Ids are usually small integers, and two honest clients also overwrite each other's entry.
- **Fix:** key by client and request id.
- **Confidence:** Confirmed by reading the code.

### 5. A search reads a whole datasource into the broker's memory

- **Where:** `druid-extension/src/main/java/com/fractalsqlabs/fractalsql/druid/FractalSqlService.java:257` and `:616`,
  Java
- **Severity:** Medium. CWE-770
- **Defect:** the corpus query has no row limit, and its answer is read in full before being parsed into a second and
  third copy.

```java
final StringBuilder sql = new StringBuilder("SELECT ");
...
final List<Map<String, Object>> rows = query(sql.toString());
...
new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
```

- **Reachability:** search endpoints and several agents, with `STATE READ` and read access to the datasource.
- **Failure:** a search over a large datasource exhausts the broker's heap, affecting every query on that node.
- **Fix:** a configurable ceiling on rows (with a clear refusal naming the index as the alternative), and a streaming
  read.
- **Confidence:** Plausible: assumes a datasource large enough relative to the broker's heap.
- **Applied:** rows are now read one at a time. A search is refused past
  `druid.fractalsql.search.max_rows` (1,000,000). Because rows differ greatly in size, everything the requests in
  progress hold is also counted in bytes against `druid.fractalsql.read.max_bytes` (an eighth of the heap). Index
  builds and refreshes read the source into a temporary file, limited by `index.max_spool_bytes`, and work a batch at a
  time; vectorizers keep only the batch they embed; statements the model wrote are cut at `agent.max_result_rows`.
  The byte count measures rows as Druid sends them, not the working memory of a search, which is a few times that.

### 6. MCP resources ignore a credential's tool allow-list

- **Where:** `mcp/src/main/java/com/fractalsqlabs/fractalsql/mcp/Server.java:172`, Java
- **Severity:** Medium. CWE-863
- **Defect:** `tools/call` checks the allow-list; `resources/read` does not.

```java
case "resources/read":
    result = Catalog.readResource(text(object(params), "uri"), db);
```

- **Reachability:** any admitted client.
- **Failure:** a credential limited to one tool reads the schema inventory, the configuration and ledger verification.
- **Fix:** require the tool that reads the same data.
- **Confidence:** Confirmed by reading the code.
- **Applied:** each resource that reads the cluster requires its tool. The first fix missed
  `fractalsql://vectorizer/status`, which a credential without `fractal_vectorizer_status` could still read (reproduced);
  it is now covered, and the test reads every listed resource.

### 7. Unescaped names in one agent query

- **Where:** `druid-extension/src/main/java/com/fractalsqlabs/fractalsql/druid/FractalSqlAgents.java:1360`-`1368`, Java
- **Severity:** Low. CWE-89
- **Defect:** the entity name is escaped; the table and column are not.

```java
+ "FROM (SELECT \"" + entity + "\", CAST(\"" + column + "\" AS DOUBLE) AS \"v\" "
+ "FROM \"" + table + "\") s "
```

- **Reachability:** `POST /fractalsql/agent/allocate` with `table` and `column`.
- **Failure:** a name containing a quote changes the query. It runs with the caller's own credentials, so it gains
  nothing the caller lacks; it matters where an application passes its end user's text into these arguments.
- **Fix:** `quoteIdent` for all three.
- **Confidence:** Confirmed by reading the code.

### 8. A long `meta_filter` overflows the stack

- **Where:** `druid-extension/src/main/java/com/fractalsqlabs/fractalsql/druid/FractalSqlAgents.java:1094`, Java
- **Severity:** Low. CWE-674
- **Defect:** Java's regular expression engine recurses once per character through `(?:[^']|'')*`.
- **Reachability:** the RAG and search agents' `meta_filter` argument.
- **Failure:** a value of 20,000 characters raises `StackOverflowError`.
- **Fix:** bound the length before matching.
- **Confidence:** Confirmed with the pattern in isolation.

### 9. Two searches can share one cache key

- **Where:** `druid-extension/src/main/java/com/fractalsqlabs/fractalsql/druid/FractalSearchAggregatorFactory.java:272`,
  Java
- **Severity:** Low. CWE-345
- **Defect:** the query vector enters Druid's cache key as `Arrays.hashCode`, which is easy to collide.

```java
return (name + "|" + columnName + "|" + Arrays.hashCode(refinedQuery))
        .getBytes(StandardCharsets.UTF_8);
```

- **Reachability:** the search aggregate, with result or segment caching on.
- **Failure:** `[1.0, 2.0]` and `[1.0000000000000002, 2.0000009536743026]` hash alike; one search is answered with the
  other's cached distance.
- **Fix:** put the whole vector in the key.
- **Confidence:** Confirmed for the collision; the cache hit assumes caching is enabled.

### 10. A ledger record that cannot be read passes its check

- **Where:** `service/jvm/src/main/java/com/fractalsqlabs/fractalsql/daemon/LedgerFile.java:758`, Java
- **Severity:** Low. CWE-636
- **Defect:** the check before a load answers "sound" on any I/O error.

```java
} catch (IOException e) {
    return true;
}
```

- **Reachability:** `fractal_ledger_load`.
- **Failure:** a read that fails during the check and succeeds during the load applies an unverified record.
- **Fix:** only a missing file passes.
- **Confidence:** Plausible: assumes a transient read error.

### 11. The operator's search budget does not reach `/search/explore`

- **Where:** `druid-extension/src/main/java/com/fractalsqlabs/fractalsql/druid/FractalSqlResource.java:369`, Java
- **Severity:** Low. CWE-770
- **Defect:** the caller's `params` are used as the search budget; the `search.*` settings, documented as the operator's,
  apply to the SQL aggregate only.

```java
params = "{\"walk\":0,\"return_population\":true,\"bound_clipping\":true" + params + "}";
```

- **Reachability:** the endpoint, with `STATE READ`. Some agents also take population and iteration counts.
- **Failure:** a caller spends far more CPU than the operator configured. The engine's own limits (iterations,
  population, diffusion and a total work ceiling of 2^31 by default) bound one request.
- **Fix:** clamp the caller's values to the operator's.
- **Confidence:** Confirmed by reading the code and the engine's checks.
- **Applied:** the caller's `iterations`, `population_size` and `diffusion_factor`, under either
  spelling, are held to the operator's; the document is parsed and written again so the engine reads what was checked.
  The agents and SQL functions that take their own counts are still bounded only by fixed limits.

### 12. The feedback list grows without limit

- **Where:** `druid-extension/src/main/java/com/fractalsqlabs/fractalsql/druid/FractalSqlSessions.java:158`, Java
- **Severity:** Low. CWE-770
- **Defect:** every report is appended and nothing removes it.

```java
synchronized (feedback) {
    feedback.add(one);
}
```

- **Reachability:** `fractal_feedback_report`: anyone on a cluster without authorization, `CONFIG WRITE` otherwise.
- **Failure:** reporting once per row of a large scan grows the heap until restart.
- **Fix:** keep a bounded number of recent reports.
- **Confidence:** Confirmed by reading the code.
- **Applied:** the latest 10,000 reports are kept, with their per-document entries,
  and the latest 10,000 results set aside by `fractal_isolate_background`.

## 4. Checked and found sound

- Daemon: peer uid and HMAC checked before a request runs, constant-time comparison, keys of at least 128 bits, socket
  narrowed before it is reachable, memory rationed for large unauthenticated payloads, handles owned by their
  connection, replayed replies scoped to user and function, session overrides limited to non-sensitive settings.
- Plugin and licensed library jars: signature verified on the bytes that are loaded.
- MCP: constant-time token comparison, TLS 1.2 or later with host name checking unless the operator disables it,
  response size cap, context cap on both protocol eras, origin check, repeated-header refusal, cached readiness probe.
- Extension: every endpoint checks a permission; internal queries carry the caller's credentials; index and vectorizer
  names are validated as identifiers.

Items from the 2026-11-16 audit whose logic could carry into Java (daemon replies replayed across users, MCP context
cap, cancel growth, origin and header handling, response cap, key length, session ids, secret redaction, socket
permissions, readiness probe) were rechecked and hold, apart from the cancel scoping in finding 4.

## 5. Recurring patterns

1. **A second reader of someone else's language.** A hand-written SQL scanner guarded Druid's parser (finding 1). Use
   the parser that will run the text.
2. **Assumptions inherited from the host.** Expression functions are assumed pure (finding 2). Check what the host does
   with anything registered with it.
3. **Lists that must be kept in step.** A new state-changing function has to be added to `FractalSqlAccess` and to the
   daemon's list. `tests/check_function_lists.py` (gate 32) compares them, and fails when a function the daemon's
   registry marks stateful needs no permission. A function that exists only in the extension is not in that registry
   and still relies on review.
4. **Limits chosen by the caller or by nobody** (findings 5, 11, 12). A new store or read needs its limit when it is written.
5. **SQL built by concatenation** (finding 7). Route every name through `quoteIdent`.

## 6. Build hardening and tooling

C hardening flags do not apply: the product is Java.

- The daemon and MCP server compile with `-Xlint:all -Werror`. The extension compiles with `-Xlint:-options` only;
  adding `-Xlint:all -Werror` there is the one missing flag.
- Static analysis runs over the extension only, and only on request (`--gate 43`). Extending it to the daemon and MCP
  server and running it in CI would close the gap.

| Tool | Result |
|---|---|
| SpotBugs 4.8.6 with find-sec-bugs 1.13.0, extension | Two findings beyond the accepted list, both from code added earlier the same day: an overly broad `catch` (narrowed) and a stored reference to an injected singleton (accepted, as the same pattern is for other classes) |
| The same, over the daemon, `fsqlctl` and the MCP server | 21 findings, none a defect: regular expressions applied to internal or operator text or without ambiguous repetition, a fixed `logger` command, the plain HTTP transport and the opt-in unchecked TLS client, which are deliberate |
| OWASP dependency-check, Semgrep | Not available. No third-party runtime dependency ships with the daemon or MCP server; Druid is provided by the operator |

## 7. How the fixes were checked

| Check | Result |
|---|---|
| Extension unit tests, Druid 38 and 37 | 175 passed on each, including `AuditRegressionTest` |
| Daemon, MCP and documentation checks without a cluster | Passed. The new tests in `mcp_audit_access.py` and `mcp_https_server.py` fail against the unfixed server and pass against the fixed one |
| Live cluster with basic security, Druid 38 | Passed: who may use each endpoint and guarded function, signed calls, and the extension's own queries |
| Live cluster without authentication, Druid 38, scripted model | Passed: the search row limit and the index it points to; one model call per query for a constant argument and one per row for a computed one; no model call under `EXPLAIN`; `NULL` taking the documented defaults; `druid.fractalsql.auto_execute = off` refusing a request to run |

Not run: coverage, fuzzing, a live Druid 37 cluster, and macOS or Windows.

Behavior that changed: a guarded function runs when a query runs, not while it is planned, so `EXPLAIN` shows the call
instead of its result; a model call whose arguments are all constants is made once per server for a query; a function
argument that is a cast or an arithmetic expression is converted as Druid converts it (earlier builds failed on it); the
SQL agents refuse `U&` identifiers and `SET` statements; `meta_filter` is limited to 2048 characters; MCP request bodies
must arrive within 120 seconds.

## 8. Not covered

- Signed calls (`druid.fractalsql.sql.signing_key`, off by default) were added after this audit and have tests, but no
  separate audit pass. A signature is a bearer token: whoever obtains a signed query can send it again until it
  expires. [Signed calls](docs/druid-integration.md#signed-calls-guarded-functions-in-sql) sets out what that allows.
- Under the default `druid.fractalsql.auto_execute = on`, generated SQL may call `fractal_reason` and `fractal_embed`,
  which change nothing but spend the model provider's budget: up to once per row for a call that reads a column, once per
  server for a call with constant arguments. With signed calls on, this applies on a cluster with authorization too, for
  a caller who holds the permission. `strict` refuses such a statement and `off` runs no generated statement.
- The extension compiles without `-Xlint:all -Werror` (31 warnings, mostly deprecations in Druid's interfaces), and
  static analysis covers the extension only.
