#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# The command-line client of fractalsqld. Usage: fsqlctl [-s socket] [-k keyfile] COMMAND [ARGS...]
# FSQLCTL_JAVA_OPTS adds JVM options.
SELF="$0"
while [ -h "$SELF" ]; do   # resolve symlinks without readlink -f, which older macOS lacks
  D="$(cd "$(dirname "$SELF")" && pwd)"; SELF="$(readlink "$SELF")"
  case "$SELF" in /*) ;; *) SELF="$D/$SELF";; esac
done
HERE="$(cd "$(dirname "$SELF")" && pwd)"
LIB="${FRACTALSQL_HOME:-$HERE/../lib/fractalsql-druid}/fractalsqld"
[ -d "$LIB" ] || LIB="$HERE/../fractalsqld"
[ -f "$LIB/fractalsqld.jar" ] || LIB=/opt/fractalsql   # the container image
# A short-lived client, also run as a health check beside the daemon: small and quick to start. The heap figure is a
# ceiling for very large results, not memory that is taken up front.
JVM="-Xms4m -Xmx${FSQLCTL_HEAP:-192m} -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 -XX:ReservedCodeCacheSize=16m -Xshare:auto"
# Paths with non-ASCII characters need a UTF-8 locale; a bare C locale would lose them.
case "${LC_ALL:-${LC_CTYPE:-${LANG:-}}}" in ""|C|POSIX) export LC_ALL=C.UTF-8 ;; esac
# shellcheck disable=SC2086
exec java $JVM ${FSQLCTL_JAVA_OPTS:-} -cp "$LIB/fractalsqld.jar" com.fractalsqlabs.fractalsql.ctl.Fsqlctl "$@"
