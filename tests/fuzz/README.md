<p align="center">
  <img src="../../FractalSQLforDruid.jpg" alt="FractalSQL for Apache Druid" width="720">
</p>

# Fuzzing

Fuzzing covers the two places that parse bytes they do not control: the MCP
server's request handling, and the daemon. Nothing here needs a Druid cluster.

## The MCP server's targets

`mcp/src/test/java/.../mcp/Fuzz.java` runs one target at a time.

| Target | What it mutates | Seeds |
| --- | --- | --- |
| `vectors` | Vector text and packed vectors, hexadecimal arguments, JSON text (which must read back as it was written), and error-text secret redaction. | `corpus_mcp_vectors/` |
| `jsonrpc` | The messages both transports hand to the server, with every tool registered and no Druid listening. | `corpus_mcp_jsonrpc/` |

A refusal with the server's own error is not a finding. Any other exception, or a reply that is not one JSON document,
is: the run prints the seed and writes the input to `mcp/build/crash-<target>`.

## The daemon

`service/jvm/src/test/java/.../daemon/Fuzz.java` mutates what the daemon reads
without having chosen it: vector, corpus, index and parameter text, statements to
be checked, audit records, the configuration file, request payloads as they
arrive after authentication, and the ledger file and its head. It runs the
daemon's own classes. A documented refusal is not a finding; any other
exception, thrown or logged, is, and the run prints the seed and the input.

```
make -C service jvm-fuzz SECS=600              # a new seed each run
make -C service jvm-fuzz SECS=60 SEED=12345    # a run to repeat
```

`corpus_udf/` holds calls, one per file, which `service/tests/fuzz_corpus_replay.py`
replays through a running daemon (gate 17). `service/tests/workout.py` writes it
when `FSQL_WORKOUT_DUMP_CORPUS` names a directory:

```
FSQL_WORKOUT_DUMP_CORPUS=tests/fuzz/corpus_udf \
    python3 service/tests/workout.py SOCKET KEYFILE
```

## Building and running

`build_test.sh --fuzz` runs the MCP targets for `FSQL_FUZZ_SECS` (30 by default) seconds each, then mutates the daemon's
inputs for four times that.

```
./build_test.sh --fuzz
FSQL_FUZZ_SECS=600 ./build_test.sh --fuzz
make -C mcp fuzz TARGET=jsonrpc SECS=600 SEED=12345    # one target, a run to repeat
```

## Seed corpora

Each `corpus_mcp_<target>/` directory holds seed files. Every file is replayed first, then used as a starting point for
mutation. A run does not write to the directory.
