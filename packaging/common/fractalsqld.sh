#!/bin/sh
# Starts fractalsqld. Usage: fractalsqld -c /etc/fractalsql/fractalsqld.conf
# The heap is FSQLD_HEAP (default 1g, which serves the largest request); FSQLD_JAVA_OPTS adds JVM options and overrides these.
SELF="$0"
while [ -h "$SELF" ]; do   # resolve symlinks without readlink -f, which older macOS lacks
  D="$(cd "$(dirname "$SELF")" && pwd)"; SELF="$(readlink "$SELF")"
  case "$SELF" in /*) ;; *) SELF="$D/$SELF";; esac
done
HERE="$(cd "$(dirname "$SELF")" && pwd)"
LIB="${FRACTALSQL_HOME:-$HERE/../lib/fractalsql-druid}/fractalsqld"
[ -d "$LIB" ] || LIB="$HERE/../fractalsqld"
# The daemon shares its host with Druid, so its heap is set rather than left to the JVM, which would take a quarter of the
# machine's memory as its ceiling.
JVM="-Xmx${FSQLD_HEAP:-1g} -Djdk.nio.maxCachedBufferSize=262144"
case "${FSQLD_JAVA_OPTS:-}" in *-XX:+Use*GC*) ;; *) JVM="$JVM -XX:+UseG1GC" ;; esac
export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-2}"
# shellcheck disable=SC2086
exec java $JVM ${FSQLD_JAVA_OPTS:-} -jar "$LIB/fractalsqld.jar" "$@"
