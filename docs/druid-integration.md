<p align="center">
  <img src="../FractalSQLforDruid.jpg" alt="FractalSQL for Apache Druid" width="720">
</p>

# Druid integration: design and limits

How FractalSQL fits into Apache Druid, which parts are SQL expressions and
which are service calls, and the Druid constraints behind those choices.

---

## 1. What is in the box

| Piece | What it is | Where |
| --- | --- | --- |
| Extension JAR (Maven, Java 17 bytecode) | Registers the `fractal_*` functions and the extension's HTTP endpoints in Druid | `druid-extension/` |
| FractalSQL core (Java) | The engine the extension calls, packed into the extension JAR | `include/common/` |
| `fractalsqld` | The daemon that holds the reasoning, embedding and ledger tiers and the session settings. It is written in Java. | `service/` |
| MCP server | A Java server that exposes 108 tools over Druid's SQL API and the extension's endpoints | `mcp/` |
| Demo stack | ZooKeeper, coordinator (also the overlord), broker, historical, middle manager, router and `fractalsqld` in Docker | `docker/` |
| Demo runner | Druid's client for the demo suite, since Druid has no command-line SQL client | `demo/run_demo.py` |

The core in `include/` is shipped as delivered: never edited and never rebuilt.

### 1.1 The function surface

The SQL surface is 78 functions, registered in `FractalFn.java`:

| Tier | Functions | Count |
| --- | --- | --- |
| Analytics | `fractal_dimension_*`, `fractal_change_point_detect`, `fractal_periodogram`, `fractal_spectrogram_entropy`, `fractal_morphological_complexity`, the portfolio family, the TDA and morphology functions | see [api-analytics.md](api-analytics.md) |
| Vector | `fractal_vector`, `fractal_vector_from_text`, `fractal_vector_to_json`, the distances, norms, quantizers and arithmetic | see [api-discovery.md](api-discovery.md) |
| Discovery | `fractal_sfs_converge`, `fractal_sfs_converge_debug`, `fractal_search_explore`, `fractal_search`, `fractal_index_*`, `fractal_store_morphology`, `fractal_mine_topology_negatives` | see [api-discovery.md](api-discovery.md) |
| Diversify and feedback | `fractal_diversify_*`, `fractal_feedback_report`, `fractal_isolate_background`, `fractal_explain_result`, `fractal_detect_collapse` | see [api-discovery.md](api-discovery.md) |
| The node itself | `fractal_edition`, `fractal_version` | 2 |
| Cognition | `fractal_reason`, `fractal_embed` | 2 |
| JSON accessors | `fractal_json_value`, `fractal_json_text` | 2 |
| Config / session | `fractal_config_set`, `fractal_config_get`, `fractal_config_reset`, `fractal_config_list`, `fractal_config_keys` | 5 |
| Enterprise (gated) | `fractal_ledger_*`, `fractal_audit_log`, the multimodal portfolio functions | see [enterprise.md](enterprise.md) |

The enterprise functions are registered on every build. On a Community
deployment the gated ones report that the tier is not loaded;
`fractal_ledger_verify` still answers, because it reads the node's own chain
file rather than the core's. The multimodal portfolio functions are gated
too: their core symbols are not in the Community archive.

A vector argument is a Druid `ARRAY` column or the core's text form; a
vector result is the text form (see 3.3).

`fractal_search_distance` sits outside that table. It scans a column as a corpus, so
it is an aggregate, not a per-row expression.

---

## 2. Where each tier lives

A function goes on the **SQL** surface only if it is pure, a per-row or
per-group computation over data Druid already has, and callable without
running another query and without an unbounded external call. Everything
else goes to the **daemon** (`fractalsqld`) or the **service** (the
extension's HTTP endpoints), and reaches users through the **MCP tools**.

| Tier | Functions | Lives in | Why not SQL |
| --- | --- | --- | --- |
| Cognition | `fractal_reason`, `fractal_embed` | **daemon** (called from SQL) | A model round trip has unbounded latency; it must not hold a Druid query thread. |
| Cognition | text-to-SQL, schema context | **service** | It has to read `INFORMATION_SCHEMA` and validate a candidate statement, and a Druid SQL function cannot issue another query. |
| Agency | the installable `fractal_agent_*` agents | **service** | Each one runs its own SQL against a caller-named table, then reasons, then emits a decision document. |
| Enterprise | `fractal_ledger_*`, `fractal_audit_*` | **daemon** | The chain's tamper-evidence is established at write time, over an append-only local file, not in an immutable columnar store. |
| Vectorizer | `fractal_vectorizer_*` | **service** | Druid has no triggers and no temporary tables; the embedding is a poll plus an MSQ write. |
| Config / session | `fractal_diversify_*`, `fractal_feedback_report`, `fractal_explain_result`, `fractal_detect_collapse` | **daemon** (per-session overlay) | Session state about a conversation. |

### 2.1 The function registry

`service/protocol/functions.def` is the single source of truth for the
callable surface. Each row carries a result kind (`STR`, `INT`, `REAL`) and a
retry class (`r` pure, `s` stateful, `e` provider round trip), which decides
how a client may resend a call. Most functions are also SQL functions,
including 13 stateful ones and `fractal_reason` and `fractal_embed`; a few
are for the service's own use only.

The extension's registry is checked against it by `FunctionRegistryTest`, which
runs with the extension's unit tests. A few consequences:

- `fractal_vector_dims` and `fractal_vector_hamming_distance` are `BIGINT`.
- `fractal_state_fingerprint` returns the fingerprint as **hex text**. The
  Hamming distance between two states is `fractal_state_distance`.
- `fractal_optimize_portfolio_ex(mu, cov, k, obl, diffusion)` is the form with the core's own knobs (`use_obl`, the
  diffusion mode). A Druid native function has a fixed arity, so those knobs are a second function and
  `fractal_optimize_portfolio(mu, cov, k)` stays as it is.
- `fractal_json_value` and `fractal_json_text` read fields out of a returned JSON document: Druid's
  own `JSON_VALUE` reads a COMPLEX column, not the JSON string these
  functions return.

The few functions with no Druid shape are listed under
[Known limits](#5-known-limits).

### 2.2 The agency tier

The composite agents are a service tier: an agent reads a table, computes an
analytic, reasons about the result and emits a decision document. A Druid SQL
function can do none of the first two, since it has no connection, so the
agents are HTTP operations on the extension:

```bash
curl -s -X POST -H 'Content-Type: application/json' \
  --data-binary '{"proposed_table":"sessions","state_column":"vec",
                  "history_table":"known","emb_column":"vec","threshold":0.1}' \
  http://localhost:8082/fractalsql/agent/outlier_screen
```

The demo suite calls them with a directive, and can materialise the result
so a later statement can query it:

```sql
-- @call agent/outlier_screen {...} AS oif_screen;
SELECT "id", "intercepted" FROM "oif_screen";
```

### 2.3 Corpus searches

The searches that read a table are service operations, for the same reason:

| Endpoint | What it does |
| --- | --- |
| `POST /fractalsql/search/explore` | Scout's diversity-first population over a corpus |
| `POST /fractalsql/search/telemetry` | The exact nearest rows |
| `POST /fractalsql/search/trajectory` | The nearest rows to a movement (current minus baseline) |
| `POST /fractalsql/search/hybrid` | The nearest rows within a cohort |
| `POST /fractalsql/search/cross-modal` | A query that blends two vectors |
| `POST /fractalsql/boxcount` | The box-counting dimension of a cloud of points |

#### Memory and disk

The extension's own searches, agents, index jobs and vectorizers read rows from
Druid into the node that serves the request. Four settings bound that:

| Runtime property | Default | What it bounds |
| --- | --- | --- |
| `druid.fractalsql.search.max_rows` | `1000000` | The rows one search reads. Past it the search is refused. |
| `druid.fractalsql.read.max_bytes` | `auto` (an eighth of the heap) | The bytes of rows that all requests in progress hold at once, whatever reads them. A row counts its length in Druid's answer plus 128 bytes. |
| `druid.fractalsql.index.max_spool_bytes` | `8589934592` (8 GiB) | The temporary disk one pass over a source takes, for an index build, refresh or health check. |
| `druid.fractalsql.agent.max_result_rows` | `10000` | The rows an agent keeps from a statement the model wrote. The rest are left out and the answer has `"result_truncated": true`. |

`0` removes a limit.

- The byte limit is what protects the heap, since a long vector costs far more
  than a short one. It counts the rows as Druid sends them; the working memory of
  a search is a few times that, which is why the default is a fraction of the
  heap. A request that passes it is refused: retry when the node is less busy,
  read less, or give the broker more heap.
- Search a datasource larger than these limits through an
  [index](api-discovery.md): `POST /fractalsql/index` with `create` once, then
  `search`. A build reads the source once into a temporary file (in the JVM's
  `java.io.tmpdir`, readable only by the node's user, removed afterwards) and then
  works 500 rows at a time, so the heap does not limit the size of what can be
  indexed; the disk does. An indexed search still reads the source to find the
  rows added since the build, holding only those, so refresh the index when many
  have been added.
- A vectorizer reads its source a row at a time and embeds at most 10,000 rows
  per pass. It keeps the ids already embedded, which count toward
  `read.max_bytes`.
- Each node keeps the latest 10,000 feedback reports and the latest 10,000
  results set aside.

**How much work an exploration may do.** The `iterations`, `population_size` and
`diffusion_factor` a caller passes to `/fractalsql/search/explore` are held to
the operator's `druid.fractalsql.search.max_generation`, `.population_size` and
`.maximum_diffusion` (30, 50 and 2 by default). A caller may ask for less. The
SQL functions and agents that take their own counts are bounded by fixed limits
instead.

The box counter is a service call for a second reason: as a SQL expression it
runs once per row of the group, so a few hundred points would be minutes of
core time on a data node. Here it runs once per cloud.

### 2.4 Configuration and sessions

```sql
SELECT fractal_config_set('think', 'high', 'my-session');
SELECT fractal_config_get('think', 'my-session');
SELECT fractal_config_list('my-session');
SELECT fractal_config_reset('my-session');
SELECT fractal_config_keys();
```

- **The session id is an argument.** A Druid query has no connection to hang
  a session on, and the query context is per-request, so the caller names the
  session it is speaking for.
- **The overlay lives in `fractalsqld`**, so there is one overlay per daemon, shared by the Druid processes that use it.
- **Only the tuning keys may be set.** The operator's settings (the provider
  URL, the reasoning plugin, the ledger key, the credentials) are refused,
  because the session id and the query context are both caller-supplied and a
  caller must not be able to re-point the model or read the secrets. A secret
  reads back as `<redacted>`. The daemon decides which keys a session may set.

### 2.5 Where the daemon runs

The daemon's config file, its `fsqlctl` CLI and its failure behaviour are in the
[FractalSQL Daemon](fractalsql-daemon.md) page.

`fractalsqld` listens on a **Unix socket**, so it runs on the same host as the Druid processes that call
it. There is no TCP mode: the socket is limited by peer credentials, and nothing listens on the network.

**Which processes call it.** The extension is loaded into every Druid process in `loadList`, but only a
few of them reach for the daemon:

| Process | Needs a daemon when |
| --- | --- |
| **Broker** | Always, if you use reasoning, embedding, text-to-SQL, the agents, the vectorizer or the enterprise tier. The SQL planner and the `/fractalsql` endpoints are here. This is where to run it. |
| **Historical** | Only if a query pushes `fractal_reason` or `fractal_embed` down to it. The analytic and vector functions run in-process and need no daemon. |
| **MiddleManager / Indexer** | Only if your own ingestion SQL calls `fractal_embed` or `fractal_reason` per row. The vectorizer does not: it embeds on the broker and submits the finished vectors in the `INSERT`. |
| **Coordinator, Overlord, Router** | No. They plan no queries. |

With no daemon on a host, the Cognition functions there return `NULL` and everything else works.

**Layouts.**

- **Single host.** One daemon, and every Druid process on the host shares its socket directory. This is
  what `docker compose up` runs.
- **Multi-host.** A daemon on each host whose Druid processes call it, normally each broker. Give every
  daemon the same provider settings in `fractalsqld.conf`; each host has its own `hmac.key`, which only
  its own Druid processes need to read. On Kubernetes, run it as a sidecar container in the broker pod and
  share `/run/fractalsql` through an `emptyDir` volume. `docker compose --profile multihost up -d` runs
  this layout with two brokers (see [Docker demo](docker-demo.md#single-host-or-multi-host)).

**State is per daemon.** The session overlay and the enterprise ledger live in the daemon. With a daemon
per host, each host has its own overlay and its own ledger chain.

**Ledgers.** A ledger is an append-only SHA-256 hash chain (keyed with HMAC when `enterprise_ledger_key` is set) in a local file (`enterprise_ledger_path`). It is
not merged across daemons: merging would break the property that makes it tamper-evident, and Druid's
immutable segments cannot hold an append-only chain. So neither a coordinator nor a historical collects
them. A single-host stack has one chain. A cluster with a daemon per host has one chain per host, and its
audit evidence is the set of them: verify each chain on its own host and copy it to an audit store with
`fractalsql-ledger-collect`, then re-check the store anywhere with `fractalsql-ledger-check`. The
workflow is in [Enterprise Tier](enterprise.md#auditing-a-cluster-a-ledger-per-host).

---

### 2.6 Security on a cluster with authentication

On a cluster with Druid authorization, the extension asks Druid whether the
caller may do what they ask. It uses two permissions, both on a resource named
`fractalsql`:

| Permission | Allows |
| --- | --- |
| `STATE` `READ` | Using the extension: searching, reasoning, embedding, agents, reading status. |
| `CONFIG` `WRITE` | Changing what it holds: the ledger, the indexes, the vectorizers, the monitor, session settings. |

A role that holds `STATE` and `CONFIG` on `.*`, such as the basic security
administrator's, already has both. With basic security, a role for people who
use the extension looks like this:

```json
[
  {"resource": {"type": "STATE", "name": "fractalsql"}, "action": "READ"},
  {"resource": {"type": "DATASOURCE", "name": "docs.*"}, "action": "READ"}
]
```

**Endpoints.** Every `/fractalsql` endpoint needs `STATE READ` and answers `403`
without it. These need `CONFIG WRITE` in its place:

- `/ledger` with `flush`, `load`, `compact`, `reset_soft` or `reset_hard`
- `/index` with `create`, `rebuild`, `refresh`, `ensure` or `drop`
- `/vectorizer` with `create`, `drop`, `pause`, `resume` or `process_queue`
- the `feedback_audit` agent

**Your own datasource permissions apply.** The queries and writes the extension
makes while it serves a request carry the caller's `Authorization` and `Cookie`
headers, so Druid limits them to what the caller may read and write. Building
an index needs write permission on the index's datasource and on
`fractalsql_index_catalog`, and searching through one needs read permission on
both and on the source datasource. The extension has no account of its own.
Authentication schemes whose header can be used only once, such as Kerberos
without a session cookie, cannot be passed on this way.

**SQL functions are closed by default.** A query that has been turned into a
native expression cannot be asked who sent it, and Druid checks a native query's
datasources, not the functions it names. So a user with no roles at all can name
any function in a native query. On a cluster with authorization these functions
are therefore closed to queries, whoever sends them, until you decide otherwise:

- the ledger functions that change it, `fractal_lock_destructive` and `fractal_audit_log`
- `fractal_index_create`, `fractal_index_rebuild`, `fractal_index_drop` and `fractal_store_morphology`
- the `fractal_diversify_*` functions that change the monitor, `fractal_feedback_report`, `fractal_isolate_background`
- `fractal_config_set` and `fractal_config_reset`
- `fractal_reason` and `fractal_embed`, which spend the model provider's budget

Keep this default unless you have a reason not to. There are three ways to use a
closed function, from the safest to the widest:

| Way | Who can use the function | Works for |
| --- | --- | --- |
| [The `/fractalsql/call` endpoint](#calling-a-closed-function) | Users who hold the permission, checked on every request | Every closed function, once or once per row of a query |
| [Signed calls](#signed-calls-guarded-functions-in-sql) in SQL | Users who hold the permission, and anyone who obtains a signed query before it expires | Reasoning, embedding and the state changes that can be repeated harmlessly or undone |
| [Opening the functions to queries](#opening-the-functions-to-queries) | Every user who can send a query | Every closed function |

Functions that only compute from their arguments or read status need no
permission of their own. A function that reads a datasource through the
extension, such as `fractal_search`, needs the caller's login to do it, which a
query does not carry: on a cluster with authorization, use the endpoint that does
the same (here `POST /fractalsql/index` with `search`).
`fractal_mine_topology_negatives` is such a function and has no endpoint form.

#### Calling a closed function

`POST /fractalsql/call` checks your permission and runs the function
(`fractal_reason` and `fractal_embed` need `STATE READ`, the rest
`CONFIG WRITE`):

```bash
curl -u operator -H 'Content-Type: application/json' \
  -d '{"function": "fractal_ledger_flush", "args": []}' \
  http://broker:8082/fractalsql/call
```

To run a function once for each row of a table, send a `query` in place of
`args`. Its columns are the arguments, in order:

```bash
curl -u operator -H 'Content-Type: application/json' \
  -d '{"function": "fractal_feedback_report",
       "query": "SELECT \"result_id\", \"verdict\", \"dwell_ms\" FROM \"reviews\""}' \
  http://broker:8082/fractalsql/call
```

The query runs with your login, so it reads only what you may read. The answer
is `{"calls": n, "results": [...]}`. At most 10,000 rows are accepted, and
nothing is called if there are more or the columns do not match. If one call
fails, the ones before it have already run, and the error says how many.

The MCP server uses this endpoint by itself when a tool's function is closed,
with the login it is configured with.

#### Signed calls: guarded functions in SQL

With a signing key set, a user who holds a function's permission can call it in
ordinary SQL, including over the rows of a table, while everyone else stays shut
out. It is off until you set the key.

1. Druid refuses a statement that names a guarded function unless its user holds
   the permission. This is Druid's own authorization of SQL functions.
2. For a permitted user, the SQL planner adds a signature to each guarded call
   in the native query it writes.
3. Wherever the call runs (broker, historical or ingestion task), it runs only if
   the signature is good. A native query without one stays closed.

**Set it up.** Make a key of at least 32 bytes (`openssl rand -base64 48`) and
give the same one to every Druid process, ingestion tasks included, for example
in `common.runtime.properties`. Druid's environment config provider keeps the key
out of the file:

```properties
druid.fractalsql.sql.signing_key={"type":"environment","variables":{"signing_key":"FSQL_SQL_SIGNING_KEY"}}
```

Here `FSQL_SQL_SIGNING_KEY` is an environment variable that must be set for every
Druid process. A node whose provider gives no key does not start. The key may
also be written out as the property's value.

| Runtime property | Default | What it is |
| --- | --- | --- |
| `druid.fractalsql.sql.signing_key` | not set | The key, or a Druid config provider that gives it under the name `signing_key`. |
| `druid.fractalsql.sql.signature_ttl_seconds` | `3600` | The longest a signed call stays good. At least 60. |
| `druid.fractalsql.sql.sign_tasks` | `false` | Whether statements run as tasks, such as `INSERT` and `REPLACE`, are signed. |

**What is signed.**

- `fractal_reason` and `fractal_embed`.
- `fractal_config_set`, `fractal_config_reset`, the `fractal_diversify_*`
  functions, `fractal_feedback_report`, `fractal_isolate_background`,
  `fractal_ledger_flush`, `fractal_ledger_load` and `fractal_audit_log`, but only
  when **all** their arguments are constants in the statement.
- Never: `fractal_ledger_compact`, `fractal_ledger_reset_soft`,
  `fractal_ledger_reset_hard` and `fractal_lock_destructive`, which cannot be
  undone, and `fractal_index_create`, `fractal_index_rebuild`,
  `fractal_index_drop` and `fractal_store_morphology`, which write datasources
  with the caller's login. Use the endpoint.

**How long a signature lasts.** No longer than its work needs, rounded up to the
next half minute. Clocks of the nodes may differ by another 30 seconds.

| Statement | Lifetime |
| --- | --- |
| A query that changes state | 60 seconds, or the query's `timeout` if shorter |
| Any other query | The query's `timeout` (Druid's default is 5 minutes), and never more than `signature_ttl_seconds` |
| A statement run as a task | `signature_ttl_seconds`, if `sign_tasks` is on |

An `EXPLAIN PLAN` is never signed, because it runs nothing.

**What a signature covers.** The function, the expiry time, and every argument
that is a constant in the statement: a literal, or an array of literals. An
argument read from a column, or computed from one, is not covered, because its
value is not known when the statement is planned.

**What remains possible.** A signature is a bearer token: the node that runs the
call cannot know who sent the query. Read this before turning it on.

- Whoever obtains a signed query's native form can send it again until it
  expires, whether or not they hold the permission. For a call with column
  arguments they choose those values, so a copied `fractal_reason` or
  `fractal_embed` call can spend the provider's budget on their own text. A copied
  state change can only repeat what was signed.
- The places that record native queries hold signatures: request and query logs.
  Limit who reads them, and use TLS between clients and nodes.
- With `sign_tasks` on, a task's payload, logs and reports hold its signatures,
  and **a user who may only read the task's datasource can fetch its payload**.
  Such a user can then use the call for the rest of `signature_ttl_seconds`.
  Turn it on only where everyone who can read an ingested datasource may also use
  those functions, and set the lifetime to your longest task, queueing included.
- Taking a user's permission away stops new signatures. Calls already signed
  stay good until they expire. To end them all at once, change the key.
- A result that Druid cached for a signed query can answer an identical query
  without the call running, so without another check.
- A query or task that is still starting work after the expiry fails. For a long
  query, set its `timeout` in the query context.
- Anyone who has the key can sign any call. Handle it like an administrator's
  password. There is one key at a time: while nodes are being restarted with a
  new one, signed queries can fail where the old and new keys meet.
- If you override `druid.server.hiddenProperties`, keep `key` in it. If you set
  `druid.startup.logging.logProperties`, add `key` to
  `druid.startup.logging.maskProperties` or use the environment provider.
- Generated SQL that the text-to-SQL agents run carries the caller's login, so a
  generated statement that calls `fractal_reason` or `fractal_embed` is signed
  for a caller who may use them. Generated statements that change state are
  refused.

**Form.** The signature is a JSON Web Token in compact form (RFC 7515,
RFC 7519) with HMAC-SHA-256, passed as one more argument of the native function.
Exactly one header is accepted, so a token cannot choose how it is verified
(RFC 8725). The claims are `aud` (`fractalsql:sql`), `exp`, `fn` (the native
function name), `pos` (the positions of the covered arguments) and `dig` (a
SHA-256 digest of them).

#### Opening the functions to queries

An operator who wants closed functions open in every query sets one or both of
these on every node:

| Runtime property | Default | What `true` opens |
| --- | --- | --- |
| `druid.fractalsql.sql.manage_functions` | `auto` | The functions that change state. |
| `druid.fractalsql.sql.provider_functions` | `auto` | `fractal_reason` and `fractal_embed`. |

`auto` opens them only on a cluster where every authorizer is `allowAll`; `false`
closes them everywhere. When they are open on a cluster with authorization, a
SQL statement that names one still needs the permission above, but **a native
query does not**: every user who can send a query can then call them.

### Settings a cluster usually needs

| Runtime property | What it is |
| --- | --- |
| `druid.fractalsql.coordinator_url` | Where task status is read. The extension's writes are MSQ tasks, whose status the node that submitted them does not serve; without this a write on a cluster appears to hang. |
| `druid.fractalsql.search.max_generation`, `.population_size`, `.maximum_diffusion`, `.walk`, `.bound_clipping` | The search budget of `fractal_search_distance`. The first three are also the most `/fractalsql/search/explore` may be asked for. |
| `druid.fractalsql.search.max_rows`, `druid.fractalsql.read.max_bytes`, `druid.fractalsql.index.max_spool_bytes`, `druid.fractalsql.agent.max_result_rows` | How much the extension may read and hold. See [Memory and disk](#memory-and-disk). |

## 3. Druid constraints that shape the design

### 3.1 Two shapes

Druid's SQL layer has no hook for a custom scalar function except a native
expression: a registered `ExprMacro` whose `Expr` evaluates per row and can be
pushed to the data nodes. So the extension has two shapes, and they are not
interchangeable:

| | Native expression | Druid aggregate |
| --- | --- | --- |
| Used for | the registered functions | `fractal_search_distance` |
| Evaluated | per row, in the projection | once per group |
| Needs a `GROUP BY` | no | yes |
| `ORDER BY` on the result | works directly | works (it is an aggregate over a grouping key) |
| Reads a column | one row's value | the whole column, as a corpus |

The aggregate is the only shape that can scan a column as a corpus.

### 3.2 Two SQL rules that shape the queries

Both are about the aggregating / non-aggregating split, and both hold on
Druid 38:

- **In an aggregating query, every projected column must be a grouping
  key.** `SELECT "id", fractal_vector_norm("emb") FROM t GROUP BY "id"` is
  rejected with "Expression 'emb' is not being grouped". The column has to
  join the grouping keys: `GROUP BY "id", "emb"`. With a unique row identity
  that is still one group per row.
- **In a non-aggregating query, `ORDER BY` is restricted to `__time`.**
  Ordering by a computed value is rejected with "requires ordering a table by
  non-time column", and a subquery does not help, since the restriction is on
  the scan.

So: rank with an aggregate (`fractal_search_distance` is the aggregate for this
reason), and compute per row with a native expression.

### 3.3 Vectors travel as text

Druid 38 cannot carry an `ARRAY` out of a native expression. Projecting one
fails inside the expression layer with

```
Cannot invoke "org.apache.druid.math.expr.ExpressionType.getType()" because "castTo" is null
```

The same failure happens when an `ARRAY`-producing expression is another
function's argument. So the vector functions use the core's text form as
their interchange format:

| Direction | Form |
| --- | --- |
| A vector argument | a Druid `ARRAY` column, or the text form: CSV (`'1.0,0.5,-0.25'`) or bracketed JSON (`'[1.0,0.5,-0.25]'`) |
| A vector result | the text form: `'[1.0,0.5,-0.25]'` |

An `ARRAY` column still works as an input, so the storage model is
unchanged; only the wire form is text. `JSON_VALUE` reads the fields back:

```sql
SELECT JSON_VALUE(fractal_vector_normalize("emb"), '$[0]') AS "first"
FROM "demo_vecs" GROUP BY "id", "emb";
```

### 3.4 The service tier

The operations that cannot be SQL functions live on the extension's own HTTP
endpoints, registered with Druid's documented Jersey binding
(`Jerseys.addResource(binder, FractalSqlResource.class)`), the same mechanism
Druid's own extensions use.

| Endpoint | What it is |
| --- | --- |
| `GET /fractalsql/health` | The extension's state: functions registered, whether a provider is configured, and the operator's configuration with credentials redacted |
| `POST /fractalsql/reason` | The provider's answer to a question: the **chat context** |
| `POST /fractalsql/review` | A candidate judged against the request that produced it: the **review context** |
| `POST /fractalsql/embed` | The provider's embedding of a text: the **embed context** |
| `GET /fractalsql/schema-context?datasource=` | A datasource's columns, read from `INFORMATION_SCHEMA` |

The reasoning tier runs through four independent contexts (chat,
text-to-SQL, review and embed), each with its own response mode. Only the
chat context's mode is the operator's to choose
(`FSQL_REASONING_HTTP_RESPONSE_MODE` in the `fractalsqld` environment: `text`
by default, `code` or `json`). The other three are fixed to what they are
for. The `/text-to-sql` endpoint and the statement-generating agents run on
the text-to-SQL context, so the answer arrives as a bare statement rather
than as prose with the statement buried in it.

The service reaches SQL by asking its own node's SQL endpoint over loopback:
Druid's `SqlEngine` is a planner factory, not a query runner, so there is no
in-process "run this query" API on the extension surface. That is a bounded
risk (the broker's worker pool needs a spare thread), and it is why the
reasoning and ledger tiers run in the daemon, not in the broker.

### 3.5 The registry is the contract

`FractalFn.java` fixes, for every function, its SQL name, the shape of its
arguments, where each argument lands in the engine call, and what it returns.
The Calcite binding, the native-expression macro and the dispatcher are
generated from it or checked against it, so the three cannot drift. The unit
tests assert that the registry and the dispatcher agree on the function
ids: a mismatch there would call the wrong core function silently, which is
the worst failure mode this design has.

---

## 4. Storage and identity

- **Row identity.** Druid has no `rowid`. Searches that return rows key them
  on an ingested identity column (or `__time` plus one).
- **The vector type.** Druid has no BLOB column type, so a stored vector is
  an `ARRAY` column of numbers or the core's text form (CSV or bracketed
  JSON), and every vector argument accepts either. `fractal_vector_from_text`
  converts text into the canonical text form, so a query vector need not be
  a column.
- **Array ingestion.** A Druid `ARRAY` column of numbers needs
  `arrayIngestMode: "array"` on ingestion; the default (`"mvd"`) only carries
  `ARRAY<STRING>`.
- **The ledger.** The tamper-evident chain is a file-backed log in
  `fractalsqld`, with a head counter file and a CSV mirror. An analytical
  columnar store is the wrong home for an audit log, and the chain living in
  the daemon means each daemon keeps its own ledger (one per host in a multi-host cluster). The enterprise core, loaded
  at run time after its detached Ed25519 signature has been verified, owns
  the encoding and the truth/shadow semantics. See [enterprise.md](enterprise.md).
- **The enterprise core's drop.** The licensed library is a signed jar, the
  same on every platform, supplied by whoever holds the licence and never
  vendored in the repository. It must be the same engine version as the
  community jar (`include/common/JAVA_VERSION`), and goes beside it in
  `include/common/` for a build that should carry it, or anywhere the daemon can read it (see
  [enterprise.md](enterprise.md#enabling-it)). A Community deployment needs none
  of it: the tier is dormant, and `fractal_ledger_verify` still answers.

---

## 5. Known limits

- **Multi-row groups.** `GROUP BY "id"` (one group per row) works for the
  `fractal_search_distance` aggregate. `GROUP BY "grp"` (several rows per group)
  returns the value the group's slot was initialised to: Druid's GroupBy
  engine does not fold a group's rows for that aggregator factory, even
  though the combining factory and combiner are both provided. The native
  expressions are not affected; they are per row by construction.
- **Variadic functions.** Some functions take several arities, including the
  agents. Calcite has no variadic scalar operator, so each arity is its own
  overload.
- **Return types.** About thirty functions return a JSON document, because
  there is no array or struct type to return. They keep the JSON document (as
  `VARCHAR`); `JSON_VALUE` and `fractal_json_value` read the fields back.
- **The core's input constraints apply unchanged.** For example,
  `fractal_dimension_drift` needs a window of at least 24 samples and a
  series of at least the window plus 24. A core error surfaces as
  `NaN` in a numeric result and as `null` in a JSON document.
- **Functions with no Druid shape.** `fractal_vector_from_float8_array` and
  `fractal_vector_to_float8_array` are not available: Druid has no float8-array
  type.
- **The feature store is a datasource.** A Druid segment is immutable, so
  `fractal_store_morphology` appends a row to the `fractalsql_feature_store`
  datasource with an MSQ write, and the newest row of a `doc_id` is its vector.
  `fractal_mine_topology_negatives` reads the datasource back and ranks it. A
  write takes as long as an MSQ task, so use it for curated examples, not for a
  stream of vectors.
- **Version lock.** The extension's SPI and SQL bridge use Druid internal
  APIs (`SqlBindings`, `SqlOperatorConversion`, `ExprMacroTable`,
  `ExpressionModule.addExprMacro`), which carry no versioning guarantee. The
  extension is built against Druid 38 and tested on Druid 37 and 38.

---

## 6. Writing a demo kit for Druid

A kit is a `.sql` file that `demo/run_demo.py` runs. The runner splits the
file into statements, submits writes as MSQ tasks and waits for them, runs
reads against the SQL endpoint, prints results tab-separated with no header,
and carries on past a failed statement (the exit status is non-zero if any
failed). The dialect differences a kit has to respect:

| Instead of | Use |
| --- | --- |
| `CREATE TABLE` + `INSERT` | `REPLACE INTO ... OVERWRITE ALL SELECT ... PARTITIONED BY ALL`, or an `@fixture` directive |
| a recursive CTE | `UNNEST(ARRAY[...]) AS t(g)`, or rows computed ahead of time |
| `random()` | a deterministic fixture (the kits use a sin-hash) |
| `%` (modulo) | `MOD(x, y)`: the percent operator is not allowed under Druid's conformance level |
| `json_extract(doc, '$.f')` | `fractal_json_value(doc, '$.f')` |
| `group_concat(x, ',')` | `STRING_AGG(x, ',')` |
| `datetime('now')` | `CURRENT_TIMESTAMP` |
| a window function | an aggregate, or a fixture whose rows carry the running value |

Two shape rules follow from the constraints above:

- A series is an `ARRAY` column in one row, not one row per reading. The
  per-row functions take it directly.
- Ordering is an aggregation. `ORDER BY` on a non-aggregating query is
  restricted to `__time`, so a kit that wants a stable order groups by the
  key and orders by the grouping key.

Every kit ends with a `HEADLINE kit=... ok` line computed from its own
results, and exits non-zero unless the result holds.

---

## 7. Platforms

Druid runs on Linux and macOS, on x86-64 and ARM64. The extension JAR and
`fractalsqld` hold no native code: the same files run on all four. The
daemon's CLI (`fsqlctl`) and the MCP server are built for each platform, and
the release carries a bundle for each. The cluster tests need Docker and run on Linux.

---

## 8. The demo stack

`docker/docker-compose.yml` runs the micro-quickstart topology as seven
containers (the six Druid services and `fractalsqld`), because
`apache/druid:38` is distroless: no `curl`, no `perl` and no `/usr/bin/env`,
so the image's own single-container launcher cannot run in it. The services
are started the way the image's supervise config starts them, one container
each:

```
bin/run-druid <service> conf/druid/single-server/micro-quickstart
```

Two things matter in a multi-container stack:

- `druid.host` must not be shared as `localhost`: every node would advertise
  itself as localhost and peers would dial themselves.
- `druid.zk.service.host` must be the ZooKeeper service name.

The extension JAR is mounted into the extensions directory as a directory
named after the extension, because Druid treats each `loadList` entry as a
directory and scans it for `*.jar`.
