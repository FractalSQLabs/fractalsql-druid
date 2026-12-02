#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
#
# Writes the daemon's config and the shared HMAC key from the environment, then
# starts fractalsqld. Every daemon setting can be given as FSQLD_<KEY>, for
# example FSQLD_REASONING_URL for reasoning_url.
#
# The Java heap follows the container's memory limit; FSQLD_JAVA_OPTS adds JVM
# options and overrides these, for example FSQLD_JAVA_OPTS=-Xmx2g.
set -eu
: "${FSQL_HMAC_KEY:?set FSQL_HMAC_KEY (hex, for example: openssl rand -hex 32)}"
RUN_DIR="${FSQLD_RUN_DIR:-/run/fractalsql}"
umask 077
mkdir -p "$RUN_DIR"
rm -f "$RUN_DIR/fractalsqld.sock"
printf '%s\n' "$FSQL_HMAC_KEY" > "$RUN_DIR/hmac.key"
chmod 0640 "$RUN_DIR/hmac.key"
CONF="$RUN_DIR/fractalsqld.conf"
{
  echo "socket_path = $RUN_DIR/fractalsqld.sock"
  echo "hmac_key_file = $RUN_DIR/hmac.key"
  echo "allowed_uids = ${FSQLD_ALLOWED_UIDS:-$(id -u)}"
  echo "max_connections = ${FSQLD_MAX_CONNECTIONS:-64}"
  echo "idle_timeout_secs = ${FSQLD_IDLE_TIMEOUT_SECS:-300}"
  if [ -n "${FSQLD_REASONING_URL:-}${FSQLD_EMBED_URL:-}" ]; then
    echo "reasoning_plugin = ${FSQLD_REASONING_PLUGIN:-/opt/fractalsql/fractalsql-reasoning-http.jar}"
  fi
  if [ -f /opt/fractalsql/enterprise/libfractalsql-enterprise-sovereign-java.jar ]; then
    echo "enterprise_lib = ${FSQLD_ENTERPRISE_LIB:-/opt/fractalsql/enterprise/libfractalsql-enterprise-sovereign-java.jar}"
    echo "enterprise_ledger_path = ${FSQLD_ENTERPRISE_LEDGER_PATH:-/var/lib/fractalsql/fractalsql_ledger.dat}"
  fi
  for key in reasoning_url reasoning_token reasoning_model reasoning_allow_plaintext \
             embed_url embed_model think think_provider think_native_url think_num_ctx \
             t2s_max_attempts t2s_allowed_statements t2s_use_review \
             enterprise_ledger_key enterprise_require_signature; do
    var="FSQLD_$(echo "$key" | tr 'a-z' 'A-Z')"
    eval "val=\${$var:-}"
    if [ -n "$val" ]; then echo "$key = $val"; fi
  done
} > "$CONF"

# G1 answers several times as many calls a second as the collector the JVM picks by itself in a small container, unless the
# operator chooses one. Large socket and file buffers are not kept per thread, and the C library keeps few allocator arenas.
JVM="-Djdk.nio.maxCachedBufferSize=262144"
case "${FSQLD_JAVA_OPTS:-}" in *-XX:+Use*GC*) ;; *) JVM="$JVM -XX:+UseG1GC" ;; esac
export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-2}"

# With a memory limit on the container, the heap is 70% of it, leaving at least 128 MiB for the rest of the JVM. Without
# one, the JVM's own default applies (a quarter of the host's memory).
limit="$(cat /sys/fs/cgroup/memory.max 2>/dev/null || cat /sys/fs/cgroup/memory/memory.limit_in_bytes 2>/dev/null || true)"
case "$limit" in ''|*[!0-9]*) limit="" ;; esac
# (cgroup v1 reports "no limit" as a number near the largest there is)
if [ -n "$limit" ] && [ "${#limit}" -lt 16 ]; then
  mib=$((limit / 1048576))
  heap=$((mib * 70 / 100))
  if [ "$heap" -gt $((mib - 128)) ]; then heap=$((mib - 128)); fi
  if [ "$mib" -lt 256 ]; then
    echo "fractalsqld: the container's memory limit of $mib MiB is too small: give it 256 MiB or more" >&2
    exit 1
  fi
  JVM="$JVM -Xmx${heap}m"
fi

# shellcheck disable=SC2086
exec java $JVM ${FSQLD_JAVA_OPTS:-} -jar /opt/fractalsql/fractalsqld.jar -c "$CONF"
