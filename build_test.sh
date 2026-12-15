#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
#
# build_test.sh: the validation gate runner for fractalsql-druid. It mirrors what CI runs, so a
# local run and a CI run are the same run. Gates are numbered, each prints PASS / FAIL / SKIP lines,
# and the script exits non-zero if any assertion failed.
#
#   ./build_test.sh                  every gate that can run here (Docker gates are skipped without Docker)
#   ./build_test.sh --list           print the gate matrix
#   ./build_test.sh --quick          the gates that need no Docker and finish in about a minute
#   ./build_test.sh --gate 04,05     run only these gates
#   ./build_test.sh --no-docker      skip the gates that start the Druid stack
#   ./build_test.sh --llm URL        use this OpenAI-compatible endpoint for the stack gates instead of the mock
#                                    (set FSQLD_REASONING_MODEL and FSQLD_EMBED_MODEL; FSQLD_THINK defaults to low)
#   ./build_test.sh --keep           leave the daemon and the stack running afterwards
#   ./build_test.sh --asan | --ubsan | --tsan    run the daemon and MCP gates with the Java programs' assertions on (the daemon
#                                    and the MCP server are Java, so there is no native code for a sanitizer to instrument)
#   ./build_test.sh --coverage       JaCoCo over the same gates, then a report for src (the daemon, its client and the extension) and
#                                    a second one for mcp: lines, functions and branches, against an 80% target (best effort)
#   ./build_test.sh --fuzz           random mutation of what the MCP server and the daemon parse
#                                    (FSQL_FUZZ_SECS per MCP target, default 30; the daemon runs four times that)
#   ./build_test.sh --fault          a provider that hangs, answers garbage, errors or cuts off; a daemon killed mid-call; bad inputs at start
#   ./build_test.sh --profile        peak memory of the MCP server under the protocol, limit and every-tool suites
#
# What is tested
#   * fractalsqld: the wire protocol, recorded reference answers, configuration, security, the ledger, behaviour under load and
#     failure.
#   * The four reasoning contexts (chat, text-to-SQL, review, embed), by checking what each sends to a
#     deterministic mock provider.
#   * The enterprise tier: signature checking, the ledger, the dormant path. Without the licensed library in include/common,
#     a stand-in built from service/tests/enterprise-standin takes its place.
#   * The extension: unit tests, packaging, and (with Docker) the real Druid cluster.
#   * The MCP server: the tool table and its locks, the alignment contract, the protocol, and (with
#     Docker) every tool family against the live cluster.
#
# Each gate is held to a short wall-clock budget; the gate's elapsed time is printed beside its verdict.

set -u
cd "$(dirname "$0")"
ROOT="$PWD"

# Resource fence. Run the whole harness inside a transient cgroup scope so no gate (a sanitizer build, the 9-database `multi`
# lifecycle mode, an OOM sweep) can take the host down: memory is capped (swap off, so it OOM-kills inside the fence instead of
# thrashing the guest), CPU leaves one core free, and the group sits at low CPU weight. Needs Linux + systemd --user; anywhere
# else, or with FSQL_NO_CGROUP=1, it is skipped. Tune with FSQL_MEM_MAX (e.g. 3G; default 55% of RAM) and FSQL_CPU_QUOTA
# (percent of one CPU; default (CPUs-1)*100).
if [ -z "${FSQL_FENCED:-}" ] && [ "${FSQL_NO_CGROUP:-0}" != 1 ] && [ "$(uname -s)" = Linux ] \
   && command -v systemd-run >/dev/null 2>&1 && systemctl --user is-system-running >/dev/null 2>&1; then
  _ncpu="$(nproc 2>/dev/null || echo 1)"
  _memkb="$(awk '/^MemTotal:/{print $2}' /proc/meminfo)"
  _mem="${FSQL_MEM_MAX:-$(( _memkb * 55 / 100 / 1024 ))M}"
  _cpu="${FSQL_CPU_QUOTA:-$(( (_ncpu > 1 ? _ncpu - 1 : 1) * 100 ))%}"
  case "$_cpu" in *%) ;; *) _cpu="$_cpu%" ;; esac
  export FSQL_FENCED=1
  exec systemd-run --user --scope --quiet -p MemoryMax="$_mem" -p MemorySwapMax=0 -p CPUQuota="$_cpu" -p CPUWeight=20 \
    -p TasksMax=4096 -- "$ROOT/build_test.sh" "$@"
fi
ART="${FSQL_TEST_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/fsql-druid-test.XXXXXX")}"
mkdir -p "$ART"
NICE="nice -n 15"
command -v ionice >/dev/null 2>&1 && NICE="ionice -c2 -n7 nice -n 15"

PASS=0; FAIL=0; SKIP=0
ONLY=""; NO_DOCKER=0; QUICK=0; KEEP=0; LLM_URL=""; LIST=0; SAN=""; COV=0; MODE=""
while [ $# -gt 0 ]; do
  case "$1" in
    --list) LIST=1;;
    --quick) QUICK=1; NO_DOCKER=1;;
    --gate) ONLY="$2"; shift;;
    --no-docker) NO_DOCKER=1;;
    --keep) KEEP=1;;
    --llm) LLM_URL="$2"; shift;;
    --asan) SAN=asan;;
    --ubsan) SAN=ubsan;;
    --tsan) SAN=tsan;;
    --coverage) COV=1;;
    --fuzz) MODE=fuzz;;
    --fault) MODE=fault;;
    --profile) MODE=profile;;
    -h|--help) sed -n 2,40p "$0" | sed -n '/^set -u/q;p'; exit 0;;
    *) echo "unknown option: $1" >&2; exit 2;;
  esac
  shift
done

# Instrumented modes: --asan / --ubsan / --tsan / --coverage run the gates in a private copy of the tree (the copy re-runs this
# script with FSQL_NATIVE=1). Under a sanitizer mode the daemon and the MCP server run with assertions on, and under coverage with
# the JaCoCo agent.
SAN="${FSQL_SAN:-$SAN}"; COV="${FSQL_COV:-$COV}"; NATIVE="${FSQL_NATIVE:-0}"
[ -n "$SAN" ] && export FSQL_MCP_JAVA_OPTS="${FSQL_MCP_JAVA_OPTS:-} -ea -esa"

pass() { PASS=$((PASS+1)); echo "PASS  $*"; }
fail() { FAIL=$((FAIL+1)); echo "FAIL  $*"; }
skip() { SKIP=$((SKIP+1)); echo "SKIP  $*"; }
check() { # check "name" command...
  local name="$1"; shift
  if "$@" >"$ART/last.out" 2>&1; then pass "$name"; else fail "$name"; sed 's/^/      /' "$ART/last.out" | tail -8; fi
}
check_retry() { # check_retry "name" command...   as check, but a failure is tried once more: for steps that depend on a package mirror, a model or the host keeping up
  local name="$1"; shift
  if "$@" >"$ART/last.out" 2>&1; then pass "$name"; return; fi
  cp "$ART/last.out" "$ART/first-attempt.out"; echo "      retrying once: $name"; tail -4 "$ART/first-attempt.out" | sed 's/^/      /'
  sleep 20
  check "$name" "$@"
}
mvn_check() { # mvn_check "name" mvn arguments...   as check, but the run is tried again when the package repository rate-limits
             # it: the wait grows with each attempt, and the update of anything the last attempt could not fetch is forced.
             # A cold repository is a crawl through every artifact, so each attempt is slow; the retries are for the
             # window in which the repository refuses to serve, not for a build that is broken.
             # The last attempt asks the mirror instead: Central refuses a runner that asks for a lot at once,
             # and that refusal can outlast any wait.
  local name="$1"; shift
  local attempt pause=60
  for attempt in 1 2 3; do
    case "$attempt" in
      1) (cd druid-extension && $NICE mvn -q -B "$@") >"$ART/mvn.out" 2>&1 && { pass "$name"; return; } ;;
      2) (cd druid-extension && $NICE mvn -q -B -U "$@") >"$ART/mvn.out" 2>&1 && { pass "$name"; return; } ;;
      *) (cd druid-extension && $NICE mvn -q -B -U -s "$MIRROR_SETTINGS" "$@") >"$ART/mvn.out" 2>&1 && { pass "$name"; return; } ;;
    esac
    cp "$ART/mvn.out" "$ART/mvn-first.out"
    [ "$attempt" = 3 ] && break
    if [ "$attempt" = 2 ]; then
      echo "      Central is refusing this runner; asking the mirror instead"
    else
      echo "      the build did not fetch everything; trying again in ${pause}s"
    fi
    tail -4 "$ART/mvn-first.out" | sed 's/^/      /'
    sleep "$pause"; pause=$((pause * 3))
  done
  fail "$name"; sed 's/^/      /' "$ART/mvn.out" | tail -8
}
expect_fail() { # expect_fail "name" command...   the command must exit non-zero
  local name="$1"; shift
  if "$@" >"$ART/last.out" 2>&1; then fail "$name (it succeeded)"; else pass "$name"; fi
}
have() { command -v "$1" >/dev/null 2>&1; }

# ---------------------------------------------------------------------------------------------
# Helpers: the mock provider and a daemon under test
# ---------------------------------------------------------------------------------------------
MOCK_PORT="${FSQL_TEST_MOCK_PORT:-18765}"
MOCK_PID=""
mock_start() {
  : > "$ART/mock.log"
  # a free port, so a leftover process from another run can never answer for this one
  MOCK_PORT="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')"
  python3 service/tests/mock_llm.py "$MOCK_PORT" "$ART/mock.log" >/dev/null 2>&1 &
  MOCK_PID=$!
  for _ in $(seq 1 30); do (exec 3<>"/dev/tcp/127.0.0.1/$MOCK_PORT") 2>/dev/null && return 0; sleep 0.2; done
  return 1
}
mock_stop() { [ -n "$MOCK_PID" ] && kill "$MOCK_PID" 2>/dev/null; MOCK_PID=""; }

DPID=""
DAEMON_WRAP=""   # a program the daemon is started through (the file-size case in gate 30)
D="$ART/d"
FSQLD="$ROOT/service/build/fractalsqld"   # starts the jar below; FSQLD_JAVA_OPTS adds JVM options
FSQLD_JAR="$ROOT/service/build/jvm/fractalsqld.jar"
FSQLCTL="$ROOT/service/build/fsqlctl"
PLUGIN="$ROOT/include/common/fractalsql-reasoning-http.jar"
MIRROR_SETTINGS="$ROOT/scripts/ci/maven-mirror-settings.xml"   # where Maven asks when Central refuses
ENTLIB="$ROOT/include/common/libfractalsql-enterprise-sovereign-java.jar"
# JVM options for the daemons under test. The ones the operator set and the sanitizer flags are shared: the
# daemon in the container reads FSQLD_JAVA_OPTS as well. The coverage agent is not shared: its jar is on this
# machine, so it is given to the daemon this harness starts and to nothing else.
SHARED_JAVA_OPTS="${FSQLD_JAVA_OPTS:-}"
[ -n "$SAN" ] && SHARED_JAVA_OPTS="$SHARED_JAVA_OPTS -ea -esa"
DAEMON_JAVA_OPTS="$SHARED_JAVA_OPTS"
[ "$COV" = 1 ] && [ -n "${FSQL_DAEMON_AGENT:-}" ] && DAEMON_JAVA_OPTS="$DAEMON_JAVA_OPTS $FSQL_DAEMON_AGENT"
export FSQLD_JAVA_OPTS="$SHARED_JAVA_OPTS"

# daemon_conf FILE [extra lines...]: a config that points at the mock provider
daemon_conf() {
  local f="$1"; shift
  mkdir -p "$D"; umask 077
  [ -f "$D/hmac.key" ] || openssl rand -hex 32 > "$D/hmac.key"
  {
    echo "socket_path = $D/d.sock"
    echo "hmac_key_file = $D/hmac.key"
    echo "allowed_uids = $(id -u)"
    echo "reasoning_plugin = $PLUGIN"
    echo "reasoning_url = http://127.0.0.1:$MOCK_PORT/v1/chat/completions"
    echo "reasoning_model = mock-chat"
    echo "reasoning_allow_plaintext = true"
    echo "embed_url = http://127.0.0.1:$MOCK_PORT/v1/embeddings"
    echo "embed_model = mock-embed"
    for l in "$@"; do echo "$l"; done
  } > "$f"
}

# daemon_start CONF [ENV=VAL...]
daemon_start() {
  local conf="$1"; shift
  rm -f "$D/d.sock"; : > "$D/daemon.log"
  # The options come first, so a caller that sets its own (the heap of the starved daemon) wins.
  env FSQLD_JAVA_OPTS="$DAEMON_JAVA_OPTS" "$@" $NICE $DAEMON_WRAP "$FSQLD" -c "$conf" >"$D/daemon.log" 2>&1 &
  DPID=$!
  for _ in $(seq 1 150); do [ -S "$D/d.sock" ] && return 0; kill -0 "$DPID" 2>/dev/null || return 1; sleep 0.2; done
  return 1
}
# A stack trace in the daemon's log is an exception nobody handled.
uncaught() { grep -qE '^Exception in thread|^[[:space:]]+at [a-zA-Z_$][a-zA-Z0-9_$.]*[(/]' "$1" 2>/dev/null; }
# Stopping a daemon also looks at what it logged. OOM_EXPECTED=1 while a gate starves the daemon of memory: a thread
# can then run out before any code of the daemon's is there to catch it.
OOM_EXPECTED=""
daemon_stop() {
  [ -n "$DPID" ] && { kill "$DPID" 2>/dev/null; wait "$DPID" 2>/dev/null; }
  DPID=""; rm -f "$D/d.sock"
  if uncaught "$D/daemon.log" && { [ -z "$OOM_EXPECTED" ] \
       || grep -E '^Exception in thread|^Exception: ' "$D/daemon.log" | grep -qv 'java\.lang\.OutOfMemoryError'; }; then
    fail "the daemon logged an uncaught exception"; grep -E -B3 -A10 '^Exception in thread|^[[:space:]]+at ' "$D/daemon.log" | head -30 | sed 's/^/      /'
  fi
}
ctl() { FSQLCTL_SOCKET="$D/d.sock" FSQLCTL_KEY="$D/hmac.key" "$FSQLCTL" "$@"; }

cleanup() {
  daemon_stop; mock_stop
  if [ "$KEEP" = 0 ] && [ "${STACK_UP:-}" = 1 ]; then stack_down; fi
}
trap cleanup EXIT

# ---------------------------------------------------------------------------------------------
# Gates
# ---------------------------------------------------------------------------------------------
gate_01_build_daemon() {
  # The daemon, its command-line client and their launchers build clean (javac -Werror).
  check "make the daemon and fsqlctl" $NICE make -C service all
  check "fractalsqld built" test -x "$FSQLD"
  check "fsqlctl built" test -x "$FSQLCTL"
}

gate_02_build_jvm() {
  check "make jvm (the daemon's jar)" $NICE make -C service jvm
  check "daemon jar built" test -f "$FSQLD_JAR"
  check "the jar names its main class" bash -c "unzip -p '$FSQLD_JAR' META-INF/MANIFEST.MF | grep -q 'Main-Class: com.fractalsqlabs.fractalsql.daemon.Fsqld'"
  check "the engine jar sits beside it" test -f "$ROOT/service/build/jvm/libfractalsql-community-sovereign-java.jar"
  check "the daemon jar carries no native code" bash -c "unzip -Z1 '$FSQLD_JAR' | grep -q . && ! unzip -Z1 '$FSQLD_JAR' | grep -qE '\.(so|dylib|dll|jnilib)$|^native/'"
  check "the engine and provider jars in include/common match their checksums" bash -c "cd include/common && python3 -I - <<'PY'
import hashlib
for line in open('.artifacts.sha256'):
    digest, name = line.split()
    assert hashlib.sha256(open(name, 'rb').read()).hexdigest() == digest, name
PY"
}

gate_03_jvm_selftest() {
  check "the settings table in the reasoning-setup guide names every configuration key" python3 -I tests/check_config_docs.py "$ROOT"
  check "every function call in the guides gives the arguments Druid accepts" python3 -I tests/check_doc_calls.py "$ROOT"
  check "the version, in every file that carries it, agrees" python3 -I tests/check_version_consistency.py "$ROOT"
  check "server self-test (frames, HMAC vector, cache, config)" $NICE make -C service jvm-test
}

gate_04_protocol() {
  mock_start || { fail "mock provider did not start"; return; }
  daemon_conf "$D/c.conf"
  if daemon_start "$D/c.conf"; then
    check "ping and key check" ctl check
    check "client arguments, output and exit statuses" python3 service/tests/ctl_surface.py "$FSQLCTL" "$D/d.sock" "$D/hmac.key"
    check "protocol conformance" python3 service/tests/conformance.py "$D/d.sock" "$D/hmac.key" "$D/daemon.log"
  else fail "the daemon did not start"; tail -5 "$D/daemon.log"; fi
  daemon_stop; mock_stop
}

gate_05_mutation() {
  # Random mutation of what the daemon parses: requests on the wire, argument text, the config file, the ledger.
  # The finding the fuzzer keeps is written beside the run's other output, so it survives the log.
  FSQL_FUZZ_FINDING="$ART/fuzz-finding.log" \
    check "twenty seconds of mutated input: only documented refusals" $NICE make -C service jvm-fuzz SECS="${FSQL_MUTATION_SECS:-20}" SEED="${FSQL_MUTATION_SEED:-20261127}"
}

gate_06_reference() {
  # Deterministic calls answer with exactly the recorded bytes.
  daemon_conf "$D/p.conf"
  if daemon_start "$D/p.conf"; then
    check "the recorded reference answers, bit for bit" python3 service/tests/reference.py "$D/d.sock" "$D/hmac.key" service/tests/reference_answers.json
  else fail "the daemon did not start"; fi
  daemon_stop
}

gate_07_contexts() {
  # Four reasoning contexts, checked against what each sends to the provider, in all three chat
  # modes. The chat mode is the only one that is configurable.
  mock_start || { fail "mock provider did not start"; return; }
  daemon_conf "$D/x.conf"
  local mode
  for mode in text code json; do
    local envv=("FSQL_X=1"); [ "$mode" != text ] && envv=("FSQL_REASONING_HTTP_RESPONSE_MODE=$mode")
    # the request log is the mock's own; point the checker at it
    : > "$ART/mock.log"
    if daemon_start "$D/x.conf" "${envv[@]}"; then
      check "chat mode $mode: contexts" python3 service/tests/contexts.py "$D/d.sock" "$D/hmac.key" "$ART/mock.log" "$mode"
    else fail "the daemon did not start"; fi
    daemon_stop
  done
  mock_stop
}

gate_08_daemon_config() {
  daemon_conf "$D/ok.conf"
  # a world-readable key file is refused at start
  cp "$D/ok.conf" "$D/perm.conf"; chmod 0644 "$D/hmac.key"
  expect_fail "a world-readable hmac key is refused" timeout 5 "$FSQLD" -c "$D/perm.conf"
  chmod 0600 "$D/hmac.key"
  daemon_conf "$D/range.conf" "t2s_max_attempts = 99"
  expect_fail "t2s_max_attempts outside [1,10] is refused at start" timeout 5 "$FSQLD" -c "$D/range.conf"
  daemon_conf "$D/path.conf" "enterprise_lib = relative/lib.jar"
  expect_fail "a relative enterprise_lib is refused at start" timeout 5 "$FSQLD" -c "$D/path.conf"
  daemon_conf "$D/allow.conf" "t2s_allowed_statements = anything"
  expect_fail "an unknown t2s_allowed_statements value is refused" timeout 5 "$FSQLD" -c "$D/allow.conf"
  # reload: a good edit applies, a bad edit is refused and the running configuration stays
  mock_start
  daemon_conf "$D/r.conf"
  daemon_start "$D/r.conf" || { fail "the daemon did not start"; return; }
  check "reload with no change" ctl reload
  cp "$D/r.conf" "$D/r.good"; echo "t2s_max_attempts = 99" >> "$D/r.conf"
  expect_fail "a reload with a bad provider value is refused" ctl reload
  check "the running configuration is unchanged after a refused reload" bash -c "FSQLCTL_SOCKET='$D/d.sock' FSQLCTL_KEY='$D/hmac.key' '$FSQLCTL' call fractal_t2s_config i:1 | grep -q '\"max_attempts\":2'"
  cp "$D/r.good" "$D/r.conf"; echo "t2s_max_attempts = 4" >> "$D/r.conf"
  check "a good reload applies" ctl reload
  check "the new value is live" bash -c "FSQLCTL_SOCKET='$D/d.sock' FSQLCTL_KEY='$D/hmac.key' '$FSQLCTL' call fractal_t2s_config i:1 | grep -q '\"max_attempts\":4'"
  daemon_stop; mock_stop
}

gate_09_daemon_security() {
  daemon_conf "$D/s.conf" "max_connections = 3" "idle_timeout_secs = 2"
  daemon_start "$D/s.conf" || { fail "the daemon did not start"; return; }
  check "security: refusals, limits and idle timeout" python3 service/tests/security.py "$D/d.sock" "$D/hmac.key"
  # the socket carries no access for others, and the private directory it was bound in is gone
  check "the daemon socket is owner and group only, with no staging directory left" \
    bash -c "m=\$(stat -c %a '$D/d.sock' 2>/dev/null || stat -f %Lp '$D/d.sock'); [ \"\$m\" = 660 ] && [ -z \"\$(ls -d '$D'/.fsqld-* 2>/dev/null)\" ]"
  daemon_stop
  # a uid that is not on the allow-list is refused
  daemon_conf "$D/u.conf"; sed -i "s/^allowed_uids = .*/allowed_uids = 65534/" "$D/u.conf"
  daemon_start "$D/u.conf" || { fail "the daemon did not start"; return; }
  expect_fail "a caller whose uid is not allowed is refused" ctl ping
  daemon_stop
  # The text-to-SQL policy table: every case in tests/svc/t2s_policy_cases.py, against the
  # documented rules, in both of the daemon's allowed-statement modes.
  local pmode
  for pmode in select select_insert_update; do
    daemon_conf "$D/pol.conf"
    daemon_start "$D/pol.conf" "FRACTALSQL_TEXT_TO_SQL_ALLOWED_STATEMENTS=$pmode" || { fail "the daemon did not start (text-to-SQL policy)"; continue; }
    check "the text-to-SQL policy table ($pmode): every case matches the documented rules" python3 service/tests/t2s_policy.py "$D/d.sock" "$D/hmac.key" "$pmode"
    daemon_stop
  done
  # The two surfaces that call a model, against a provider that answers what it is told: generate returns the fenced block's
  # interior; review reads the verdict off the front of the answer (the word PASS, not the letters).
  check "text-to-SQL generate and review against a scripted provider" python3 service/tests/t2s_surfaces.py "$FSQLD" "$PLUGIN" "$D/hmac.key"
}

# The enterprise library the enterprise gates run against: the real one when include/common has it, otherwise the stand-in
# (service/tests/enterprise-standin, built here). Sets ENT_USE (its path), ENT_KIND (real | mock) and ENT_CONF (extra daemon-conf
# words: the stand-in is unsigned, so the signature requirement is switched off for it). The stand-in answers the same calls but
# not the real ledger's content, so the checks that need the real library test ENT_KIND.
ENT_USE=""; ENT_KIND=real; ENT_CONF=""
standin_build() { bash service/tests/enterprise-standin/build.sh "$1" "${2:-full}"; }
ent_resolve() {
  if [ -f "$ENTLIB" ]; then ENT_USE="$ENTLIB"; ENT_KIND=real; ENT_CONF=""; return 0; fi
  mkdir -p "$D/standin"
  ENT_USE="$D/standin/ent.jar"; ENT_KIND=mock; ENT_CONF="enterprise_require_signature = false"
  [ -f "$ENT_USE" ] || standin_build "$ENT_USE" 2>"$D/standin/build.log" \
    || { cat "$D/standin/build.log" >&2; fail "the stand-in enterprise library did not build"; return 1; }
  return 0
}

gate_10_enterprise() {
  ent_resolve || return
  daemon_conf "$D/e.conf" "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = $D/ledger.dat"
  rm -f "$D"/ledger.dat*
  daemon_start "$D/e.conf" || { fail "the daemon did not start"; return; }
  check "the enterprise library ($ENT_KIND) loads" ctl call fractal_ledger_flush i:1
  check "audit_log writes" ctl call fractal_audit_log s:test_event 's:{"n":1}' i:1 s:ci
  check "the chain verifies" bash -c "FSQLCTL_SOCKET='$D/d.sock' FSQLCTL_KEY='$D/hmac.key' '$FSQLCTL' call fractal_ledger_verify i:1 | grep -q '\"ok\":true'"
  daemon_stop
  # a tampered signature is refused; no library is dormant, not a crash
  mkdir -p "$D/t"; cp "$ENT_USE" "$D/t/ent.jar"; head -c 64 /dev/urandom > "$D/t/ent.jar.sig"
  daemon_conf "$D/t.conf" "enterprise_lib = $D/t/ent.jar" "enterprise_ledger_path = $D/ledger2.dat"
  daemon_start "$D/t.conf" || { fail "the daemon did not start"; return; }
  expect_fail "a tampered signature is refused" ctl call fractal_ledger_flush i:1
  check "the refusal names the signature" grep -q "signature" "$D/daemon.log"
  daemon_stop
  daemon_conf "$D/n.conf"
  daemon_start "$D/n.conf" || { fail "the daemon did not start"; return; }
  expect_fail "with no library the ledger is dormant" ctl call fractal_ledger_flush i:1
  check "the daemon is still up after a dormant call" ctl ping
  daemon_stop
}

gate_11_extension() {
  if ! have mvn; then skip "mvn not installed"; return; fi
  mvn_check "extension unit tests" test ${FSQL_DRUID_VERSION:+-Ddruid.version=$FSQL_DRUID_VERSION}
  mvn_check "extension package" clean package -DskipTests ${FSQL_DRUID_VERSION:+-Ddruid.version=$FSQL_DRUID_VERSION}
  local jar; jar="$(ls druid-extension/target/fractalsql-druid-*.jar 2>/dev/null | head -1)"
  check "the engine jar in include/common matches its checksum" bash -c "cd include/common && python3 - <<'PY'
import hashlib
for line in open('.artifacts.sha256'):
    digest, name = line.split()
    assert hashlib.sha256(open(name, 'rb').read()).hexdigest() == digest, name
PY"
  # Without a jar there is nothing to look inside: say so, rather than report a missing file as a broken jar.
  if [ -z "$jar" ]; then fail "the extension jar was built (no jar in druid-extension/target)"; return; fi
  check "the jar carries the engine's Java classes" bash -c "unzip -Z1 '$jar' | grep -q 'fractalsql/core/CoreContext.class'"
  check "the jar carries no native code" bash -c "unzip -Z1 '$jar' | grep -q . && ! unzip -Z1 '$jar' | grep -qE '\.(so|dylib|dll|jnilib)$|^native/'"
  check "the jar carries the daemon client" bash -c "unzip -Z1 '$jar' | grep -q 'FsqClient.class'"
  check "the jar carries no HTTP provider client of its own" bash -c "! unzip -Z1 '$jar' | grep -q 'ReasoningHttp'"
}

gate_12_mcp_build() {
  check "make the MCP server (javac, every warning an error)" $NICE make -C mcp
  check "the MCP server reports its version" bash -c "mcp/fractalsql-druid-mcp --version | grep -q '^2\\.'"
  # The manifest records the tool table; the count is checked against it rather
  # than written down here, so a release that adds tools does not have to
  # change a number in this file (and a stale number cannot fail the build).
  local n want
  n="$(mcp/fractalsql-druid-mcp --list-tools | wc -l)"
  want="$(python3 -c "import json; print(len(json.load(open('mcp/manifest.json'))['tools']))")"
  check "the tool table matches the manifest ($want tools)" test "$n" -eq "$want"
  check "the server carries no native code" bash -c "! unzip -Z1 mcp/fractalsql-druid-mcp 2>/dev/null | grep -qE '\\.(so|dylib|dll)$' && head -c 9 mcp/fractalsql-druid-mcp | grep -q '^#!/bin/sh'"
}

gate_13_mcp_locks() {
  local bin=mcp/fractalsql-druid-mcp tmp="$ART/locks"; mkdir -p "$tmp"
  cp mcp/.mcp-schema-lock "$tmp/schema.before"
  (cd mcp && ../$bin --write-schema-lock --schema-lock-path "$tmp/schema.after") >/dev/null 2>&1
  check "the schema lock matches the published tool table" cmp "$tmp/schema.before" "$tmp/schema.after"
  cp mcp/.mcp-safety-annotations-lock "$tmp/safety.before"
  check "the safety-annotations lock is present and non-empty" test -s "$tmp/safety.before"
  check "the manifest lists the tool table" python3 -c "import json,sys; d=json.load(open('mcp/manifest.json')); sys.exit(0 if len(d.get('tools',d))>0 else 1)"
}

gate_14_mcp_contract() {
  local checker="$ROOT/../fractalsql-align/fractalsql-align-check.py"
  if [ ! -f "$checker" ]; then skip "the alignment checker is not beside this repository"; return; fi
  check "the MCP surface matches the alignment contract" python3 "$checker" --repo druid
}

gate_15_mcp_protocol() {
  check "MCP protocol (offline): initialize, tools, annotations, schemas" python3 mcp/tests/druid_mcp_offline.py mcp/fractalsql-druid-mcp
}

gate_29_mcp_mock() {
  [ -x mcp/fractalsql-druid-mcp ] || { fail "build the MCP server first (gate 12)"; return; }
  check "MCP against a stand-in Druid: every tool, then each way the engine or its proxy fails" python3 -I mcp/tests/mcp_mock_sweep.py mcp/fractalsql-druid-mcp
  check "MCP over HTTP: credential policy files in every shape, a hot reload, headers and body disagreeing, framing and limits" python3 -I mcp/tests/mcp_http_edges.py mcp/fractalsql-druid-mcp
  check "MCP cancel scoping: a cancel from one client does not reach another client's call" python3 -I mcp/tests/mcp_cancel_scope.py mcp/fractalsql-druid-mcp
  check "MCP with auto_execute off on the node: running is refused, asking for the SQL is not" python3 -I mcp/tests/mcp_auto_execute_off.py mcp/fractalsql-druid-mcp
  check "MCP valid calls: each argument-dependent path in the adapters and the Druid client, against the stand-in Druid" python3 -I mcp/tests/mcp_valid_calls.py mcp/fractalsql-druid-mcp
  check "MCP to a Druid over TLS (certificate not checked, untrusted, trusted), a plain Druid on https, a reset connection, and error replies" python3 -I mcp/tests/mcp_druid_tls.py mcp/fractalsql-druid-mcp
  check "MCP: a function closed to queries is asked of /fractalsql/call with the same login, and nothing else is" python3 -I mcp/tests/mcp_closed_functions.py mcp/fractalsql-druid-mcp
  check "MCP serving HTTPS with real certificates: each common key form, a chain, TLS 1.2 and 1.3, and pairs it must refuse" python3 -I mcp/tests/mcp_https_server.py mcp/fractalsql-druid-mcp
  check "MCP: a DRUID_URL that does not serve /fractalsql (404 or 405) is warned about once; a 500, a separate DRUID_FRACTALSQL_URL and a healthy endpoint are not" python3 -I mcp/tests/druid_service_warning.py mcp/fractalsql-druid-mcp
}

# A daemon that must either start and keep answering, or refuse to start without crashing.
edge_case() { # edge_case LABEL [ENV=VAL...]   (the config is $D/edge.conf)
  local label="$1"; shift
  if daemon_start "$D/edge.conf" "$@"; then
    local k
    ctl call fractal_ledger_flush i:1 >/dev/null 2>&1
    ctl call fractal_audit_log s:edge 's:{"n":1}' i:1 s:ci >/dev/null 2>&1
    for k in 1 2 3; do ctl call fractal_ledger_verify i:$k >/dev/null 2>&1; done
    ctl call fractal_ledger_truth_count i:1 >/dev/null 2>&1; ctl call fractal_ledger_shadow_count i:1 >/dev/null 2>&1
    ctl call fractal_ledger_load i:1 >/dev/null 2>&1; ctl call fractal_ledger_compact i:1 >/dev/null 2>&1
    check "$label: it starts and keeps answering" ctl ping
  else
    local rc=0; [ -n "$DPID" ] && { wait "$DPID" 2>/dev/null; rc=$?; }; DPID=""
    if [ "$rc" -lt 128 ] && ! uncaught "$D/daemon.log"; then pass "$label: it refuses to start, without crashing"
    else fail "$label: it crashed on start (status $rc)"; head -20 "$D/daemon.log" | sed 's/^/      /'; : > "$D/daemon.log"; fi
  fi
  daemon_stop
}

gate_30_enterprise_edges() {
  # The enterprise ledger's recovery and the signed library's loading, pushed through the cases a crash, a bad disk or a bad install makes:
  # every kind of malformed head file, a byte changed at many places in the chain, and a library, a signature, a temp directory or a ledger
  # path that is wrong. The daemon either answers afterwards or refuses cleanly; it never crashes.
  ent_resolve || return
  mock_start || { fail "mock provider did not start"; return; }
  local i n spec L="$D/edge-ledger.dat"
  daemon_conf "$D/edge.conf" "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = $L"
  rm -f "$D"/edge-ledger.dat* "$D"/pristine.*
  daemon_start "$D/edge.conf" || { fail "daemon did not start (enterprise edges: fresh)"; mock_stop; return; }
  for i in 1 2 3 4 5 6; do ctl call fractal_audit_log s:edge "s:{\"i\":$i}" i:1 s:ci >/dev/null 2>&1; done
  ctl call fractal_ledger_flush i:1 >/dev/null 2>&1
  daemon_stop
  cp "$L" "$D/pristine.dat"; cp "$L.head" "$D/pristine.head" 2>/dev/null
  n="$(python3 service/tests/ledger_damage.py x list)"
  for spec in $(seq -f 'head%g' 0 $((n-1))) flip0 flip4 flip8 flip12 flip16 flip24 flip32 flip48 flip64 flip96 flip128 flip200 flip-1 flip-8 flip-16 flip-33 flip-64 flip-100; do
    rm -f "$L" "$L.head"; cp "$D/pristine.dat" "$L"; [ -f "$D/pristine.head" ] && cp "$D/pristine.head" "$L.head"
    python3 service/tests/ledger_damage.py "$L" "$spec"
    edge_case "enterprise ledger, $spec"
  done
  # the ledger path itself
  mkdir -p "$D/edge-dir"; rm -rf "$D/edge-dir/"*
  daemon_conf "$D/edge.conf" "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = $D/edge-dir"; edge_case "a ledger path that is a directory"
  daemon_conf "$D/edge.conf" "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = /proc/no/such/ledger.dat"; edge_case "a ledger path in a missing directory"
  daemon_conf "$D/edge.conf" "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = $D/$(printf 'x%.0s' $(seq 1 4300)).dat"; edge_case "a ledger path far too long"
  cp "$D/pristine.dat" "$D/edge-open.dat"; chmod 0644 "$D/edge-open.dat"
  daemon_conf "$D/edge.conf" "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = $D/edge-open.dat"; edge_case "a ledger file readable by everyone"
  ln -sf "$D/pristine.dat" "$D/edge-link.dat"
  daemon_conf "$D/edge.conf" "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = $D/edge-link.dat"; edge_case "a ledger path that is a symbolic link"
  # the library and its signature
  local T="$D/lib"; rm -rf "$T"; mkdir -p "$T"
  local bad
  for bad in nosig sigempty sigshort sigzero sigbig sigdir libcut libgarbage libempty; do
    rm -rf "$T/c"; mkdir -p "$T/c"; cp "$ENT_USE" "$T/c/ent.jar"; cp "$ENT_USE.sig" "$T/c/ent.jar.sig" 2>/dev/null
    case "$bad" in
      nosig)     rm -f "$T/c/ent.jar.sig";;
      sigempty)  : > "$T/c/ent.jar.sig";;
      sigshort)  head -c 10 /dev/urandom > "$T/c/ent.jar.sig";;
      sigzero)   head -c 64 /dev/zero > "$T/c/ent.jar.sig";;
      sigbig)    head -c 200000 /dev/urandom > "$T/c/ent.jar.sig";;
      sigdir)    rm -f "$T/c/ent.jar.sig"; mkdir "$T/c/ent.jar.sig";;
      libcut)    head -c 1000 "$ENT_USE" > "$T/c/ent.jar";;
      libgarbage) head -c 40000 /dev/urandom > "$T/c/ent.jar";;
      libempty)  : > "$T/c/ent.jar";;
    esac
    daemon_conf "$D/edge.conf" "enterprise_lib = $T/c/ent.jar" "enterprise_ledger_path = $D/edge-t.dat"; edge_case "a signed library gone wrong ($bad)"
  done
  daemon_conf "$D/edge.conf" "enterprise_lib = $T" "enterprise_ledger_path = $D/edge-t.dat"; edge_case "an enterprise library that is a directory"
  daemon_conf "$D/edge.conf" "enterprise_lib = $T/no-such.jar" "enterprise_ledger_path = $D/edge-t.dat"; edge_case "an enterprise library that is not there"
  daemon_conf "$D/edge.conf" "enterprise_lib = $D/hmac.key" "enterprise_ledger_path = $D/edge-t.dat"; edge_case "an enterprise library that is a text file"
  # a ledger that cannot grow: the write fails part way (a full disk, a file-size limit), the record is refused, the daemon keeps answering.
  # The limit is a count of 512-byte blocks, set by a wrapper around the daemon; SIGXFSZ is ignored so the failed write is an error, not a signal.
  local sz blk extra
  cat > "$D/fsize-wrap.sh" <<'WRAP'
#!/bin/sh
trap "" XFSZ
ulimit -f "$FSQL_WRAP_FSIZE"
# The coverage agent writes its own file when the process ends. That write is the harness's bookkeeping and
# not the daemon's, so the limit must not catch it.
FSQLD_JAVA_OPTS=$(printf '%s\n' ${FSQLD_JAVA_OPTS:-} | grep -v '^-javaagent:' | tr '\n' ' ')
export FSQLD_JAVA_OPTS
exec "$@"
WRAP
  chmod 700 "$D/fsize-wrap.sh"
  sz="$(stat -c %s "$D/pristine.dat")"
  for extra in -1 0 1 3; do
    blk=$(( sz / 512 + extra )); [ "$blk" -lt 1 ] && blk=1
    rm -f "$D/edge-full.dat" "$D/edge-full.dat.head"; cp "$D/pristine.dat" "$D/edge-full.dat"; [ -f "$D/pristine.head" ] && cp "$D/pristine.head" "$D/edge-full.dat.head"
    daemon_conf "$D/edge.conf" "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = $D/edge-full.dat"
    DAEMON_WRAP="$D/fsize-wrap.sh"; edge_case "a ledger that cannot grow past $blk blocks" FSQL_WRAP_FSIZE="$blk"; DAEMON_WRAP=""
  done
  mock_stop
}

gate_31_enterprise_mock() {
  # The daemon's side of the enterprise seam against the stand-in library (service/tests/enterprise-standin): answers the real
  # library never gives (errors, counts out of range, results too large) and a library with parts missing.
  # It loads unsigned, so the signature requirement is switched off for this gate only.
  mock_start || { fail "mock provider did not start"; return; }
  local M="$D/mockent" v
  mkdir -p "$M"
  for v in full nopf noreq; do
    : > "$M/mode"
    check "build the stand-in enterprise library ($v)" standin_build "$M/$v.jar" "$v"
    daemon_conf "$D/mockent.conf" "enterprise_lib = $M/$v.jar" "enterprise_ledger_path = $M/$v-ledger.dat" "enterprise_require_signature = false"
    daemon_start "$D/mockent.conf" FSQL_MOCK_ENT_MODE="$M/mode" || { fail "daemon did not start (stand-in enterprise library: $v)"; daemon_stop; continue; }
    check "the enterprise seam against the stand-in library ($v)" python3 service/tests/enterprise_mock.py "$D/d.sock" "$D/hmac.key" "$M/mode" "$v"
    check "the daemon still answers ($v)" ctl ping
    daemon_stop
  done
  mock_stop
}

# ---------------------------------------------------------------------------------------------
# The hardening gate: the binaries this repository builds carry the standard
# hardening flags (see service/Makefile and mcp/Makefile), and the gate
# checks the produced binaries rather than the flags on the command line.
# ---------------------------------------------------------------------------------------------

gate_32_hardening() {
  # The extension, the daemon, its client and the MCP server are Java: their sources load no native code and use nothing that
  # steps outside the language's own checks. The one exception is named: the MCP server looks up the platform's signal handle
  # (Stdio.java), without which a termination signal could not end it cleanly or reload its tokens.
  local src
  for src in druid-extension/src/main/java service/jvm/src/main/java service/cli/src mcp/src/main/java; do
    check "$src loads no native code and uses no Unsafe, deep reflection or internal JDK API" bash -c "! grep -rnE 'sun\.misc|jdk\.internal|\bUnsafe\b|setAccessible|System\.load|java\.lang\.foreign|^[[:space:]]*([a-z]+ +)*native +[^;(]+\(' $src | grep -vE 'mcp/fractalsqlabs/fractalsql/mcp/Stdio\.java|/mcp/Stdio\.java:.*Class\.forName\(\"sun\.misc\.Signal'"
  done
  # A new function that changes state is named in two places; neither may be forgotten.
  check "the extension's permissions and the daemon's statement check list the same state-changing functions" python3 tests/check_function_lists.py .
}

gate_33_mcp_heap() {
  # The MCP server is a JVM, so it cannot be run under valgrind: this is the Java
  # side's leak check. The live heap (the heap after a forced collection) is taken
  # before and after a fixed number of calls against the stand-in Druid, and it may
  # not grow by more than the bound. A server that keeps what every call leaves
  # behind grows with the call count; the class histogram, taken at both ends,
  # names the class that grew.
  have jcmd || { skip "jcmd is not available (a JDK, not a JRE, is needed to measure the heap)"; return; }
  [ -x mcp/fractalsql-druid-mcp ] || { fail "build the MCP server first (gate 12)"; return; }
  check "the MCP server's live heap does not grow over repeated calls" python3 -I mcp/tests/mcp_heap_growth.py mcp/fractalsql-druid-mcp
}

gate_35_stress() {
  # Concurrent, mixed use of the daemon: many threads on many
  # connections, the configuration overlay, the session tier, connection
  # churn, a reload in the middle, and (with the enterprise library) the
  # audit chain -- with the answers checked, not just the absence of a
  # crash.
  local secs="${FSQL_STRESS_SECONDS:-60}"
  [ -n "$SAN" ] && secs="${FSQL_STRESS_SECONDS_SAN:-25}"
  daemon_conf "$D/stress.conf"
  local ent=()
  if [ -f "$ENTLIB" ]; then
    rm -f "$D"/stress-ledger.dat*
    daemon_conf "$D/stress.conf" "enterprise_lib = $ENTLIB" "enterprise_ledger_path = $D/stress-ledger.dat"
    ent=("enterprise")
  fi
  if daemon_start "$D/stress.conf" "FSQL_REASONING_HTTP_TIMEOUT_MS=10000"; then
    check "concurrent, mixed use, with the answers checked" \
      env FSQLCTL_BIN="$FSQLCTL" python3 service/tests/stress.py "$D/d.sock" "$D/hmac.key" "${ent[@]}" "$secs"
  else fail "the daemon did not start (stress)"; fi
  daemon_stop
}

gate_36_ledger_crash() {
  # The daemon killed while it writes to the ledger: the chain must still
  # be sound afterwards, and the acknowledged writes must still be in it.
  # The stand-in enterprise library is used, so this runs without the
  # licensed one.
  local iters="${FSQL_LEDGER_CRASH_ITERS:-40}" M="$D/crash-ent"
  mkdir -p "$M"
  daemon_conf "$D/crash.conf"   # this is what creates the key file the script needs
  check "build the stand-in enterprise library" standin_build "$M/ent.jar"
  [ -f "$M/ent.jar" ] || { fail "the stand-in enterprise library did not build"; return; }
  local conf="$D/crash.conf" sock="$D/crash.sock"
  check "the daemon is killed while it writes: the chain stays sound" \
    python3 service/tests/ledger_crash.py "$FSQLD" "$conf" "$D/hmac.key" "$M/ent.jar" "$iters" "${FSQL_LEDGER_CRASH_SEED:-20261116}"
}

gate_37_ledger_variants() {
  # The crashes gate 36 does not cover: SIGTERM, two connections appending at once, the other ledger operations
  # (flush, compact, reset) interleaved with appends, and a file-size limit that cuts a write short. The same
  # contract after the restart: the chain verifies, the acknowledged writes are in it, a new append works.
  local M="$D/variants-ent"
  mkdir -p "$M"
  daemon_conf "$D/variants.conf"   # this is what creates the key file the script needs
  check "build the stand-in enterprise library" standin_build "$M/ent.jar"
  [ -f "$M/ent.jar" ] || { fail "the stand-in enterprise library did not build"; return; }
  check "the daemon under SIGTERM, two writers, the other ledger operations and a file-size limit: the chain stays sound" \
    python3 service/tests/ledger_variants.py "$FSQLD" "$D/hmac.key" "$M/ent.jar" "${FSQL_LEDGER_VARIANT_ITERS:-5}" "${FSQL_LEDGER_CRASH_SEED:-20261116}"
}

gate_38_ledger_fsync() {
  # A SIGKILL does not lose the page cache, so gate 36 cannot see a missing fsync. This runs the daemon with a shim
  # that records every fsync/fdatasync, and checks that each acknowledged audit write was preceded by one.
  have cc || { skip "no C compiler (the fsync shim cannot be built)"; return; }
  local M="$D/fsync-ent"
  mkdir -p "$M"
  daemon_conf "$D/fsync.conf"
  check "build the stand-in enterprise library" standin_build "$M/ent.jar"
  check "build the fsync shim" cc -shared -fPIC -O1 -o "$M/fsync_count.so" service/tests/fsync_count.c -ldl
  [ -f "$M/ent.jar" ] && [ -x "$M/fsync_count.so" ] || { fail "the stand-in library or the shim did not build"; return; }
  check "each acknowledged ledger write is synced before it is answered" \
    python3 service/tests/ledger_fsync.py "$FSQLD" "$D/fsync.conf" "$D/hmac.key" "$M/ent.jar" "$M/fsync_count.so" "${FSQL_LEDGER_FSYNC_CALLS:-30}"
}

gate_51_secured_cluster() {
  # Basic security on: who may call each endpoint and guarded function, signed calls in SQL, and the extension's own
  # queries running with the caller's permissions. It starts a stack of its own and stops it. About four minutes.
  have docker || { skip "docker is not installed"; return; }
  [ "$NO_DOCKER" = 1 ] && { skip "--no-docker"; return; }
  [ -x mcp/fractalsql-druid-mcp ] || { fail "build the MCP server first (gate 12)"; return; }
  if [ "$STACK_UP" = 1 ]; then stack_down
  elif curl -s -m 3 -o /dev/null "$DRUID_FRACTALSQL_URL/status/health"; then skip "a stack is already running; this gate starts its own"; return; fi
  stack_prepare || return
  local dir="$ART/secured" admin internal svc secured signing
  mkdir -p "$dir"; admin="$(openssl rand -hex 12)"; internal="$(openssl rand -hex 12)"; signing="$(openssl rand -hex 32)"
  sed 's/"fractalsql-druid"\]/"fractalsql-druid", "druid-basic-security"]/' docker/druid/common.runtime.properties > "$dir/common.runtime.properties"
  cat >> "$dir/common.runtime.properties" <<PROPS

druid.auth.authenticatorChain=["basic"]
druid.auth.authenticator.basic.type=basic
druid.auth.authenticator.basic.initialAdminPassword=$admin
druid.auth.authenticator.basic.initialInternalClientPassword=$internal
druid.auth.authenticator.basic.credentialsValidator.type=metadata
druid.auth.authenticator.basic.authorizerName=basic
druid.escalator.type=basic
druid.escalator.internalClientUsername=druid_system
druid.escalator.internalClientPassword=$internal
druid.escalator.authorizerName=basic
druid.auth.authorizers=["basic"]
druid.auth.authorizer.basic.type=basic
druid.auth.basic.common.pollingPeriod=5000
druid.auth.basic.common.maxRandomDelay=1000
druid.fractalsql.sql.signing_key={"type":"environment","variables":{"signing_key":"FSQL_SQL_SIGNING_KEY"}}
druid.fractalsql.sql.sign_tasks=true
PROPS
  chmod 0644 "$dir/common.runtime.properties"
  { echo "services:"
    for svc in coordinator-overlord broker historical middlemanager router; do
      printf '  %s:\n    environment:\n      FSQL_SQL_SIGNING_KEY: "%s"\n    volumes:\n      - %s:/opt/druid/conf/druid/single-server/micro-quickstart/_common/common.runtime.properties:ro\n' \
        "$svc" "$signing" "$dir/common.runtime.properties"
    done; } > "$dir/compose.yml"
  secured="$COMPOSE -f $dir/compose.yml"
  check "compose build" $NICE $secured build
  check "compose up, with basic security" $secured up -d
  STACK_UP=1
  check "who may do what through the extension, SQL, native queries and the MCP server" \
    env FSQL_SECURED_ADMIN_PASSWORD="$admin" FSQL_SECURED_SIGNING_KEY="$signing" timeout 900 python3 -I tests/druid_secured.py "$DRUID_URL" "$DRUID_FRACTALSQL_URL" \
    http://127.0.0.1:8081 mcp/fractalsql-druid-mcp
  [ "$KEEP" = 1 ] || stack_down
}

gate_50_mcp_socket_faults() {
  # An LD_PRELOAD shim fails the server's socket calls one in every few: it must keep running and answer well. About a minute.
  [ -x mcp/fractalsql-druid-mcp ] || { fail "build the MCP server first (gate 12)"; return; }
  [ "$(uname -s)" = Linux ] && have cc || { skip "needs Linux and a C compiler for the fault shim"; return; }
  check "MCP server under failing socket calls (EINTR, EAGAIN, ECONNRESET, EPIPE, short reads and writes, ...), over HTTP and towards Druid" \
    python3 -I mcp/tests/mcp_syscall_faults.py mcp/fractalsql-druid-mcp
}
gate_39_mcp_cli() {
  # The MCP server started in every way its command line, environment and Druid connection allow (one-shot flags and
  # working directories, the lock checks, the tuning knobs, --http/--https settings, an unusable Druid): it must always end
  # in order. Against a stand-in Druid, so no cluster is needed. About 2 minutes.
  [ -x mcp/fractalsql-druid-mcp ] || { fail "build the MCP server first (gate 12)"; return; }
  check "MCP command line, environment and Druid settings: the server always ends in order" \
    env MCP_SERVER_EXE="$PWD/mcp/fractalsql-druid-mcp" MCP_HERE="$PWD/mcp" python3 -I mcp/tests/mcp_cli.py
}

# 45 precision: the precision contract of this host's SQL-visible distances
# Every distance, norm and dot product
# accumulates in DOUBLE, in a fixed sequential order, with no fused
# multiply-add and no vectorised reduction, and is returned as a double;
# there is ONE cosine implementation, the
# engine's, so every SQL-visible cosine agrees
# to the last bit. The driver (service/tests/test_precision.py) checks the
# results against the same arithmetic in Python floats (IEEE double, no
# FMA): bit for bit, plus the adversarial near-tie ranking, the
# cross-function agreement and the float32 text round trip.
#
# It drives the daemon -- the SQL-visible functions of this host ARE the
# daemon's function bodies -- so it needs no database and no Druid.
gate_45_precision() {
  have python3 || { skip "45 precision (no python3 on PATH)"; return; }
  daemon_conf "$D/precision.conf"
  if daemon_start "$D/precision.conf"; then
    check "every SQL-visible distance is bit-identical to the sequential double reference" \
      python3 service/tests/test_precision.py "$D/d.sock" "$D/hmac.key"
  else fail "the daemon did not start (precision)"; fi
  daemon_stop
}

# 46 rename: the table-free convergence function was RENAMED
# fractal_search -> fractal_sfs_converge (it runs SFS toward the query
# direction; it is not a retrieval function), and there is NO alias: the
# old call is refused with a message that names the new name. The debug
# form is fractal_sfs_converge_debug. The indexed search is
# fractal_search(table_name, vector_col, query, k, options_json).
gate_46_rename() {
  have python3 || { skip "46 rename (no python3 on PATH)"; return; }
  daemon_conf "$D/rename.conf"
  if daemon_start "$D/rename.conf"; then
    check "fractal_sfs_converge runs the convergence search and the old fractal_search is refused by name" \
      python3 service/tests/test_rename.py "$D/d.sock" "$D/hmac.key" service/protocol/functions.def
  else fail "the daemon did not start (rename)"; fi
  daemon_stop
}

# 52 work_limits: the host can set a work limit, and the bound is process-wide
# and read once at start-up, so every client of the daemon shares it.
gate_52_work_limits() {
  have python3 || { skip "52 work_limits (no python3 on PATH)"; return; }
  daemon_conf "$D/lim.conf"
  if daemon_start "$D/lim.conf"; then
    check "the default limit allows the search" \
      python3 service/tests/test_work_limits.py "$D/d.sock" "$D/hmac.key" accepted
  else fail "the daemon did not start (work limits)"; fi
  daemon_stop
  # A lowered limit refuses the search before the work starts.
  if daemon_start "$D/lim.conf" "FRACTALSQL_SEARCH_WORK_LIMIT=1"; then
    check "a lowered limit refuses the search before the work starts" \
      python3 service/tests/test_work_limits.py "$D/d.sock" "$D/hmac.key" refused
  else fail "the daemon did not start (lowered limit)"; fi
  daemon_stop
  # A value the engine refuses leaves the default standing: the search still runs.
  if daemon_start "$D/lim.conf" "FRACTALSQL_SEARCH_WORK_LIMIT=notanumber"; then
    check "a limit the engine refuses leaves the default standing" \
      python3 service/tests/test_work_limits.py "$D/d.sock" "$D/hmac.key" accepted
  else fail "the daemon did not start (a limit the engine refuses)"; fi
  daemon_stop
  # A raised limit lets through work the default would refuse.
  if daemon_start "$D/lim.conf"; then
    check "the default limit refuses the fingerprint" \
      python3 service/tests/test_work_limits.py "$D/d.sock" "$D/hmac.key" refused fingerprint
  else fail "the daemon did not start (work limits)"; fi
  daemon_stop
  if daemon_start "$D/lim.conf" "FRACTALSQL_FINGERPRINT_WORK_LIMIT=1073741824"; then
    check "a raised limit allows the fingerprint" \
      python3 service/tests/test_work_limits.py "$D/d.sock" "$D/hmac.key" accepted fingerprint
  else fail "the daemon did not start (raised limit)"; fi
  daemon_stop
  # A limit in the configuration file is in force, and a reload puts a new one in force.
  daemon_conf "$D/lim.conf" "fingerprint_work_limit = 1073741824"
  if daemon_start "$D/lim.conf"; then
    check "a limit in the configuration file allows the fingerprint" \
      python3 service/tests/test_work_limits.py "$D/d.sock" "$D/hmac.key" accepted fingerprint
  else fail "the daemon did not start (a limit in the file)"; fi
  daemon_stop
  # A value the engine will not take is refused by name, and the daemon does not start.
  daemon_conf "$D/lim.conf" "fingerprint_work_limit = 99999999999999"
  if daemon_start "$D/lim.conf"; then
    fail "a limit past the ceiling was accepted"
    daemon_stop
  else pass "a limit past the ceiling is refused by name"; fi
  # A reload puts a new limit in force without a restart.
  daemon_conf "$D/lim.conf"
  if daemon_start "$D/lim.conf"; then
    check "the default limit refuses the fingerprint before the reload" \
      python3 service/tests/test_work_limits.py "$D/d.sock" "$D/hmac.key" refused fingerprint
    echo "fingerprint_work_limit = 1073741824" >> "$D/lim.conf"
    if "$FSQLCTL" -s "$D/d.sock" -k "$D/hmac.key" reload >/dev/null 2>&1; then
      check "a reload puts a raised limit in force" \
        python3 service/tests/test_work_limits.py "$D/d.sock" "$D/hmac.key" accepted fingerprint
    else
      fail "the reload failed"
    fi
  else fail "the daemon did not start (the reload)"; fi
  daemon_stop
}

# 53 work_limit_record: the work limits in force are recorded in the daemon's audit chain, so a
# change of a bound is attributable from the chain alone. One entry per limit whose value differs
# from its default, naming the limit, the value, the default and the ceiling. The record waits for
# the enterprise tier, which loads on first use, and goes in with the first audit entry.
gate_53_work_limit_record() {
  ent_resolve || return
  local ledger="$D/ledger53.dat"
  rm -f "$ledger" "$ledger.csv" "$ledger.head"
  daemon_conf "$D/lim53.conf" "fingerprint_work_limit = 1073741824" \
    "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = $ledger" "enterprise_ledger_key = gate53-key"
  if ! daemon_start "$D/lim53.conf"; then fail "53 work_limit_record: the daemon did not start"; return; fi
  # The first audit entry carries the limits in force: the configuration record is the oldest thing
  # in the chain.
  ctl call fractal_audit_log decision '{"a":1}' >/dev/null 2>&1
  daemon_stop
  if [ ! -f "$ledger" ]; then fail "53 work_limit_record: the daemon wrote no ledger"; return; fi
  if grep -aFq '"type":"work_limit"' "$ledger"; then
    pass "53 work_limit_record: the work limits in force are recorded in the audit chain"
  else
    fail "53 work_limit_record: the chain holds no work_limit record"
  fi
  if grep -aFq '"limit":"fingerprint_work","value":1073741824,"default":268435456,"ceiling":4294967296' "$ledger"; then
    pass "53 work_limit_record: the record names the limit, the value, the default and the ceiling"
  else
    fail "53 work_limit_record: the record does not name the bounds"
  fi
}

# 47 index: the native IVF index and the indexed search. The driver
# (service/tests/test_index.py) builds an index over a corpus, searches it
# and checks THE "INDEX ACTUALLY USED" PROPERTY: the rows the index
# scanned must be far below the corpus's row count (a search that silently
# ran flat must fail). It also checks that every returned distance is
# EXACT -- bit-identical to the reference cosine over the FP16 payload the
# index carries -- that the candidates are ranked by (distance, row id),
# that with every cell probed the index finds the true best rows, and that
# the exact fallback returns the exact double-precision cosines.
#
gate_47_index() {
  have python3 || { skip "47 index (no python3 on PATH)"; return; }
  daemon_conf "$D/index.conf"
  if daemon_start "$D/index.conf"; then
    check "the IVF index is built, searched and verified, and the index (not a flat scan) did the work" \
      python3 service/tests/test_index.py "$D/d.sock" "$D/hmac.key"
  else fail "the daemon did not start (index)"; fi
  daemon_stop
}

gate_48_domain_agents() {
  # The nine domain agents, against the live cluster: they run the way a Druid deployment
  # reaches them, over the MCP, against a cluster with the fixtures seeded. Each agent must answer
  # with the key it documents, so a silently empty answer fails the gate instead of passing it.
  need_stack || { skip "no stack"; return; }
  [ -x mcp/fractalsql-druid-mcp ] || { fail "build the MCP server first (gate 12)"; return; }
  check "the nine domain agents answer with their documented shape" python3 mcp/tests/druid_domain_agents.py mcp/fractalsql-druid-mcp
}

gate_49_id_emission() {
  # The row id an agent surfaces is the caller's own column -- Druid has no rowid, and a scan
  # position is not an id. The fixtures seed ids that are deliberately NOT scan positions, and a
  # string id with a quote and a backslash in it, which has to come back exactly and leave the
  # answer valid JSON.
  need_stack || { skip "no stack"; return; }
  [ -x mcp/fractalsql-druid-mcp ] || { fail "build the MCP server first (gate 12)"; return; }
  check "the agents surface the row's own id, not a scan position" python3 mcp/tests/druid_id_emission.py mcp/fractalsql-druid-mcp
}

gate_43_analyze_java() {
  # SpotBugs with the find-sec-bugs rules over the extension, against the accepted findings (tests/analysis/baseline-java.txt).
  # On demand (--gate 43), not in the default set: the plugins are downloaded on first use, so it needs network or a warm
  # ~/.m2. A finding not in the baseline fails. It reads bytecode, so it does not see SQL built by concatenation and sent to
  # Druid over HTTP: that is covered by AgentFilterAndCoreTest.
  have mvn || { skip "mvn is not installed"; return; }
  mvn_check "spotbugs + find-sec-bugs run over the extension" -DskipTests compile com.github.spotbugs:spotbugs-maven-plugin:4.8.6.0:spotbugs -Dspotbugs.plugins=com.h3xstream.findsecbugs:findsecbugs-plugin:1.13.0 -Dspotbugs.effort=Max -Dspotbugs.threshold=Medium -Dspotbugs.xmlOutput=true
  check "no finding beyond the accepted ones" python3 tests/analysis/spotbugs_check.py druid-extension/target/spotbugsXml.xml tests/analysis/baseline-java.txt
}

gate_42_mcp_audit() {
  # Security regressions in the MCP server: the vector format's dimension limit (VectorProbe), the numeric
  # bound and the endless Druid answer (stdio, against the stand-in). The HTTP transport's own findings (origin check,
  # repeated headers, context cap, cancel bookkeeping, /readyz caching) are in mcp_http_edges.py's audit_regressions, run by the
  # MCP-over-HTTP gate. About 15 s.
  [ -x mcp/fractalsql-druid-mcp ] || { fail "build the MCP server first (gate 12)"; return; }
  check "the vector format refuses a vector over its 16-bit dimension" $NICE make -C mcp probe
  check "the MCP server holds the numeric-bound and Druid-response limits" python3 -I mcp/tests/mcp_audit_limits.py "$PWD/mcp/fractalsql-druid-mcp"
  check "MCP: unadmitted requests hold nothing, cancels and resources stay with their credential" \
    python3 -I mcp/tests/mcp_audit_access.py "$PWD/mcp/fractalsql-druid-mcp"
}

gate_40_core_bounds() {
  # The extension's calls into the engine must refuse lengths and counts that disagree with their arrays (NaN or null)
  # instead of reading past them, and must agree with the registry on every function id. Run with the verifier and
  # assertions on, interpreted, so nothing the compiler elides hides a fault.
  have mvn || { skip "mvn is not installed"; return; }
  mvn_check "the extension's refusal and dispatch tests, interpreted" test -Dtest=CoreBoundsTest,CoreBridgeTest,FractalFnTest,FractalExprSweepTest -Dsurefire.failIfNoSpecifiedTests=true "-DargLine=-Xint -ea -Xverify:all"
}

gate_34_rss_growth() {
  # A daemon that runs for months must not grow. The same call mix is run
  # in a loop and the daemon's resident size is sampled after every pass;
  # the warm-up passes are not counted, and the growth across the rest must
  # stay under the bound, FSQL_RSS_GROWTH_KB (kilobytes, default 2048).
  #
  # The daemon is given a heap of fixed size, committed at the start, and few
  # allocator arenas, so that what the check measures is the daemon's own
  # growth and not the JVM or the C library deciding how much memory to keep.
  # While the JIT compiler is still tiering up the hot methods the resident
  # size moves in steps of several megabytes; it has settled by pass fifty or
  # so and the warm-up runs past that.
  local passes="${FSQL_RSS_PASSES:-85}" warm="${FSQL_RSS_WARMUP:-60}" bound="${FSQL_RSS_GROWTH_KB:-2048}" i rss first=0 last=0 samples="" heap="" mixrc=0
  daemon_conf "$D/rss.conf"
  if ! daemon_start "$D/rss.conf" "JAVA_TOOL_OPTIONS=-Xmx96m -Xms96m -XX:+AlwaysPreTouch -XX:+UseSerialGC" "MALLOC_ARENA_MAX=2"; then fail "the daemon did not start (resident size)"; return; fi
  for i in $(seq 1 "$passes"); do
    python3 service/tests/rss_mix.py "$D/d.sock" "$D/hmac.key" >"$D/rss-mix.out" 2>&1 || mixrc=$?
    rss="$(awk '/^VmRSS:/{print $2}' "/proc/$DPID/status" 2>/dev/null)"
    [ -z "$rss" ] && break
    samples="$samples $rss"
    if [ "$i" = "$warm" ]; then first="$rss"; fi
    last="$rss"
  done
  # The heap, while the daemon is still running: the assertion below is on the process's resident size, but the heap is what
  # explains it.
  have jcmd && heap="$(jcmd "$DPID" GC.heap_info 2>/dev/null | tr '\n' ' ' | cut -c1-200)"
  daemon_stop
  if [ "$mixrc" -ne 0 ]; then
    fail "the call mix did not run (the measurement would be meaningless)"
    sed 's/^/      /' "$D/rss-mix.out" | tail -5
    return
  fi
  if [ "$first" = 0 ]; then fail "the resident size could not be sampled"; return; fi
  # The mix must have DONE its calls: a mix that exits 0 having made none (or having had every call refused) measures the
  # absence of work, and a flat resident size then proves nothing.
  local mixcalls mixerrs
  mixcalls="$(sed -n 's/^\([0-9][0-9]*\) call(s), .*/\1/p' "$D/rss-mix.out" | tail -1)"
  mixerrs="$(sed -n 's/^[0-9][0-9]* call(s), \([0-9][0-9]*\) error(s)/\1/p' "$D/rss-mix.out" | tail -1)"
  echo "    the last pass made ${mixcalls:-0} call(s), ${mixerrs:-?} error(s)"
  if [ "${mixcalls:-0}" -lt 100 ] || [ "${mixerrs:-1}" -ne 0 ]; then
    fail "the call mix did not do its work (${mixcalls:-0} call(s), ${mixerrs:-?} error(s))"
    return
  fi
  echo "    resident size after each pass (kB):$samples"
  [ -n "$heap" ] && echo "    heap (jcmd): $heap"
  echo "    growth after the warm-up: $((last - first)) kB (the bound is $bound kB)"
  if [ "$((last - first))" -gt "$bound" ]; then
    fail "the resident size grew by $((last - first)) kB over the passes (the bound is $bound kB)"
  else
    pass "the resident size does not grow over the passes"
  fi
}


# ---------------------------------------------------------------------------------------------
# The Druid stack (Docker)
# ---------------------------------------------------------------------------------------------
STACK_UP=""
# FSQL_COMPOSE_OVERRIDE=FILE adds a compose override (to stage the licensed enterprise library from outside the repository, for gates 26 and 27)
COMPOSE="docker compose -p fsqld-test -f docker/docker-compose.yml ${FSQL_COMPOSE_OVERRIDE:+-f $FSQL_COMPOSE_OVERRIDE} ${FSQL_COV_OVERRIDE:+-f $FSQL_COV_OVERRIDE} --profile test"
export DRUID_URL="${DRUID_URL:-http://127.0.0.1:8888}"
export DRUID_FRACTALSQL_URL="${DRUID_FRACTALSQL_URL:-http://127.0.0.1:8082}"

# Under coverage the Druid services carry the JaCoCo agent, which writes its data when the JVM exits: stop them gently first.
stack_down() { [ -n "${FSQL_COV_OVERRIDE:-}" ] && $COMPOSE --profile multihost stop -t 90 >/dev/null 2>&1
  $COMPOSE --profile multihost down -v >/dev/null 2>&1; STACK_UP=""; }

# A stack started by an earlier run (or by hand) counts: the gates only need it to answer.
need_stack() {
  [ -n "$STACK_UP" ] && return 0
  if curl -sf -m 3 "$DRUID_FRACTALSQL_URL/fractalsql/health" >/dev/null 2>&1; then STACK_UP=0; return 0; fi
  return 1
}

stack_ready() {
  for _ in $(seq 1 90); do
    curl -sf -m 3 "$DRUID_FRACTALSQL_URL/fractalsql/health" >/dev/null 2>&1 && \
    curl -sf -m 3 -X POST -H 'Content-Type: application/json' -d '{"query":"SELECT 1"}' "$DRUID_URL/druid/v2/sql" >/dev/null 2>&1 && return 0
    sleep 3
  done
  return 1
}

# The daemon's container is marked healthy by its own health check, which runs every 15s: the cluster can
# be answering before that has happened, so the wait is for the mark rather than a single look.
stack_daemon_healthy() {
  for _ in $(seq 1 90); do
    $COMPOSE ps fractalsqld | grep -q healthy && return 0
    sleep 2
  done
  return 1
}

gate_16_think() {
  # Reasoning effort: each setting of think / think_provider, checked against the request the provider receives.
  # The settings are daemon config keys, so each variant is a daemon start.
  mock_start || { fail "mock provider did not start"; return; }
  local v lines
  for v in unset none medium off ollama anthropic vllm grok; do
    case "$v" in
      unset)     lines=();;
      none)      lines=("think = none");;
      medium)    lines=("think = medium");;
      off)       lines=("think = off");;
      ollama)    lines=("think = high" "think_provider = ollama" "think_num_ctx = 8192");;
      anthropic) lines=("think = high" "think_provider = anthropic");;
      vllm)      lines=("think = low" "think_provider = vllm");;
      grok)      lines=("think = low" "think_provider = grok");;
    esac
    daemon_conf "$D/think.conf" "${lines[@]}"
    : > "$ART/mock.log"
    if daemon_start "$D/think.conf"; then
      check "think $v" python3 service/tests/think.py "$D/d.sock" "$D/hmac.key" "$ART/mock.log" "$v"
    else fail "the daemon did not start (think $v)"; fi
    daemon_stop
  done
  # a bad value is refused at start, and a reload applies a new one
  daemon_conf "$D/think-bad.conf" "think_num_ctx = -5"
  expect_fail "a negative think_num_ctx is refused at start" timeout 5 "$FSQLD" -c "$D/think-bad.conf"
  mock_stop
}

gate_17_calls_all() {
  # Every function in the registry, with ordinary and junk arguments, then a corpus of odd calls: errors are fine, a crash is not.
  mock_start || { fail "mock provider did not start"; return; }
  daemon_conf "$D/calls.conf"
  if daemon_start "$D/calls.conf" "FSQL_REASONING_HTTP_TIMEOUT_MS=5000"; then
    check "every registry function survives ordinary and junk arguments" python3 service/tests/calls_all.py "$D/d.sock" "$D/hmac.key" service/protocol/functions.def
    check "the call corpus, replayed through the daemon" python3 service/tests/fuzz_corpus_replay.py "$D/d.sock" "$D/hmac.key" tests/fuzz/corpus_udf
  else fail "the daemon did not start"; fi
  daemon_stop
  mock_stop
}

# A daemon given an odd configuration must come up, or refuse without an uncaught exception.
starts_or_refuses() { # starts_or_refuses LABEL CONF
  if daemon_start "$2"; then pass "$1: the daemon starts"
  else
    local rc=0; wait "$DPID" 2>/dev/null; rc=$?; DPID=""
    if [ "$rc" -lt 128 ] && ! uncaught "$D/daemon.log"; then pass "$1: the daemon refuses, without a crash"
    else fail "$1: the daemon crashed (status $rc)"; head -20 "$D/daemon.log" | sed 's/^/      /'; : > "$D/daemon.log"; fi
  fi
  daemon_stop
}

gate_18_workout() {
  # Every function used the way its documentation says: the working paths, not only the refusals. The enterprise
  # library, when it is here, is loaded for the second half, with each audit-redaction mode in turn.
  #
  # The systematic sweep (workout.py's FSQL_WORKOUT_SWEEP) adds minutes to the gate, so it is off unless asked for.
  mock_start || { fail "mock provider did not start"; return; }
  local mode mut="${FSQL_WORKOUT_MUTATIONS:-8}" emut
  # The enterprise phase runs the same mutation count as the main workout unless FSQL_WORKOUT_MUTATIONS_ENTERPRISE says
  # otherwise: every acknowledged audit write fsyncs, so on a filesystem where fsync is slow, lower it here.
  emut="${FSQL_WORKOUT_MUTATIONS_ENTERPRISE:-$mut}"
  daemon_conf "$D/work.conf"
  if daemon_start "$D/work.conf" "FSQL_REASONING_HTTP_TIMEOUT_MS=5000"; then
    check "the registry, used as documented" env FSQL_WORKOUT_MUTATIONS=$mut python3 service/tests/workout.py "$D/d.sock" "$D/hmac.key"
  else fail "the daemon did not start (workout)"; fi
  daemon_stop
  if [ -f "$ENTLIB" ]; then
    for mode in none hash truncate; do
      daemon_conf "$D/work-e.conf" "enterprise_lib = $ENTLIB" "enterprise_ledger_path = $D/work-ledger.dat"
      rm -f "$D"/work-ledger.dat*
      if daemon_start "$D/work-e.conf" "FSQL_REASONING_HTTP_TIMEOUT_MS=5000" "FSQL_AUDIT_REDACT=$mode"; then
        check "enterprise, audit redaction $mode: ledger and audit work" env FSQL_WORKOUT_MUTATIONS="$emut" python3 service/tests/workout.py "$D/d.sock" "$D/hmac.key" enterprise
      else fail "the daemon did not start (workout, enterprise, $mode)"; fi
      daemon_stop
    done
  fi
  # configuration files and boot environments of every odd kind: a daemon refuses what it must and never crashes
  local n=0 line
  while IFS= read -r line; do
    n=$((n+1)); daemon_conf "$D/cfg-$n.conf"
    printf '%b\n' "$line" >> "$D/cfg-$n.conf"
    starts_or_refuses "config variant $n" "$D/cfg-$n.conf"
  done <<'CFG'
# only a comment
   indented = 1
no_equals_sign_here
=novalue
key_only =
max_connections = 0
max_connections = 99999999999
max_connections = -1
max_connections = abc
idle_timeout_secs = 0
idle_timeout_secs = -5
allowed_uids = 1,2,3,x
allowed_uids =
allowed_uids = 99999999999999
think = high
think = bogus
think_provider = nope
think_native_url = not a url
think_native_url = http://127.0.0.1:1/x
think_num_ctx = 0
think_num_ctx = 99999999999
reasoning_plugin = /nonexistent/plugin.jar
reasoning_plugin = ../x.jar
reasoning_plugin =
reasoning_url = ftp://x
reasoning_allow_plaintext = maybe
embed_url = http://127.0.0.1:1/e
enterprise_lib = /nonexistent/e.jar
enterprise_ledger_path = relative/path
enterprise_ledger_path = /nonexistent-dir/l.dat
unknown_key = 1
socket_path =
hmac_key_file = /nonexistent/key
log_level = verbose
a = b\nc = d\ne = f\n\n\n
key = value with trailing spaces   
key=value=with=equals
long_key_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa = 1
CFG
  # the text-to-SQL defaults from the boot environment
  local e
  for e in "FRACTALSQL_TEXT_TO_SQL_ALLOWED_STATEMENTS=select_insert_update" "FRACTALSQL_TEXT_TO_SQL_ALLOWED_STATEMENTS=bogus" \
           "FRACTALSQL_TEXT_TO_SQL_MAX_ATTEMPTS=5" "FRACTALSQL_TEXT_TO_SQL_MAX_ATTEMPTS=0" "FRACTALSQL_TEXT_TO_SQL_MAX_ATTEMPTS=abc" \
           "FRACTALSQL_TEXT_TO_SQL_USE_REVIEW=1" "FRACTALSQL_TEXT_TO_SQL_USE_REVIEW=false" "FRACTALSQL_TEXT_TO_SQL_USE_REVIEW=maybe"; do
    daemon_conf "$D/env.conf"
    if daemon_start "$D/env.conf" "$e"; then
      ctl call fractal_t2s_config >/dev/null 2>&1; ctl call fractal_t2s_check_allowlist "s:INSERT INTO t VALUES (1)" >/dev/null 2>&1
      check "boot environment $e: the daemon answers" ctl ping
    else fail "daemon did not start ($e)"; fi
    daemon_stop
  done
  # a ledger damaged the way a crash or a bad disk would: the daemon starts, says what is wrong, and never crashes
  if ent_resolve; then
    local v
    for v in 0 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17; do
      daemon_conf "$D/dmg.conf" "enterprise_lib = $ENT_USE" ${ENT_CONF:+"$ENT_CONF"} "enterprise_ledger_path = $D/dmg-ledger.dat"
      rm -f "$D"/dmg-ledger.dat*
      daemon_start "$D/dmg.conf" || { fail "daemon did not start (ledger damage $v: fresh)"; continue; }
      local i; for i in 1 2 3 4 5; do ctl call fractal_audit_log s:damage "s:{\"i\":$i}" i:1 s:ci >/dev/null 2>&1; done
      ctl call fractal_ledger_flush i:1 >/dev/null 2>&1
      daemon_stop
      python3 service/tests/ledger_damage.py "$D/dmg-ledger.dat" "$v"
      if daemon_start "$D/dmg.conf"; then
        ctl call fractal_ledger_verify i:1 >/dev/null 2>&1; ctl call fractal_ledger_truth_count i:1 >/dev/null 2>&1
        ctl call fractal_audit_log s:after s:'{"n":1}' i:1 s:ci >/dev/null 2>&1; ctl call fractal_ledger_flush i:1 >/dev/null 2>&1
        ctl call fractal_ledger_load i:1 >/dev/null 2>&1; ctl call fractal_ledger_compact i:1 >/dev/null 2>&1
        check "enterprise daemon, ledger damaged (kind $v): it starts and keeps answering" ctl ping
      else check "enterprise daemon, ledger damaged (kind $v): it refuses to start, without crashing" bash -c "! grep -qiE 'segmentation|core dumped' '$D/daemon.log'"; fi
      daemon_stop
    done
  fi
  mock_stop
}

gate_19_oom() {
  # A heap far too small for what is asked of it, while the registry is used: errors are fine, a dead or wedged daemon is not.
  mock_start || { fail "mock provider did not start"; return; }
  local heap ent
  OOM_EXPECTED=1
  for ent in "" "$ENTLIB"; do
    [ -n "$ent" ] && ! [ -f "$ent" ] && continue
    for heap in 48m; do
      if [ -n "$ent" ]; then daemon_conf "$D/oom.conf" "enterprise_lib = $ent" "enterprise_ledger_path = $D/oom-ledger.dat"; rm -f "$D"/oom-ledger.dat*
      else daemon_conf "$D/oom.conf"; fi
      if daemon_start "$D/oom.conf" "FSQLD_JAVA_OPTS=$DAEMON_JAVA_OPTS -Xmx$heap" "FSQL_REASONING_HTTP_TIMEOUT_MS=3000"; then
        check "heap $heap${ent:+, enterprise}: requests it cannot hold, and it answers afterwards" timeout 120 python3 service/tests/heap_pressure.py "$D/d.sock" "$D/hmac.key" 20
        FSQL_OOM=1 timeout 240 python3 service/tests/workout.py "$D/d.sock" "$D/hmac.key" ${ent:+enterprise} >"$D/oom.out" 2>&1
        check "heap $heap${ent:+, enterprise}: the daemon survives the registry and answers" ctl ping
      else fail "daemon did not start (heap $heap)"; fi
      daemon_stop
    done
  done
  OOM_EXPECTED=""
  mock_stop
}

gate_44_core_stress() {
  # Eight threads drive the numbered functions, searches and the node's shared diversify context; every answer must
  # equal the single-threaded one. A longer run of the test that gate 11 runs briefly.
  have mvn || { skip "mvn is not installed"; return; }
  mvn_check "eight threads, every answer as one thread gives it" test -Dtest=CoreStressTest -Dsurefire.failIfNoSpecifiedTests=true -Dfsql.stress.rounds=${FSQL_STRESS_ROUNDS:-300}
}

gate_41_frame_auth() {
  # A forged frame is refused and a genuine one answered, a payload that is only declared is not held for a peer that has not
  # authenticated, and a key shorter than 16 bytes is not accepted at start-up.
  mock_start || { fail "mock provider did not start"; return; }
  daemon_conf "$D/auth.conf"
  if daemon_start "$D/auth.conf"; then
    check "frame authentication: a forged frame is refused, a genuine one answered" python3 service/tests/mac_failure.py "$D/d.sock" "$D/hmac.key" 777
    if [ "$(uname -s)" = Linux ]; then
      check "a declared-but-unsent payload is not allocated before authentication" python3 service/tests/preauth_memory.py "$D/d.sock" "$DPID"
    else skip "the pre-authentication memory check reads /proc (Linux only)"; fi
  else fail "daemon did not start (frame authentication)"; fi
  daemon_stop
  local hex
  cp "$D/hmac.key" "$D/hmac.key.keep"
  for hex in 00 0011223344556677 00112233445566778899aabbccddee; do
    printf '%s\n' "$hex" > "$D/hmac.key"
    if daemon_start "$D/auth.conf"; then fail "a ${#hex}-hex-digit key was accepted"; daemon_stop
    else pass "a $((${#hex} / 2))-byte key is refused at start-up"; DPID=""; fi
  done
  cp "$D/hmac.key.keep" "$D/hmac.key"; rm -f "$D/hmac.key.keep"
  mock_stop
}

# What a stack needs before it starts: the daemon's environment and the extension's jar in the image's build context.
stack_prepare() {
  export FSQL_HMAC_KEY="${FSQL_HMAC_KEY:-$(openssl rand -hex 32)}"
  if [ -z "$LLM_URL" ]; then
    export FSQLD_REASONING_URL="http://mock-llm:18765/v1/chat/completions"
    export FSQLD_EMBED_URL="http://mock-llm:18765/v1/embeddings"
    export FSQLD_REASONING_MODEL=mock-chat FSQLD_EMBED_MODEL=mock-embed
  else
    export FSQLD_REASONING_URL="$LLM_URL/v1/chat/completions" FSQLD_EMBED_URL="$LLM_URL/v1/embeddings"
    export FSQLD_THINK="${FSQLD_THINK:-low}"   # a model that thinks (gpt-oss) takes ~16s per call without a cap, ~1s with one
    export FSQL_REAL_LLM=1   # the gates then check that the provider answered, not what the mock says
  fi
  export FSQLD_REASONING_ALLOW_PLAINTEXT=true
  mkdir -p docker/druid/extensions/fractalsql-druid
  cp druid-extension/target/fractalsql-druid-*.jar docker/druid/extensions/fractalsql-druid/fractalsql-druid.jar 2>/dev/null || { fail "build the extension first (gate 11)"; return 1; }
  # earlier gates set umask 077 (the daemon's key and config are private); the Druid container's user must still be able to read the jar
  chmod 0755 docker/druid/extensions docker/druid/extensions/fractalsql-druid; chmod 0644 docker/druid/extensions/fractalsql-druid/fractalsql-druid.jar
  # The compose file pins container names, so a stack from another project name (a demo left running) would collide and the gates
  # would silently talk to it. Stop here and say so.
  other="$(docker ps -a --format '{{.Names}} {{.Label "com.docker.compose.project"}}' 2>/dev/null | awk '$1 ~ /^fractalsql-druid-/ && $2 != "fsqld-test" {print $1}' | tr '\n' ' ')"
  if [ -n "$other" ]; then fail "containers from another stack are using this stack's names ($other); run 'docker compose -p <project> down -v' for it first"; return 1; fi
}

gate_20_stack_up() {
  have docker || { skip "docker is not installed"; return; }
  [ "$NO_DOCKER" = 1 ] && { skip "--no-docker"; return; }
  stack_prepare || return
  check_retry "compose build" $NICE $COMPOSE build
  check "compose up" $COMPOSE up -d
  STACK_UP=1
  check "the extension answers on the broker and the router answers SQL" stack_ready
  check "fractalsqld is healthy" stack_daemon_healthy
}

sql() { curl -sf -m 120 -X POST -H 'Content-Type: application/json' -d "$1" "$DRUID_URL/druid/v2/sql"; }

gate_21_sql_functions() {
  need_stack || { skip "no stack"; return; }
  check "SQL functions: vectors, TDA, session settings, reasoning through the daemon" python3 tests/druid_sql.py "$DRUID_URL"
}

gate_22_service() {
  need_stack || { skip "no stack"; return; }
  check "service endpoints: health, schema, text-to-SQL, agents, vectorizer, ledger" python3 tests/druid_service.py "$DRUID_URL" "$DRUID_FRACTALSQL_URL"
}

gate_23_mcp_e2e() {
  need_stack || { skip "no stack"; return; }
  check "MCP against the live cluster: every tool family" python3 mcp/tests/druid_mcp_e2e.py mcp/fractalsql-druid-mcp
}

gate_24_demo() {
  need_stack || { skip "no stack"; return; }
  # Every write in a demo is a Druid ingestion task, so a kit costs about a minute. Two small kits keep the gate inside its budget: one
  # that runs the fixtures and the SQL functions, one that also calls the embedding endpoint through the daemon. The 1000-line API
  # reference kit is a long run and is opt-in (FSQL_DEMO_FULL=1).
  check_retry "demo runner: the SQL function kit" bash -c "cd demo && $NICE timeout 300 python3 run_demo.py --file demo.sql --quiet"
  check_retry "demo runner: the vector kit, including an embedding call" bash -c "cd demo && $NICE timeout 300 python3 run_demo.py --file demo-fractal-vector.sql --quiet"
  if [ "${FSQL_DEMO_FULL:-0}" = 1 ]; then
    # the index kit builds an IVF index through MSQ writes (a few minutes): it proves build, search, candidates, refresh, ids and rebuild live
    check "demo runner: the index kit (build, indexed search, refresh, ids, rebuild, drop)" bash -c "cd demo && $NICE timeout 900 python3 run_demo.py --file demo-fractal-index.sql --quiet"
    check "demo runner: the API reference kit" bash -c "cd demo && $NICE timeout 1800 python3 run_demo.py --file benchmark-api-reference.sql --quiet"
  fi
}

# The MCP protocol conformance driver: both protocol eras, authentication, framing, operator switches and the catalog's shape, against a
# real server over its real transports. It is the same driver the other FractalSQL engines run; the variables below are Druid's. The
# server's config-write tools are exercised too, but the daemon refuses operator keys, so the running stack is not changed.
gate_25_mcp_conformance() {
  [ -x mcp/fractalsql-druid-mcp ] || { fail "build the MCP server first (gate 12)"; return; }
  if ! need_stack; then
    # No cluster: the same driver against the stand-in Druid. Nothing it checks depends on what Druid answers.
    check "MCP conformance against a stand-in Druid: protocol eras, authentication, framing, switches, catalog" \
      python3 -I mcp/tests/conformance_mock.py "$PWD/mcp/fractalsql-druid-mcp" 25
    return
  fi
  local w; w="$(mktemp -d "$ART/conformance.XXXXXX")"
  check "MCP conformance: protocol eras, authentication, framing, switches, catalog" \
    env MCP_SERVER_EXE="$PWD/mcp/fractalsql-druid-mcp" MCP_SERVER_CWD="$w" MCPC_TOKEN=conformance-token MCPC_GATE=25 \
        MCPC_LOCK_DIR="$PWD/mcp" MCPC_PASSTHROUGH_ENV=DRUID_URL,DRUID_FRACTALSQL_URL MCPC_READ_TOOL=fractal_version \
        MCPC_SAFE_KEY=reasoning_model MCPC_UNSAFE_KEY=reasoning_url MCPC_SECRET_KEY=reasoning_token \
        "MCPC_SKIP=H02=Diversify state is a node-level setting on Druid, not per MCP context" \
        DRUID_URL="$DRUID_URL" DRUID_FRACTALSQL_URL="$DRUID_FRACTALSQL_URL" \
        python3 -u mcp/tests/mcp_conformance.py
}

# The multi-host layout: a second broker with a daemon of its own (compose profile multihost). Each broker reaches only its own daemon,
# as brokers on two machines would. Both gates below start it when it is not up and remove it again only if they started it.
MH_STARTED=""
multihost_up() {
  # A stack started by an earlier run has the daemon's settings only in its container; give compose the same values.
  if [ -z "${FSQL_HMAC_KEY:-}" ]; then
    eval "$(docker inspect fractalsql-druid-fractalsqld --format '{{range .Config.Env}}{{println .}}{{end}}' 2>/dev/null \
      | grep -E '^(FSQL_HMAC_KEY|FSQLD_|FSQL_REASONING)' | sed 's/^/export /; s/=\(.*\)$/="\1"/')"
  fi
  # The mock provider has one model name; the second daemon gets another, so a reply shows which daemon (and so which broker) answered.
  case "${FSQLD_REASONING_MODEL:-}" in mock*) export FSQLD_REASONING_MODEL_B="${FSQLD_REASONING_MODEL}-b";; esac
  if curl -sf -m 3 http://127.0.0.1:8084/fractalsql/health >/dev/null 2>&1; then return 0; fi
  MH_STARTED=1
  check "the second broker and its daemon start" $NICE $COMPOSE --profile multihost up -d fractalsqld-b broker-b
  check "the second broker answers" bash -c 'for _ in $(seq 1 60); do curl -sf -m 3 http://127.0.0.1:8084/fractalsql/health >/dev/null 2>&1 && exit 0; sleep 3; done; exit 1'
}
multihost_down() {
  [ -n "$MH_STARTED" ] || return 0
  $COMPOSE --profile multihost rm -sf broker-b fractalsqld-b >/dev/null 2>&1
  MH_STARTED=""
}

# Opt-in, because it adds a broker to the stack: --gate 26, or FSQL_MULTIHOST=1.
gate_26_multihost() {
  case ",$ONLY," in *",26,"*) ;; *) [ "${FSQL_MULTIHOST:-0}" = 1 ] || { skip "opt-in: --gate 26 or FSQL_MULTIHOST=1"; return; };; esac
  need_stack || { skip "no stack"; return; }
  multihost_up
  check "two brokers, each through its own daemon; the router spreads over both; one daemon down affects only its broker" \
    python3 tests/druid_multihost.py "$DRUID_URL" "$DRUID_FRACTALSQL_URL" http://127.0.0.1:8084 fractalsql-druid-fractalsqld-b
  check "the index registry is rebuilt from the datasources: a restart keeps it, the second broker sees it, a drop reaches both" \
    python3 tests/druid_index_registry.py "$DRUID_URL" "$DRUID_FRACTALSQL_URL" http://127.0.0.1:8084 fractalsql-druid-broker
  check "every vector_format (INT8, INT4, FP16, FP32) builds, meets its recall floor, returns exact distances and goes through the index; a 768-dimension INT8 index builds, a rebuild keeps the format, and a dropped name can be created again" \
    python3 tests/druid_index_formats.py "$DRUID_URL" "$DRUID_FRACTALSQL_URL" fractalsql-druid-broker
  # a run that selects gate 27 as well leaves the pair up for it
  case ",$ONLY," in *",27,"*) ;; *) multihost_down;; esac
}

# A ledger per host: each daemon keeps its own chain; fractalsql-ledger-collect snapshots it into an audit store and fractalsql-ledger-check
# re-checks the store away from the daemons, including tampered copies. Opt-in (--gate 27 or FSQL_LEDGER=1). It needs the enterprise library
# staged in both daemons (docs/docker-demo.md, "The enterprise tier") and skips without it.
gate_27_ledger_collect() {
  case ",$ONLY," in *",27,"*) ;; *) [ "${FSQL_LEDGER:-0}" = 1 ] || { skip "opt-in: --gate 27 or FSQL_LEDGER=1"; return; };; esac
  need_stack || { skip "no stack"; return; }
  multihost_up
  local w rc; w="$(mktemp -d "$ART/ledger.XXXXXX")"
  python3 tests/druid_ledger_collect.py "$DRUID_FRACTALSQL_URL" http://127.0.0.1:8084 fractalsql-druid-fractalsqld fractalsql-druid-fractalsqld-b "$PWD/scripts" "$w"
  rc=$?
  if [ "$rc" = 77 ]; then skip "the daemons have no ledger (stage the enterprise library)"; else check "a ledger per host: collect, check away from the daemon, catch tampering" test "$rc" = 0; fi
  multihost_down
}

# The daemon goes away under a running stack: Druid keeps answering (the daemon-backed functions return NULL, everything else works), and
# the same broker serves the calls again once the daemon is back, with no restart.
gate_28_daemon_outage() {
  need_stack || { skip "no stack"; return; }
  check "a daemon outage: Druid keeps answering, and the calls recover with no restart" \
    python3 tests/druid_daemon_outage.py "$DRUID_URL" "$DRUID_FRACTALSQL_URL" fractalsql-druid-fractalsqld
}

# ---------------------------------------------------------------------------------------------
# The matrix
# ---------------------------------------------------------------------------------------------
GATES=(
  "01 build_daemon      the daemon and fsqlctl build clean                               ~20s"
  "02 build_jvm         the daemon's jar: main class, engine beside it, no native code   ~10s"
  "03 jvm_selftest      frames, HMAC vector, idempotency cache, config parser            ~5s"
  "04 protocol          FSQ v2 conformance                                               ~15s"
  "05 mutation          mutated requests, arguments, config and ledger: only refusals    ~30s"
  "06 reference         deterministic calls answer with the recorded bytes               ~5s"
  "07 contexts          four reasoning contexts x three chat modes                       ~30s"
  "08 daemon_config     config validation, reload refusal and apply                      ~15s"
  "09 daemon_security   wrong key, uid allow-list, connection and idle limits            ~15s"
  "10 enterprise        signature check, ledger, tamper refusal, dormant path            ~30s"
  "11 extension         unit tests, package, jar contents (no native code)               ~90s"
  "12 mcp_build         MCP server builds, 108 tools, no native code                     ~40s"
  "13 mcp_locks         schema lock, safety lock and manifest agree with the table       ~5s"
  "14 mcp_contract      alignment checker                                                ~5s"
  "15 mcp_protocol      MCP initialize/tools/annotations/schema errors, no cluster       ~10s"
  "16 think            reasoning effort per setting and provider shape, never on embeds   ~20s"
  "17 calls_all        every registry function with ordinary and junk arguments, and a corpus of odd calls: never a crash   ~30s"
  "18 workout          every registry function used as documented, sessions, ledger and audit, odd configurations   ~90s"
  "19 oom              requests a small heap cannot hold while the registry is used: the daemon survives   ~2m"
  "20 stack_up          docker compose: fractalsqld + Druid + mock provider              ~3m"
  "21 sql_functions     SQL expressions, session config, reasoning through the daemon    ~20s"
  "22 service           /fractalsql endpoints: schema, text-to-SQL, agents, vectorizer   ~60s"
  "23 mcp_e2e           every MCP tool family against the live cluster                   ~90s"
  "24 demo              the demo runner on two small kits (full reference kit: FSQL_DEMO_FULL=1)  ~2m"
  "25 mcp_conformance   MCP protocol eras, auth, framing, switches and catalog; live cluster, or the stand-in Druid with no stack    ~60s"
  "26 multihost         opt-in: two brokers, a daemon each; router spread; one down affects only its broker   ~90s"
  "27 ledger_collect    opt-in: a ledger per host collected, checked offline, tampering caught  ~30s"
  "28 daemon_outage     the daemon stopped under a running stack: Druid keeps answering, calls recover with no restart  ~60s"
  "29 mcp_mock         every MCP tool against a stand-in Druid, healthy and failing; no cluster       ~2.5m"
  "30 enterprise_edges malformed head files, bytes changed in the chain, a bad library or signature or temp dir or ledger path   ~90s"
  "31 enterprise_mock  the enterprise seam against a stand-in library: errors, counts out of range, missing parts   ~30s"
  "32 hardening        the extension, daemon, client and MCP server are plain Java   ~20s"
  "33 mcp_heap         the MCP server's live heap does not grow over repeated calls   ~60s"
  "34 rss_growth       the daemon's resident size does not grow over repeated passes   ~90s"
  "35 stress           concurrent, mixed use of the daemon, with the answers checked   ~90s"
  "36 ledger_crash     the daemon killed while it writes: the chain is still sound   ~120s"
  "37 ledger_variants  SIGTERM, two writers, flush/compact/reset in the mix and a file-size limit: the chain is still sound   ~60s"
  "38 ledger_fsync     each acknowledged ledger write is synced to disk before it is answered   ~5s"
  "39 mcp_cli          the MCP server started with every command line, environment and Druid setting: it always ends in order   ~2m"
  "40 core_bounds      the extension's refusal and dispatch tests, interpreted and verified   ~60s"
  "44 core_stress      eight threads against the engine, every answer as one thread gives it   ~60s"
  "43 analyze_java     SpotBugs + find-sec-bugs over the extension against the accepted findings (on demand: --gate 43)   ~60s"
  "42 mcp_audit        vector dimension limit, numeric bounds, an endless Druid answer   ~15s"
  "41 frame_auth       a forged frame is refused, nothing is held for an unauthenticated peer, short keys are refused   ~10s"
  "45 precision       every SQL-visible distance is bit-identical to the sequential double reference   ~20s"
  "46 rename          fractal_sfs_converge is the convergence function; the old fractal_search is refused by name   ~20s"
  "47 index           the IVF index is built, searched and verified, and the index (not a flat scan) did the work   ~30s"
  "48 domain_agents  the nine domain agents answer with their documented shape                          ~2m"
  "49 id_emission    the agents surface the row's own id, not a scan position                            ~1m"
  "50 mcp_socket_faults the MCP server while its socket calls fail or come back short, over HTTP and towards Druid   ~60s"
  "51 secured_cluster   basic security on: permissions on endpoints, functions, native queries and MCP; its own stack   ~4m"
  "52 work_limits     the host's work limits: a limit it sets is in force from the start, and is process-wide   ~10s"
  "53 work_limit_record  the work limits in force are recorded in the daemon's audit chain   ~10s"
)

# ---------------------------------------------------------------------------------------------
# Modes: --asan --ubsan --tsan --coverage --fuzz --fault --profile
# ---------------------------------------------------------------------------------------------
NATIVE_GATES="01,04,06,07,08,09,10,12,13,15,16,17,18,19,25,29,30,31,35,39,41,42,50"

# the Java side: JaCoCo over the extension's unit tests
coverage_java() {
  have mvn || { echo "    (no mvn: the extension's Java coverage is not measured)"; return; }
  ( cd druid-extension
    # a run that could not fetch an artifact is tried again with the updates forced, waiting longer each time
    mvn_cov() {
      local attempt pause=60
      for attempt in 1 2 3; do
        case "$attempt" in
          1) mvn -q -B "$@" && return 0 ;;
          2) mvn -q -B -U "$@" && return 0 ;;
          *) mvn -q -B -U -s "$MIRROR_SETTINGS" "$@" && return 0 ;;
        esac
        [ "$attempt" = 3 ] && return 1
        sleep "$pause"; pause=$((pause * 3))
      done
      return 1
    }
    mvn_cov org.jacoco:jacoco-maven-plugin:0.8.12:prepare-agent test >"$ART/jacoco.out" 2>&1
    # exec files concatenate: the unit tests' data and what the live cluster recorded make one report
    if [ -s "$ART/jacoco/cluster.exec" ]; then cat "$ART/jacoco/cluster.exec" >> target/jacoco.exec; echo "  (the live-cluster gates add their coverage of the extension)" >>"$ART/jacoco.out"; fi
    mvn_cov org.jacoco:jacoco-maven-plugin:0.8.12:report >>"$ART/jacoco.out" 2>&1 )
  python3 - "$PWD/druid-extension/target/site/jacoco/jacoco.xml" <<'PY'
import sys, xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception as e:
    print("    (no JaCoCo report: %s)" % e); sys.exit(0)
c = {x.get("type"): (int(x.get("covered")), int(x.get("missed"))) for x in root.findall("counter")}
print("  Druid extension (Java, unit tests and the live-cluster gates)")
low = []
for label, key in (("lines", "LINE"), ("functions", "METHOD"), ("branches", "BRANCH")):
    cov, miss = c.get(key, (0, 0)); tot = cov + miss
    pct = 100.0 * cov / tot if tot else 0.0
    print("    %-10s %7.1f%%   (%d/%d)" % (label, pct, cov, tot))
    if tot and pct < 80: low.append(label)
if low: print("    below the 80%% target: %s (best effort)" % " ".join(low))
PY
}

coverage_report() { # coverage_report TREE : run inside the instrumented copy
  local W="$1" out="$ART/cov"; mkdir -p "$out"
  echo
  echo "============================================================"
  echo "coverage: src   (target: 80% lines, functions, branches; best effort)"
  echo "============================================================"
  coverage_daemon "$W" "$out"
  ( cd "$W" && coverage_java )
  echo
  echo "============================================================"
  echo "coverage: mcp   (target: 80% lines, functions, branches; best effort)"
  echo "============================================================"
  coverage_mcp "$W" "$out"
  [ -f "$W/druid-extension/target/site/jacoco/jacoco.xml" ] && python3 scripts/cov_worklist.py jacoco "$W/druid-extension/target/site/jacoco/jacoco.xml" "$out/worklist-java.txt" >/dev/null 2>&1
  echo "  reports: $out"
}

# jacoco_jar ARTIFACT CLASSIFIER DIR: fetch one of JaCoCo's jars through Maven
jacoco_jar() {
  mvn -q -B org.apache.maven.plugins:maven-dependency-plugin:3.6.1:copy -Dartifact="org.jacoco:$1:0.8.12:jar:$2" \
      -DoutputDirectory="$3" -f druid-extension/pom.xml >"$ART/jacoco-fetch.out" 2>&1
}

# The daemon records its own coverage with the same agent; the report covers the daemon's classes (the engine is not built here).
cov_daemon_setup() {
  local dir="$ART/jacoco-daemon"
  mkdir -p "$dir"
  jacoco_jar org.jacoco.agent runtime "$dir" && jacoco_jar org.jacoco.cli nodeps "$dir" \
    || { echo "(JaCoCo did not download: the daemon's coverage is not measured)"; return; }
  export FSQL_DAEMON_AGENT="-javaagent:$dir/org.jacoco.agent-0.8.12-runtime.jar=destfile=$dir/daemon.exec,includes=com.fractalsqlabs.fractalsql.daemon.*:com.fractalsqlabs.fractalsql.ctl.*,append=true"
  export FSQLCTL_JAVA_OPTS="$FSQL_DAEMON_AGENT"
  export FSQL_MCP_JAVA_OPTS="${FSQL_MCP_JAVA_OPTS:-} -javaagent:$dir/org.jacoco.agent-0.8.12-runtime.jar=destfile=$dir/mcp.exec,includes=com.fractalsqlabs.fractalsql.mcp.*,append=true"
}
coverage_mcp() { # coverage_mcp TREE OUT
  local dir="$ART/jacoco-daemon"
  [ -s "$dir/mcp.exec" ] || { echo "  (the MCP server's coverage was not recorded)"; return; }
  java -jar "$dir/org.jacoco.cli-0.8.12-nodeps.jar" report "$dir/mcp.exec" --classfiles "$1/mcp/build/classes" \
       --sourcefiles "$1/mcp/src/main/java" --xml "$2/mcp.xml" --html "$2/mcp-html" >"$2/mcp-report.out" 2>&1 \
    || { echo "  (the MCP server's coverage report failed: $2/mcp-report.out)"; return; }
  python3 - "$2/mcp.xml" <<'PY'
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
print("  MCP server (mcp/src), from the MCP gates")
counters = {c.get("type"): (int(c.get("covered")), int(c.get("missed"))) for c in root.findall("counter")}
for label, key in (("lines", "LINE"), ("functions", "METHOD"), ("branches", "BRANCH")):
    cov, miss = counters.get(key, (0, 0)); tot = cov + miss
    print("    %-10s %7.1f%%   (%d/%d)%s" % (label, 100.0 * cov / tot if tot else 0.0, cov, tot,
                                           "   below the 80% target" if tot and cov < 0.8 * tot else ""))
print("  by file (lines / branches):")
for p in root.findall("package"):
    for f in sorted(p.findall("sourcefile"), key=lambda f: f.get("name")):
        c = {x.get("type"): (int(x.get("covered")), int(x.get("missed"))) for x in f.findall("counter")}
        pc = lambda k: ("%5.1f%%" % (100.0 * c[k][0] / sum(c[k]))) if k in c and sum(c[k]) else "   -  "
        print("    %-24s %s  %s" % (f.get("name"), pc("LINE"), pc("BRANCH")))
PY
  python3 scripts/cov_worklist.py jacoco "$2/mcp.xml" "$2/worklist-mcp.txt" >/dev/null 2>&1
}

coverage_daemon() { # coverage_daemon TREE OUT
  local dir="$ART/jacoco-daemon"
  [ -s "$dir/daemon.exec" ] || { echo "  (the daemon's coverage was not recorded)"; return; }
  java -jar "$dir/org.jacoco.cli-0.8.12-nodeps.jar" report "$dir/daemon.exec" --classfiles "$1/service/build/jvm/classes" \
       --sourcefiles "$1/service/jvm/src/main/java" --sourcefiles "$1/service/cli/src" --xml "$2/daemon.xml" --html "$2/daemon-html" >"$2/daemon-report.out" 2>&1 \
    || { echo "  (the daemon's coverage report failed: $2/daemon-report.out)"; return; }
  # classes of the engine package are compiled into the daemon's jar tree too: only the daemon's own are counted
  python3 - "$2/daemon.xml" <<'PY'
import sys, xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
print("  fractalsqld (service/jvm), from the daemon gates")
for label, key in (("lines", "LINE"), ("functions", "METHOD"), ("branches", "BRANCH")):
    cov = miss = 0
    for p in root.findall("package"):
        if p.get("name").endswith("/daemon"):
            for c in p.findall("counter"):
                if c.get("type") == key:
                    cov += int(c.get("covered")); miss += int(c.get("missed"))
    tot = cov + miss
    print("    %-10s %7.1f%%   (%d/%d)%s" % (label, 100.0 * cov / tot if tot else 0.0, cov, tot,
                                           "   below the 80% target" if tot and cov < 0.8 * tot else ""))
PY
  python3 scripts/cov_worklist.py jacoco "$2/daemon.xml" "$2/worklist-daemon.txt" >/dev/null 2>&1
}

# The extension runs inside Druid in the live-cluster gates; a JaCoCo agent on those JVMs records which of its lines that exercised.
cov_cluster_setup() {
  local dir="$ART/jacoco" ov="$ART/cov-override.yml" svc
  mkdir -p "$dir"; chmod 0777 "$dir"
  mvn -q -B org.apache.maven.plugins:maven-dependency-plugin:3.6.1:copy -Dartifact=org.jacoco:org.jacoco.agent:0.8.12:jar:runtime \
      -DoutputDirectory="$dir" -f druid-extension/pom.xml >"$ART/jacoco-agent.out" 2>&1 || { echo "(the JaCoCo agent did not download: the extension is measured by its unit tests only)"; return; }
  chmod 0644 "$dir"/*.jar
  {
    echo "services:"
    for svc in coordinator-overlord broker historical router broker-b; do
      echo "  $svc:"
      echo "    environment:"
      echo "      JAVA_TOOL_OPTIONS: \"-javaagent:/jacoco/org.jacoco.agent-0.8.12-runtime.jar=destfile=/jacoco/cluster.exec,includes=com.fractalsqlabs.*,append=true\""
      echo "    volumes:"
      echo "      - $dir:/jacoco"
    done
  } > "$ov"
  export FSQL_COV_OVERRIDE="$ov" FSQL_JACOCO_DIR="$dir"
}

run_native() {
  have rsync || { echo "rsync is needed for the native modes" >&2; exit 2; }
  local W="$ART/native" rc
  mkdir -p "$W"
  rsync -a --exclude build --exclude '*.o' --exclude '*.d' --exclude '*.gcda' --exclude '*.gcno' --exclude target --exclude dist \
        --exclude 'mcp/fractalsql-druid-mcp' --exclude mcp/deprecated-cpp --exclude 'docker/druid/extensions' --exclude .git ./ "$W/"
  echo "fractalsql-druid build_test  ${SAN:+$SAN }$([ "$COV" = 1 ] && echo "coverage ")(instrumented copy: $W)"
  local gates="${ONLY:-$NATIVE_GATES}"
  [ "$COV" = 1 ] && have mvn && cov_daemon_setup
  [ "$COV" = 1 ] && [ -z "$ONLY" ] && [ "$NO_DOCKER" = 0 ] && have docker && have mvn && cov_cluster_setup
  # coverage also drives the MCP server through the live cluster (every tool family), when Docker is here
  [ "$COV" = 1 ] && [ -z "$ONLY" ] && [ "$NO_DOCKER" = 0 ] && have docker && have mvn && gates="$gates,11,20,21,22,23,24,25"
  # and the gates that exercise the features the instrumented modes do not reach: the index, the ledger's
  # crash and variant paths, the precision and rename gates and the daemon's own self-test. Without them
  # the whole index API and the ledger's error paths are measured as untested.
  [ "$COV" = 1 ] && gates="$gates,03,36,37,38,45,46,47"
  ( cd "$W" && FSQL_NATIVE=1 FSQL_SAN="$SAN" FSQL_COV="$COV" FSQL_TEST_DIR="$ART/run" ./build_test.sh --gate "$gates" )
  rc=$?
  if [ "$COV" = 1 ]; then
    # the daemon's error paths: a misbehaving provider, a killed daemon, bad inputs
    ( cd "$W" && FSQL_NATIVE=1 FSQL_COV=1 FSQL_TEST_DIR="$ART/run-fault" ./build_test.sh --fault ) >"$ART/fault.out" 2>&1 || { echo "(the fault scenarios under coverage failed: $ART/fault.out)"; }
  fi
  [ "$COV" = 1 ] && coverage_report "$W"
  exit "$rc"
}

mode_fuzz() {
  local secs="${FSQL_FUZZ_SECS:-30}" t
  echo "---- fuzz (the MCP server, ${secs}s per target)"
  check "make the MCP server" $NICE make -C mcp
  for t in jsonrpc vectors; do
    mkdir -p "tests/fuzz/corpus_mcp_$t"
    check "replay the $t corpus, then mutate it for ${secs}s" $NICE make -C mcp fuzz TARGET="$t" SECS="$secs" ${FSQL_FUZZ_SEED:+SEED="$FSQL_FUZZ_SEED"}
    grep -aE '^[0-9]+ inputs, seed' "$ART/last.out" | sed 's/^/      /'
  done

  # ---- the daemon: mutated requests, argument text, configuration and ledger files
  echo "---- fuzz (the daemon, $((secs * 4))s)"
  check "mutate what the daemon parses for $((secs * 4))s" $NICE make -C service jvm-fuzz SECS="$((secs * 4))" ${FSQL_FUZZ_SEED:+SEED="$FSQL_FUZZ_SEED"}
  grep -aE '^[0-9]+ inputs, seed' "$ART/last.out" | sed 's/^/      /'
}


mode_fault() {
  echo "---- fault injection (a provider that misbehaves, a daemon that dies)"
  gate_01_build_daemon
  local m port fp
  for m in hang garbage error500 truncated empty longerr cycle; do
    port="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')"
    python3 service/tests/fault_llm.py "$port" "$m" >/dev/null 2>&1 &
    fp=$!
    for _ in $(seq 1 30); do (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null && break; sleep 0.2; done
    MOCK_PORT="$port"; daemon_conf "$D/fault.conf"
    if daemon_start "$D/fault.conf" "FSQL_REASONING_HTTP_TIMEOUT_MS=3000"; then
      check "provider $m: calls fail cleanly and the daemon stays up" python3 service/tests/fault.py "$D/d.sock" "$D/hmac.key" "$m"
    else fail "the daemon did not start (provider $m)"; fi
    daemon_stop; kill "$fp" 2>/dev/null; wait "$fp" 2>/dev/null
  done
  # the daemon is killed in the middle of a call, then started again
  port="$(python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1])')"
  python3 service/tests/fault_llm.py "$port" hang >/dev/null 2>&1 &
  fp=$!
  for _ in $(seq 1 30); do (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null && break; sleep 0.2; done
  MOCK_PORT="$port"; daemon_conf "$D/fault.conf"
  if daemon_start "$D/fault.conf" "FSQL_REASONING_HTTP_TIMEOUT_MS=60000"; then
    check "daemon killed mid-call: the client gets an error, and a restart serves again" bash -c "
      python3 service/tests/fault.py '$D/d.sock' '$D/hmac.key' killed '$DPID' && rm -f '$D/d.sock'"
  else fail "the daemon did not start (kill test)"; fi
  DPID=""; kill "$fp" 2>/dev/null; wait "$fp" 2>/dev/null
  mock_start >/dev/null; daemon_conf "$D/fault.conf"
  if daemon_start "$D/fault.conf"; then check "serves again after being killed" ctl ping; else fail "the daemon did not restart"; fi
  daemon_stop; mock_stop
  # bad inputs at start
  daemon_conf "$D/g1.conf"; printf 'this is not a config\n\0\377' >> "$D/g1.conf"
  starts_or_refuses "a config with garbage in it" "$D/g1.conf"
  : > "$D/empty.key"; chmod 600 "$D/empty.key"; daemon_conf "$D/g2.conf"; sed -i "s#^hmac_key_file = .*#hmac_key_file = $D/empty.key#" "$D/g2.conf"
  expect_fail "an empty key file is refused" timeout 5 "$FSQLD" -c "$D/g2.conf"
  daemon_conf "$D/g3.conf"; sed -i "s#^socket_path = .*#socket_path = /nonexistent-dir/x/d.sock#" "$D/g3.conf"
  expect_fail "a socket path in a missing directory is refused" timeout 5 "$FSQLD" -c "$D/g3.conf"
}

mode_profile() {
  have /usr/bin/time || [ -x /usr/bin/time ] || { skip "GNU time is not installed"; return; }
  echo "---- profile (peak memory of the MCP server)"
  gate_12_mcp_build
  printf '#!/bin/sh\nexec /usr/bin/time -a -o "%s/mcp-rss.txt" -f %%M "%s/mcp/fractalsql-druid-mcp" "$@"\n' "$ART" "$ROOT" > "$ART/mcp-time.sh"
  chmod +x "$ART/mcp-time.sh"; cp mcp/.mcp-schema-lock mcp/.mcp-safety-annotations-lock "$ART/" 2>/dev/null
  : > "$ART/mcp-rss.txt"
  check "the offline protocol suite" python3 mcp/tests/druid_mcp_offline.py "$ART/mcp-time.sh"
  check "the limit suite" python3 -I mcp/tests/mcp_audit_limits.py "$ART/mcp-time.sh"
  check "every tool against a stand-in Druid, healthy and failing" python3 -I mcp/tests/mcp_mock_sweep.py "$ART/mcp-time.sh"
  awk '/^[0-9]+$/ { n++; if ($1 > max) max = $1 } END { printf "      %d server runs, largest peak resident memory %.0f MiB\n", n, max / 1024 }' "$ART/mcp-rss.txt"
  # The peak says how big the server got; this says whether it kept anything.
  if have jcmd; then
    check "the MCP server's live heap does not grow over repeated calls" python3 -I mcp/tests/mcp_heap_growth.py "$ROOT/mcp/fractalsql-druid-mcp"
  else
    echo "    (no jcmd: the MCP server's live heap is not measured)"
  fi
}

case "$MODE" in
  fuzz)    mode_fuzz;    echo "============================================================"; echo "passed: $PASS   failed: $FAIL   skipped: $SKIP"; [ "$FAIL" -eq 0 ]; exit;;
  fault)   mode_fault;   echo "============================================================"; echo "passed: $PASS   failed: $FAIL   skipped: $SKIP"; [ "$FAIL" -eq 0 ]; exit;;
  profile) mode_profile; echo "============================================================"; echo "passed: $PASS   failed: $FAIL   skipped: $SKIP"; [ "$FAIL" -eq 0 ]; exit;;
esac
if [ "$NATIVE" != 1 ] && { [ -n "$SAN" ] || [ "$COV" = 1 ]; }; then run_native; fi

if [ "$LIST" = 1 ]; then printf '%s\n' "${GATES[@]}"; printf '%s\n' "modes: --asan --ubsan --tsan --coverage (gates $NATIVE_GATES, instrumented)  --fuzz  --fault  --profile"; exit 0; fi

want() { # want NN
  [ -z "$ONLY" ] && return 0
  case ",$ONLY," in *",$((10#$1)),"*|*",$1,"*) return 0;; esac
  return 1
}

echo "fractalsql-druid build_test  (artifacts: $ART)"
for g in "${GATES[@]}"; do
  n="${g%% *}"; rest="${g#* }"; name="${rest%% *}"
  want "$n" || continue
  [ "$QUICK" = 1 ] && [ "$((10#$n))" -ge 20 ] && [ "$((10#$n))" -ne 29 ] && [ "$((10#$n))" -ne 30 ] && [ "$((10#$n))" -ne 31 ] && [ "$((10#$n))" -ne 32 ] && continue
  echo "---- gate $n $name"
  t0=$(date +%s)
  "gate_${n}_${name}"
  t1=$(date +%s)
  echo "     ($((t1-t0))s)"
done

echo "============================================================"
echo "passed: $PASS   failed: $FAIL   skipped: $SKIP"
[ "$FAIL" -eq 0 ]
