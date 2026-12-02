# Deprecated: the C++ MCP server

The MCP server is now the Java program in [`mcp/`](../). This directory keeps the earlier C++17 implementation for
reference. It is **not built, tested or shipped**, and it receives no fixes or new tools.

| Path | What it is |
| --- | --- |
| `src/`, `vendor/`, `Makefile` | the server and its vendored JSON parser |
| `tests/` | the programs that exercised its internals: probes, libFuzzer targets and the static-analysis baseline |

`make` here still builds it (g++ or clang 11 or newer, and OpenSSL's development files). The scripts in `tests/` are
kept as they were and refer to the paths they had before the move.

## Differences in the Java server

Tools, parameters, results, resources, prompts, command-line flags, settings and the two lock files are the same. These
differ:

- It needs a Java 17 or newer runtime and no OpenSSL. It starts more slowly and uses more memory.
- The client tag in log lines is derived differently, so tags do not match across the two.
- On the stdio transport a termination signal finishes the calls in progress and exits with status 0.
- `SSL_CERT_FILE` names the certificates to trust for Druid; `SSL_CERT_DIR` is not read.
- The detail text of TLS and certificate errors comes from the Java runtime.
- A message about a schema lock mismatch no longer mentions a filtered tool surface.
- A floating-point result can, rarely, be written with a different shortest form of the same value.
- It does not turn to `/fractalsql/call` when a cluster with authorization closes a function to queries, so the tools
  behind those functions fail there.
