<p align="center">
  <img src="../FractalSQLforDruid.jpg" alt="FractalSQL for Apache Druid" width="720">
</p>

# Sovereign Reasoning Setup Guide

The **Cognition Tier** is the intelligence layer of FractalSQL. It provides a pluggable bridge that lets Druid call Large Language Models (LLMs) and embedding providers directly from SQL.

By bringing reasoning directly into your Druid cluster, FractalSQL lets you synthesize, analyze, and reason over your data without an external application-middleware hop. Sovereignty here is a deployment choice, not a guarantee baked into every provider: local models (Ollama/vLLM) keep data on your own infrastructure, while cloud providers (Bedrock, Azure OpenAI, Vertex) send it to that provider under your own account and compliance agreement.

---

## 🧠 The Cognition Model

At its core, the Cognition tier provides the `fractal_reason(query, context)` primitive. Unlike traditional RAG, which relies on external orchestrators, FractalSQL performs the synthesis through `fractalsqld`, the service that runs beside your brokers:

1. **Context Assembly**: You use ordinary SQL (subqueries, `ARRAY_AGG`/`JSON_OBJECT`, or the `/fractalsql/search/explore` Scout endpoint) to gather the precise data needed.
2. **Sovereign Dispatch**: The extension dispatches the query and context to `fractalsqld`, which calls your configured LLM through the reasoning plugin.
3. **In-Place Synthesis**: The response is returned directly into your query result, allowing you to combine reasoning with standard SQL filters, joins, and aggregations in a single statement.

---

## 🛠️ Prerequisites

To activate the Cognition tier, you need a reasoning plugin and a configured endpoint.

### 1. The Reasoning Plugin
The reasoning plugin (`fractalsql-reasoning-http.jar`, with its signature `fractalsql-reasoning-http.jar.sig`) is installed alongside `fractalsqld`. Installing the file does not activate the feature; you must set the plugin path as `reasoning_plugin` in `fractalsqld.conf`.

It sits beside `fractalsqld`, the daemon that hosts the provider client: the same file on Linux and macOS.

### 2. Technical Requirements
- **Extension Version**: `fractalsql-druid` 2.1.0+ (`SELECT fractal_version();`).
- **Plugin Version**: `fractalsql-reasoning-http` v1.2.1+ (required for Response Modes and System Tags).
- **Host Dependencies**: none beyond the Java runtime that runs `fractalsqld`; AWS SigV4 signing is built in.
- **Endpoint**: An LLM provider (Ollama, AWS Bedrock, Azure OpenAI, GCP Vertex, or any OpenAI-compatible API).

> **Shortcut**: the Docker stack in `docker/docker-compose.yml` starts `fractalsqld`
> and writes `fractalsqld.conf` for you from `FSQLD_*` environment variables
> (`FSQLD_REASONING_URL` sets `reasoning_url`, and so on); see
> **[docs/docker-demo.md](docker-demo.md)**. The walkthrough below still applies for
> Bedrock, Azure and Vertex.

---

## 🚀 Setup Sequence

The settings below are **operator keys** in `fractalsqld.conf`, beside the broker (one daemon per host that needs it; see [Druid integration](druid-integration.md#25-where-the-daemon-runs) and the [FractalSQL Daemon](fractalsql-daemon.md#provider-keys) page for every key). A request's query context cannot change them. The extension only needs to reach the service (`druid.fractalsql.daemon_socket`, `druid.fractalsql.daemon_hmac_key_file`). After editing the file, apply it with `fsqlctl -s <socket> -k <keyfile> reload`; `socket_path` and `hmac_key_file` need a restart.

## Step 1: Activate the Plugin
Add the following to `fractalsqld.conf`:

```ini
# Plugin path must be absolute (traversal-hygiene validated at load time)
reasoning_plugin = /opt/fractalsql/fractalsql-reasoning-http.jar
```
The plugin attaches lazily upon the first reasoning call; changing `reasoning_plugin` and running `fsqlctl reload` makes the next call re-attach from the new path.

## Step 2: Universal LLM Connectivity
There is no provider lock-in: your SQL calls to `fractal_reason()` are identical whether the model is local or in the cloud. Pick your provider and add its block to the configuration; only one block should be active at a time.

## Ollama (Local or Private Network)
For air-gapped deployments: traffic stays inside your network.

```ini
# Local Ollama
reasoning_url             = http://127.0.0.1:11434/v1/chat/completions
reasoning_allow_plaintext = on
reasoning_model           = gpt-oss:20b
```
*Note: Run `ollama pull gpt-oss:20b` or `ollama pull gemma4:12b` or `ollama pull phi4:14b` before connecting.*

## Docker Model Runner (DMR)
On Docker Desktop, Docker Model Runner serves local models through an OpenAI-compatible endpoint with no separate
container. Enable host access once (`docker desktop enable model-runner --tcp 12434`, or Settings → Beta features):

```ini
# Docker Model Runner (host-side access)
reasoning_url             = http://127.0.0.1:12434/engines/v1/chat/completions
reasoning_allow_plaintext = on
reasoning_model           = ai/gpt-oss:20b   # or ai/gemma4:12b or ai/phi4
```
*Note: Run `docker model pull ai/gpt-oss:20b` (or `ai/gemma4:12b` / `ai/phi4`) first; `docker model list` shows what is pulled. From inside another container, use `http://model-runner.docker.internal/engines/v1/chat/completions` (no port or host-TCP step).*

## OpenAI-Compatible (OpenAI, Together AI, Fireworks, vLLM)
```ini
reasoning_url   = https://api.openai.com/v1/chat/completions
reasoning_token = sk-...
reasoning_model = gpt-4o-mini
```

## AWS Bedrock
Bedrock uses AWS SigV4 signing. The URL must point to the **OpenAI-compatible** surface.

```ini
reasoning_url   = https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1/chat/completions
reasoning_model = amazon.nova-lite-v1:0
```
**Critical**: Auth type and region are set via the reasoning plugin's own
lower-level environment variables, not `fractalsqld.conf` keys:
```sh
export FSQL_REASONING_HTTP_AUTH_TYPE=aws-sigv4
export FSQL_REASONING_HTTP_AWS_REGION=us-east-1
```

Credentials come from the standard AWS environment of the process that loads the plugin: `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`, plus `AWS_SESSION_TOKEN` when you use temporary (IAM role) credentials. With `aws-sigv4` both the access key and the secret key are required. If either is missing, the plugin fails to initialize and prints `AUTH_TYPE=aws-sigv4 requires AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY` to stderr, so a missing credential shows up when the plugin loads rather than as a generic HTTP 403 from Bedrock. A credential or region that contains a control character (for example a stray newline pasted with a secret) is refused instead of being sent.

## Azure OpenAI
Azure requires a separate deployment for the chat model.

```ini
reasoning_url   = https://<resource>.openai.azure.com/openai/deployments/<deployment>/chat/completions?api-version=2024-02-01
reasoning_token = <azure-api-key>
reasoning_model = gpt-4o
```

## Google Vertex AI
Vertex AI exposes an OpenAI-compatible endpoint on your project's regional endpoint. Auth is a Google
service-account OAuth access token (a short-lived bearer), supplied via `reasoning_token` like an API key.

```ini
reasoning_url   = https://{LOCATION}-aiplatform.googleapis.com/v1/projects/{PROJECT}/locations/{LOCATION}/endpoints/openapi/chat/completions
reasoning_token = <gcp-oauth-access-token>
reasoning_model = google/gemini-2.5-flash
```

**Generating the token**: `reasoning_token` must be an access token for a service account with the Vertex AI User
role. With a service-account JSON key and the gcloud CLI:

```sh
gcloud auth activate-service-account --key-file=sa-key.json
gcloud auth print-access-token    # paste the output into reasoning_token
```

The token lasts about an hour. For a long-running install, refresh it on a schedule: re-run
`print-access-token`, rewrite the `reasoning_token` line in `fractalsqld.conf`, and run `fsqlctl reload`. The new
token applies from the next call, with no restart.

---

## ⚖️ Hardware & Performance (Local Reasoning)

For users deploying Ollama locally, hardware affects "cold-load" latency.

| Resource | Recommendation | Notes |
| --- | --- | --- |
| **GPU VRAM** | 8GB $\rightarrow$ 16GB | 8GB runs Phi-4/Gemma4 (Q4); 16GB runs GPT-OSS 20B. |
| **System RAM** | 16GB+ | Covers model, OS, and the Druid node's overhead. |
| **CPU** | AVX2 Support | Essential for acceptable CPU-side inference (Post-2016). |

### Handling Constrained Hardware
Local models can take up to 300s to cold-load. To keep the request from being cut off, raise the timeout and low-speed windows in the `fractalsqld` process environment, where the plugin runs:

```sh
export FSQL_REASONING_HTTP_TIMEOUT_MS=330000
export FSQL_REASONING_HTTP_LOW_SPEED_SECS=300
```
*Note: These are plugin environment variables, not config keys; set them before launching `fractalsqld`. Raise `druid.fractalsql.daemon_timeout_ms` to match, so the extension waits as long as the service.*

---

## 🛠️ Advanced Configuration

Every advanced knob at a glance -- details for each are in the sections below:

| Variable | Notes |
| --- | --- |
| `FSQL_REASONING_HTTP_RESPONSE_MODE` | `text` (default) / `code` / `json` -- see [Response Modes](#response-modes) |
| `think` | Reasoning effort for hybrid-thinker models -- see [Reasoning Effort](#reasoning-effort) |
| `think_provider` | Request shape THINK uses -- see [Reasoning Effort](#reasoning-effort) |
| `think_native_url` | Override URL for the ollama/anthropic native shape |
| `think_num_ctx` | Ollama-native context-window cap |
| `FSQL_REASONING_HTTP_AUTH_TYPE` | `bearer` (default) / `api-key` / `aws-sigv4` -- see [AWS Bedrock](#aws-bedrock) |
| `FSQL_REASONING_HTTP_AWS_REGION` | AWS region for `aws-sigv4` |
| `FSQL_REASONING_HTTP_TOKEN_FILE` | A file holding the credential, read again on every call, so it can be replaced without a restart. Used instead of the token setting. |
| `FSQL_REASONING_HTTP_CA_BUNDLE` | A PEM file of further certificate authorities to trust, for an endpoint with a private one. Certificates are still checked. |
| `FSQL_REASONING_HTTP_MAX_PROMPT_BYTES` | The largest request sent to the provider (default 8 MiB). A larger one fails. |
| `FSQL_REASONING_HTTP_TIMEOUT_MS` | Total request timeout -- see [Handling Constrained Hardware](#handling-constrained-hardware) |
| `FSQL_REASONING_HTTP_LOW_SPEED_SECS` | Slow-response abort window |
| `FSQL_REASONING_HTTP_SYSTEM_PROMPT` | Replaces the baseline anti-injection system prompt -- see [Security & Governance](#-security--governance) |

`think` / `think_provider` / `think_native_url` / `think_num_ctx` are
`fractalsqld.conf` keys (apply with `fsqlctl reload`; a session may override `think` and
`think_num_ctx` with `fractal_config_set`); everything
else in the table is a process environment variable read once at plugin init.

### Response Modes
Shape how the plugin post-processes the LLM response via environment variables:
- `text` (default): Raw content.
- `code`: Forces a single fenced code block and extracts it.
- `json`: Forces a fenced JSON block and validates structural integrity.

Applies to `fractal_reason`

This is not a config key: set `FSQL_REASONING_HTTP_RESPONSE_MODE` in the `fractalsqld` environment and restart
`fractalsqld`; a reload is not enough.

#### The four contexts, on Druid

The reasoning tier runs through four independent contexts, each with its own response mode. The plugin reads its
configuration once, at initialisation, so `fractalsqld` keeps one plugin instance per context.

| Context | Response mode | What it is for |
| --- | --- | --- |
| chat | **the operator's choice**: `text` (the default), `code` or `json` | a question answered in prose -- `fractal_reason`, an agent's rationale |
| text-to-SQL | **code**, hardcoded | a statement generated; the fenced-block extraction is what makes the statement come back clean enough for Druid's parser |
| review | **text**, hardcoded | a PASS/FAIL judgment on a candidate; the verdict is read off the front of the answer |
| embed | **embedding**, hardcoded | a vector |

Only the chat context's mode is yours to choose; the other three are fixed, since a review returned as a code
block could not be judged and a generated statement returned as prose could not be planned. Set the chat mode in
the `fractalsqld` process's environment, and restart `fractalsqld` for a change to take effect:

```sh
export FSQL_REASONING_HTTP_RESPONSE_MODE=text
```

The review context has its own endpoint, so a caller can have a candidate judged without composing the prompt:

```sh
curl -s -X POST http://localhost:8082/fractalsql/review \
  -H 'Content-Type: application/json' \
  -d '{"question": "How many rows are in t?", "sql": "SELECT COUNT(*) FROM t"}'
```

The answer's first line is the verdict, and the response carries a `passed` flag alongside the critique.

### Reasoning Effort
Hybrid-thinker models (Granite 4.2, OpenAI o-series, Claude extended thinking, DeepSeek-R1, QwQ) emit an internal reasoning trace before their final answer -- left uncontrolled, that trace dominates latency and, on memory-constrained GPUs, VRAM. Four config keys throttle it:

| Config key (`fractalsqld.conf`) | Values | Notes |
| --- | --- | --- |
| `think` | unset (default) / `none` / `off` / any other string (`low`, `medium`, `high`, `minimal`, `xhigh`, `max`, ...) | Unset (or `none`) sends no thinking-control field, so the model's own default applies. `off` explicitly disables thinking on the wire -- not the same thing, since a hybrid-thinker model's own default is often ON. Any other value is forwarded to the provider verbatim, not checked against a fixed list -- provider effort scales keep adding tiers, so this plugin doesn't hardcode any one vendor's current names. Applies to `fractal_reason()` and text-to-SQL's GENERATE and REVIEW steps only -- never `fractal_embed()`. |
| `think_provider` | unset (defaults to `openai`) / `openai` / `ollama` / `anthropic` / `vllm` / `grok` | Selects the request SHAPE, not a vendor -- `openai` also covers Azure OpenAI, AWS Bedrock, and Google Vertex AI's OpenAI-compatible surfaces, since this is independent of how `reasoning_url` is authenticated. `grok` is for xAI's Grok models on Bedrock's OpenAI-compatible surface, which take a nested `reasoning.effort` field instead of `openai`'s top-level one. Ollama and Anthropic speak a native request shape instead, since their OpenAI-compatible endpoints don't honor thinking control. Ignored entirely when `think` is unset. |
| `think_native_url` | unset (default) / URL | Only consulted for the ollama/anthropic native shape. Leave unset to target `reasoning_url` verbatim. |
| `think_num_ctx` | unset (default) / positive integer (1 to 10000000) | Ollama-native context window cap (`options.num_ctx`) -- a measured fix for hybrid-thinker VRAM blowup on memory-constrained GPUs. Only applies when `think_provider=ollama`. |

```ini
# Local Ollama, medium reasoning effort, capped context window
think          = medium
think_provider = ollama
think_num_ctx  = 16384
```

The plugin never surfaces the reasoning trace itself -- `fractal_reason()`/`fractal_text_to_sql()` still return the final answer only, regardless of `think_provider`'s shape.

### Target-System Hints
Text-to-SQL passes `Apache Druid SQL` to the model as the target system on every call, so the model uses syntax appropriate for Druid. No setting is needed.

---

## 🧭 Setting names on every host

The same setting is spelled by the convention of the host it lives in: a SQL setting name where the extension runs inside the database, a `fractalsqld.conf` key where a daemon holds the model client. This table is the same in every host's guide; **—** means the host does not have the setting, and the note says why.

| Setting | SQLite, DuckDB (`fractal_config_set`) | PostgreSQL (`SET` / `ALTER SYSTEM`) | MariaDB (`fractal_config_set`, `fractalsqld.conf`) | Valkey (`fractalsqld.conf`, module argument) | Druid (`fractalsqld.conf`, property) | Plugin environment variable |
| --- | --- | --- | --- | --- | --- | --- |
| Reasoning plugin path | `reasoning_plugin` | `fractalsql.reasoning_plugin` | `reasoning_plugin` | `reasoning_plugin` | `reasoning_plugin` | `FRACTALSQL_REASONING_PLUGIN` |
| Chat endpoint URL | `http_url` | `fractalsql.http_url` | `reasoning_url` | `reasoning_url` | `reasoning_url` | `FSQL_REASONING_HTTP_URL` |
| Bearer token (a secret, never read back) | `http_token` | `fractalsql.http_token` | `reasoning_token` | `reasoning_token` | `reasoning_token` | `FSQL_REASONING_HTTP_TOKEN` |
| Chat model | `http_model` | `fractalsql.http_model` | `reasoning_model` | `reasoning_model` | `reasoning_model` | `FSQL_REASONING_HTTP_MODEL` |
| Allow plain HTTP | `http_allow_plaintext` | `fractalsql.http_allow_plaintext` | `reasoning_allow_plaintext` | `reasoning_allow_plaintext` | `reasoning_allow_plaintext` | `FSQL_REASONING_HTTP_ALLOW_PLAINTEXT` |
| Embedding endpoint URL | `http_embed_url` | `fractalsql.http_embed_url` | `embed_url` | `embed_url` | `embed_url` | set per call by the host |
| Embedding model | `http_embed_model` | `fractalsql.http_embed_model` | `embed_model` | `embed_model` | `embed_model` | set per call by the host |
| Reasoning effort | `http_think` | `fractalsql.http_think` | `think` | `think` | `think` | `FSQL_REASONING_HTTP_THINK` |
| Effort provider | `http_think_provider` | `fractalsql.http_think_provider` | `think_provider` | `think_provider` | `think_provider` | `FSQL_REASONING_HTTP_THINK_PROVIDER` |
| Native endpoint URL | `http_native_url` | `fractalsql.http_native_url` | `think_native_url` | `think_native_url` | `think_native_url` | `FSQL_REASONING_HTTP_NATIVE_URL` |
| Context window | `http_num_ctx` | `fractalsql.http_num_ctx` | `think_num_ctx` | `think_num_ctx` | `think_num_ctx` | `FSQL_REASONING_HTTP_NUM_CTX` |
| Response mode | `http_response_mode` (SQLite, DuckDB) | `fractalsql.http_response_mode` | environment of `fractalsqld` | environment of `fractalsqld` | environment of `fractalsqld` | `FSQL_REASONING_HTTP_RESPONSE_MODE` |
| Text-to-SQL attempts | `text_to_sql_max_attempts` (SQLite); DuckDB makes 3 | `fractalsql.text_to_sql_max_attempts` | `t2s_max_attempts` | — no text-to-SQL | `t2s_max_attempts` | — |
| Text-to-SQL statements allowed | `text_to_sql_allowed_statements` | `fractalsql.text_to_sql_allowed_statements` | `t2s_allowed_statements` | — no text-to-SQL | `t2s_allowed_statements` | `FRACTALSQL_TEXT_TO_SQL_ALLOWED_STATEMENTS` (DuckDB) |
| Text-to-SQL review pass | `text_to_sql_use_review` | `fractalsql.text_to_sql_use_review` | `t2s_use_review` | — no text-to-SQL | `t2s_use_review` | `FRACTALSQL_TEXT_TO_SQL_USE_REVIEW` (DuckDB) |
| Running model-written queries (`off`, `on`, `strict`) | `auto_execute` (SQLite, DuckDB) | `fractalsql.auto_execute` | `auto_execute` | `auto-execute` (`off`, `on`) | `druid.fractalsql.auto_execute` | `FRACTALSQL_AUTO_EXECUTE` (DuckDB) |
| Enterprise library | `enterprise_lib` | `fractalsql.enterprise_lib` | `enterprise_lib` | `enterprise_lib` | `enterprise_lib` | `FRACTALSQL_ENTERPRISE_LIB` |
| Ledger file | — the ledger is a table (SQLite) or held in memory (DuckDB) | — the ledger is a table | `enterprise_ledger_path` | `enterprise_ledger_path` | `enterprise_ledger_path` | `FRACTALSQL_ENTERPRISE_LEDGER_PATH` |
| Ledger authentication key (a secret) | `enterprise_ledger_key` (SQLite); — DuckDB holds the ledger in memory | `fractalsql.enterprise_ledger_key` | `enterprise_ledger_key` | `enterprise_ledger_key` | `enterprise_ledger_key` | `FRACTALSQL_ENTERPRISE_LEDGER_KEY` |
| Require the library's signature | `enterprise_require_signature` (DuckDB: can only be turned on) | `fractalsql.enterprise_require_signature` | `enterprise_require_signature` | `enterprise_require_signature` | `enterprise_require_signature` | `FRACTALSQL_ENTERPRISE_REQUIRE_SIGNATURE` |
| Ledger retention (`fade` or `exact`) | `ledger_retention` | `fractalsql.ledger_retention` | environment of `fractalsqld` | environment of `fractalsqld` | environment of `fractalsqld` | `FRACTALSQL_LEDGER_RETENTION` |
| Ledger size cap | `ledger_max_rows` (SQLite, rows; 0 = unbounded) or `ledger_max_bytes` (DuckDB, bytes; 0 = unbounded) | `fractalsql.ledger_max_rows` (rows) | environment of `fractalsqld`: `FRACTALSQL_LEDGER_MAX_BYTES` (bytes, default 1 GiB; 0 = unbounded) | environment of `fractalsqld`: `FRACTALSQL_LEDGER_MAX_BYTES` | environment of `fractalsqld`: `FRACTALSQL_LEDGER_MAX_BYTES` | `FRACTALSQL_LEDGER_MAX_BYTES` |
| Partial agent results | `agent_partial_reasoning_fail` (SQLite and DuckDB) | `fractalsql.agent_partial_reasoning_fail` | `fractal_agent_partial_fail(session, 'on')` | `agent-partial-reasoning-fail` | the request argument `partial` | — |
| Agents search through an index (`off`, `on`, `auto`) | `agent_use_index` | `fractalsql.agent_use_index` | `agent_use_index` | `agent-use-index` (`no`, `yes`, `auto`) | `druid.fractalsql.agent_use_index` | `FRACTALSQL_AGENT_USE_INDEX` (DuckDB) |
| Smallest table `auto` uses an index for (not used on MariaDB, where `auto` scans exactly until it calibrates an index) | `agent_index_min_rows` | `fractalsql.agent_index_min_rows` | `agent_index_min_rows` | `agent-index-min-rows` | `druid.fractalsql.agent_index_min_rows` | `FRACTALSQL_AGENT_INDEX_MIN_ROWS` (DuckDB) |
| Longest text cell an agent passes to the model | `agent_context_row_bytes` | `fractalsql.agent_context_row_bytes` | `agent_context_row_bytes` | — the total is capped at 1 MiB | `druid.fractalsql.agent_context_row_bytes` | `FRACTALSQL_AGENT_CONTEXT_ROW_BYTES` (DuckDB) |
| Work one call may do (search, subset, periodogram, fingerprint, geometry) | environment of the application | environment of the PostgreSQL server | `fractalsqld.conf`: `search_work_limit`, `subset_work_limit`, `periodogram_samples_limit`, `fingerprint_work_limit`, `geometry_work_limit` | environment of the Valkey server | `fractalsqld.conf`: `search_work_limit`, `subset_work_limit`, `periodogram_samples_limit`, `fingerprint_work_limit`, `geometry_work_limit` | `FRACTALSQL_SEARCH_WORK_LIMIT`, `FRACTALSQL_SUBSET_WORK_LIMIT`, `FRACTALSQL_PERIODOGRAM_SAMPLES_LIMIT`, `FRACTALSQL_FINGERPRINT_WORK_LIMIT`, `FRACTALSQL_GEOMETRY_WORK_LIMIT` |

Values that name an on/off choice accept `on`, `off`, `1`, `0`, `true`, `false`, `yes` and `no` everywhere they are a setting. `fractal_config_keys()` (where the host has it) lists the keys the running build knows.

---

## 🔒 Security & Governance

### The Sovereign Guardrail: Dedicated Roles
The `/fractalsql` endpoints do not apply Druid's datasource permissions, so expose them only to callers you trust with everything the cluster holds, and read [Security on a cluster with authentication](druid-integration.md#26-security-on-a-cluster-with-authentication). Config path keys must be absolute with no traversal
segments, enforced by strict validation when `fractalsqld` loads its configuration.

Never expose more of the cluster to a reasoning call than the LLM needs. A restricted-datasource pattern works well: put the LLM-facing columns in a datasource of their own and point `/fractalsql/schema-context` at it, rather than at the base datasources.

### Row-Level Security (RLS)
The extension's own queries do not run as the connecting user, so do not rely on Druid's row-level policies to separate tenants here. Keep each tenant's data on a separate cluster, or keep callers away from the `/fractalsql` endpoints.

### Prompt Injection (OWASP LLM01)
The plugin prepends a baseline anti-injection instruction to every system message as a best-effort mitigation. No system-prompt instruction can fully prevent prompt injection from untrusted context, since the model still can't reliably distinguish instructions from data. Treat it as raising the bar, not closing the door. The real defense is architectural: restricting what a reasoning call can read (above), and treating every LLM response as untrusted output, never executed as SQL (see the checklist below). To replace the baseline instruction, set `FSQL_REASONING_HTTP_SYSTEM_PROMPT`.

---

## 📋 Production Checklist

- [ ] **Plugin Path**: the `reasoning_plugin` config value is absolute, contains no `..`, and is readable by the `fractalsqld` user.
- [ ] **Service Configuration**: `fractalsqld.conf` and `hmac.key` are not readable by other users (the conf contains `reasoning_token` in plain text), and `allowed_uids` lists only the users that run Druid.
- [ ] **Access Model**: only callers trusted with the whole cluster can reach `/fractalsql`.
- [ ] **Isolation**: tenant-sensitive data is not on a cluster whose `/fractalsql` callers must not see it.
- [ ] **Egress Review**: Cloud endpoints' DPA/BAA have been reviewed for the specific data classification.
- [ ] **Environment**: `FSQL_REASONING_HTTP_AUTH_TYPE` is correctly exported to the `fractalsqld` process environment (not just the config file).
- [ ] **Output Safety**: LLM responses are treated as untrusted display text and never executed as SQL.
